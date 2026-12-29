package com.mannschaft.app.circulation;

import com.mannschaft.app.common.storage.FileTypeValidator;
import com.mannschaft.app.common.storage.StorageErrorCode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * CMP-261227-0758 試練: 回覧の添付の上限・形式（AC-4）、実体の照合（AC-5）、容量（AC-6）、保存先の障害（AC-8）、
 * 登録後の差し替え防止（AC-19）、再送の冪等（AC-20）、保存先とのやり取りの間にトランザクションが無いこと。
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261227-0758 回覧の添付の上限・実体の照合・容量・保存先の障害")
class CirculationAttachmentUploadLimitIT extends AbstractCirculationAttachmentFlowIT {

    enum Op { PRESIGN, REGISTER }

    private Response request(Op op, Scope scope, Long documentId, String contentType, long size) throws Exception {
        return op == Op.PRESIGN
                ? presign(scope.creator(), documentId, contentType, size)
                : register(scope.creator(), documentId,
                        uploaded(scope, documentId, scope.creator(), contentType, size));
    }

    private static int successStatus(Op op) {
        return op == Op.PRESIGN ? 200 : 201;
    }

    /** 要求が拒否され、行・件数・使用量・ログ・確定側の実体が変わらず、アップロード URL も作られないこと。 */
    private void assertRejected(Op op, Scope scope, Long documentId, String contentType, long size,
                                int status, String code) throws Exception {
        Pending file = op == Op.REGISTER
                ? uploaded(scope, documentId, scope.creator(), contentType, size) : null;
        DbState before = state(scope, documentId);
        Set<String> confirmed = storage.confirmedKeys();

        Response response = op == Op.PRESIGN
                ? presign(scope.creator(), documentId, contentType, size)
                : register(scope.creator(), documentId, file);

        if (code == null) {
            assertStatus(response, status);
        } else {
            assertError(response, status, code);
        }
        assertNothingChanged(scope, documentId, before, confirmed);
        assertThat(storage.calls(InMemoryObjectStorage.Op.SIGN_UPLOAD)).as("アップロード URL を作らない").isEmpty();
    }

    // ─── AC-4 上限・形式 ─────────────────────────────

    @ParameterizedTest(name = "{displayName} [{0}]")
    @EnumSource(Op.class)
    @DisplayName("AC-4 10件目は通る")
    void 十件目は通る(Op op) throws Exception {
        Scope scope = newScope("TEAM");
        Long documentId = newDraft(scope);
        for (int i = 0; i < 9; i++) {
            seedLegacyAttachment(scope, documentId, 1L);
        }
        assertStatus(request(op, scope, documentId, PDF, 1L), successStatus(op));
    }

    @ParameterizedTest(name = "{displayName} [{0}]")
    @EnumSource(Op.class)
    @DisplayName("AC-4 11件目は 400 CIRCULATION_024")
    void 十一件目は拒否(Op op) throws Exception {
        Scope scope = newScope("TEAM");
        Long documentId = newDraft(scope);
        for (int i = 0; i < 10; i++) {
            seedLegacyAttachment(scope, documentId, 1L);
        }
        assertRejected(op, scope, documentId, PDF, 1L, 400, "CIRCULATION_024");
    }

    @ParameterizedTest(name = "{displayName} [{0}]")
    @EnumSource(Op.class)
    @DisplayName("AC-4 1件ちょうど 20MB は通る")
    void 二十MBちょうどは通る(Op op) throws Exception {
        Scope scope = newScope("TEAM");
        assertStatus(request(op, scope, newDraft(scope), PDF, MAX_FILE_SIZE), successStatus(op));
    }

    @ParameterizedTest(name = "{displayName} [{0}]")
    @EnumSource(Op.class)
    @DisplayName("AC-4 1件 20MB + 1 バイトは 413 CIRCULATION_025")
    void 二十MB超は拒否(Op op) throws Exception {
        Scope scope = newScope("TEAM");
        assertRejected(op, scope, newDraft(scope), PDF, MAX_FILE_SIZE + 1, 413, "CIRCULATION_025");
    }

    @ParameterizedTest(name = "{displayName} [{0}]")
    @EnumSource(Op.class)
    @DisplayName("AC-4 合計ちょうど 50MB は通る")
    void 合計五十MBちょうどは通る(Op op) throws Exception {
        Scope scope = newScope("TEAM");
        Long documentId = newDraft(scope);
        seedLegacyAttachment(scope, documentId, MAX_FILE_SIZE);
        seedLegacyAttachment(scope, documentId, MAX_FILE_SIZE);
        assertStatus(request(op, scope, documentId, PDF, MAX_TOTAL_SIZE - 2 * MAX_FILE_SIZE), successStatus(op));
    }

    @ParameterizedTest(name = "{displayName} [{0}]")
    @EnumSource(Op.class)
    @DisplayName("AC-4 合計 50MB + 1 バイトは 413 CIRCULATION_026")
    void 合計五十MB超は拒否(Op op) throws Exception {
        Scope scope = newScope("TEAM");
        Long documentId = newDraft(scope);
        seedLegacyAttachment(scope, documentId, MAX_FILE_SIZE);
        seedLegacyAttachment(scope, documentId, MAX_FILE_SIZE);
        assertRejected(op, scope, documentId, PDF, MAX_TOTAL_SIZE - 2 * MAX_FILE_SIZE + 1, 413, "CIRCULATION_026");
    }

    static Stream<Arguments> nonPositive() {
        return Stream.of(Op.values()).flatMap(op ->
                Stream.of(0L, -1L).map(size -> Arguments.of(op, size)));
    }

    @ParameterizedTest(name = "{displayName} [{0} {1} バイト]")
    @MethodSource("nonPositive")
    @DisplayName("AC-4 0 以下のサイズは 400")
    void 零以下は拒否(Op op, long size) throws Exception {
        Scope scope = newScope("TEAM");
        assertRejected(op, scope, newDraft(scope), PDF, size, 400, null);
    }

    static Stream<Arguments> disallowedTypes() {
        return Stream.of(Op.values()).flatMap(op ->
                Stream.of("image/svg+xml", "text/html", "application/zip", "video/mp4", "application/octet-stream")
                        .map(type -> Arguments.of(op, type)));
    }

    @ParameterizedTest(name = "{displayName} [{0} {1}]")
    @MethodSource("disallowedTypes")
    @DisplayName("AC-4 許可外の形式（SVG・HTML・zip・動画など）は 400 CIRCULATION_027")
    void 許可外の形式は拒否(Op op, String contentType) throws Exception {
        Scope scope = newScope("TEAM");
        assertRejected(op, scope, newDraft(scope), contentType, 100L, 400, "CIRCULATION_027");
    }

    @Test
    @DisplayName("AC-4 画像と文書の許可形式は、どれも presign と登録ができる")
    void 許可された形式は通る() throws Exception {
        Scope scope = newScope("TEAM");
        for (Set<String> types : List.of(FileTypeValidator.ALLOWED_IMAGE_TYPES,
                FileTypeValidator.ALLOWED_DOCUMENT_TYPES)) {
            for (String type : types) {
                Long documentId = newDraft(scope);
                assertThat(request(Op.PRESIGN, scope, documentId, type, 10L).status()).as(type).isEqualTo(200);
                assertThat(request(Op.REGISTER, scope, documentId, type, 10L).status()).as(type).isEqualTo(201);
            }
        }
    }

    // ─── AC-5 実体・形式・キーの照合 ─────────────────────

    /** 登録が拒否され、何も変わらず、保存先でのコピーも残っていないこと。 */
    private void assertRegisterRejected(Scope scope, Long documentId, Long actor, String fileKey, String mimeType,
                                        long size, int status, String code) throws Exception {
        DbState before = state(scope, documentId);
        Set<String> confirmed = storage.confirmedKeys();
        assertError(register(actor, documentId, fileKey, mimeType, size), status, code);
        assertNothingChanged(scope, documentId, before, confirmed);
    }

    @Test
    @DisplayName("AC-5 実体が無い（PUT していない）登録は 400 CIRCULATION_028")
    void 実体なしは拒否() throws Exception {
        Scope scope = newScope("TEAM");
        Long documentId = newDraft(scope);
        Response presigned = presign(scope.creator(), documentId, PDF, 100L);
        assertStatus(presigned, 200);
        assertRegisterRejected(scope, documentId, scope.creator(), data(presigned).path("fileKey").asText(), PDF,
                100L, 400, "CIRCULATION_028");
    }

    @ParameterizedTest(name = "{displayName} [実サイズ {0}]")
    @ValueSource(longs = {99L, 101L, MAX_FILE_SIZE + 1})
    @DisplayName("AC-5 申告（100 バイト）と実サイズが違う登録は 400 CIRCULATION_028")
    void 実サイズ相違は拒否(long actualSize) throws Exception {
        Scope scope = newScope("TEAM");
        Long documentId = newDraft(scope);
        Pending file = uploaded(scope, documentId, scope.creator(), PDF, actualSize);
        assertRegisterRejected(scope, documentId, scope.creator(), file.fileKey(), PDF, 100L, 400,
                "CIRCULATION_028");
    }

    @Test
    @DisplayName("AC-5 presign と違う形式（許可された形式どうし）の登録は 400 CIRCULATION_028")
    void 形式の相違は拒否() throws Exception {
        Scope scope = newScope("TEAM");
        Long documentId = newDraft(scope);
        Pending file = uploaded(scope, documentId, scope.creator(), PDF, 100L);
        assertRegisterRejected(scope, documentId, scope.creator(), file.fileKey(), "image/png", 100L, 400,
                "CIRCULATION_028");
    }

    @Test
    @DisplayName("AC-5 他人・別の回覧・台帳に無いキーは 404 STORAGE_005、期限切れは 409 STORAGE_007 で、コピーもしない")
    void 使えないキーは拒否() throws Exception {
        Scope scope = newScope("TEAM");
        Long documentId = newDraft(scope);
        Long otherDocumentId = newDraft(scope);

        Pending ofCreator = uploaded(scope, documentId, scope.creator(), PDF, 100L);
        assertRegisterRejected(scope, documentId, scope.admin(), ofCreator.fileKey(), PDF, 100L, 404, "STORAGE_005");

        Pending ofOtherDocument = uploaded(scope, otherDocumentId, scope.creator(), PDF, 100L);
        assertRegisterRejected(scope, documentId, scope.creator(), ofOtherDocument.fileKey(), PDF, 100L, 404,
                "STORAGE_005");

        String unknown = "tmp/circulation/TEAM/" + scope.id() + "/" + documentId + "/unknown";
        storage.put(unknown, "台帳に無い", 100L);
        assertRegisterRejected(scope, documentId, scope.creator(), unknown, PDF, 100L, 404, "STORAGE_005");

        Pending expired = uploaded(scope, documentId, scope.creator(), PDF, 100L);
        jdbc.update("UPDATE storage_acls SET expires_at = expires_at - INTERVAL 1 DAY WHERE file_key = ?",
                expired.fileKey());
        assertRegisterRejected(scope, documentId, scope.creator(), expired.fileKey(), PDF, 100L, 409, "STORAGE_007");

        assertThat(storage.calls(InMemoryObjectStorage.Op.COPY)).as("照合に通らないキーはコピーしない").isEmpty();
    }

    @Test
    @DisplayName("AC-5 別の回覧で登録済みのキーを送っても、その添付を返さず 404 STORAGE_005")
    void 別の回覧で登録済みのキーは拒否() throws Exception {
        Scope scope = newScope("TEAM");
        Long documentId = newDraft(scope);
        Long otherDocumentId = newDraft(scope);
        Pending file = uploaded(scope, otherDocumentId, scope.creator(), PDF, 100L);
        assertStatus(register(scope.creator(), otherDocumentId, file), 201);

        assertRegisterRejected(scope, documentId, scope.creator(), file.fileKey(), PDF, 100L, 404, "STORAGE_005");
    }

    @Test
    @DisplayName("AC-5 照合の後・コピーの直前に一時側が別サイズへ差し替わったら、登録せず 400 CIRCULATION_028、コピー先も残さない")
    void コピー後のサイズも確かめる() throws Exception {
        Scope scope = newScope("TEAM");
        Long documentId = newDraft(scope);
        Pending file = uploaded(scope, documentId, scope.creator(), PDF, 100L);
        storage.beforeCopy(() -> storage.put(file.fileKey(), "差し替え", MAX_FILE_SIZE + 1));

        assertRegisterRejected(scope, documentId, scope.creator(), file.fileKey(), PDF, 100L, 400,
                "CIRCULATION_028");
    }

    // ─── AC-6 容量 ──────────────────────────────────

    @ParameterizedTest(name = "{displayName} [{0}]")
    @ValueSource(strings = {"TEAM", "ORGANIZATION"})
    @DisplayName("AC-6 登録で使用量が増えて記録が残り、添付の削除で同じ量だけ減る")
    void 登録で増え削除で減る(String type) throws Exception {
        Scope scope = newScope(type);
        Long documentId = newDraft(scope);
        DbState before = state(scope, documentId);

        Response registered = register(scope.creator(), documentId,
                uploaded(scope, documentId, scope.creator(), PDF, 300L));
        assertStatus(registered, 201);
        Long attachmentId = data(registered).path("id").asLong();
        DbState added = state(scope, documentId);
        assertThat(added.usedBytes()).isEqualTo(before.usedBytes() + 300L);
        assertThat(added.fileCount()).isEqualTo(before.fileCount() + 1);
        assertThat(usageLogs(scope)).singleElement().satisfies(log -> assertThat(log)
                .containsEntry("delta_bytes", 300L).containsEntry("feature_type", "CIRCULATION")
                .containsEntry("reference_id", attachmentId).containsEntry("action", "UPLOAD")
                .containsEntry("actor_id", scope.creator()));

        assertStatus(deleteAttachment(scope.creator(), documentId, attachmentId), 204);
        DbState removed = state(scope, documentId);
        assertThat(removed.usedBytes()).isEqualTo(before.usedBytes());
        assertThat(removed.fileCount()).isEqualTo(before.fileCount());
        assertThat(removed.attachmentCount()).isZero();
        assertThat(usageLogs(scope)).hasSize(2).last().satisfies(log -> assertThat(log)
                .containsEntry("delta_bytes", -300L).containsEntry("reference_id", attachmentId)
                .containsEntry("action", "DELETE"));
    }

    @ParameterizedTest(name = "{displayName} [{0}]")
    @EnumSource(Op.class)
    @DisplayName("AC-6 残り容量ちょうどは通る")
    void 残り容量ちょうどは通る(Op op) throws Exception {
        Scope scope = newScope("TEAM");
        setPlanBytes(scope, usedBytes(scope) + 100L);
        assertStatus(request(op, scope, newDraft(scope), PDF, 100L), successStatus(op));
    }

    static Stream<Arguments> quotaCases() {
        return Stream.of(Op.values()).flatMap(op -> Stream.of("TEAM", "ORGANIZATION")
                .map(type -> Arguments.of(op, type)));
    }

    @ParameterizedTest(name = "{displayName} [{0} {1}]")
    @MethodSource("quotaCases")
    @DisplayName("AC-6 残り容量を1バイト超えると 409 STORAGE_QUOTA_001。URL も保留 ACL も使用量の記録も増えない")
    void 容量超過は拒否(Op op, String type) throws Exception {
        Scope scope = newScope(type);
        setPlanBytes(scope, usedBytes(scope) + 99L);
        assertRejected(op, scope, newDraft(scope), PDF, 100L, 409, "STORAGE_QUOTA_001");
    }

    @Test
    @DisplayName("AC-6 計上の無い過去の添付を消しても使用量は減らない（ID が同じ他機能の計上も取り違えない）")
    void 計上の無い過去の添付の削除では減らない() throws Exception {
        Scope scope = newScope("TEAM");
        Long documentId = newDraft(scope);
        Long legacyId = seedLegacyAttachment(scope, documentId, 5_000L);
        jdbc.update("INSERT INTO storage_usage_logs (subscription_id, delta_bytes, after_bytes, feature_type, "
                + "reference_type, reference_id, action, created_at) VALUES (?, 5000, 5000, 'BULLETIN', "
                + "'bulletin_attachments', ?, 'UPLOAD', NOW())", scope.subscriptionId(), legacyId);
        DbState before = state(scope, documentId);

        assertStatus(deleteAttachment(scope.creator(), documentId, legacyId), 204);

        DbState after = state(scope, documentId);
        assertThat(after.attachmentIds()).isEmpty();
        assertThat(after.usedBytes()).isEqualTo(before.usedBytes());
        assertThat(after.fileCount()).isEqualTo(before.fileCount());
        assertThat(after.usageLogs()).isEqualTo(before.usageLogs());
    }

    @ParameterizedTest(name = "{displayName} [{0}]")
    @ValueSource(strings = {"TEAM", "ORGANIZATION"})
    @DisplayName("AC-6 新旧の添付が混在する回覧を削除すると、計上済みの分だけ減り、実体は両方消える")
    void 新旧混在の回覧の削除(String type) throws Exception {
        Scope scope = newScope(type);
        Long documentId = newDraft(scope);
        seedLegacyAttachment(scope, documentId, 5_000L);
        DbState before = state(scope, documentId);
        assertStatus(register(scope.creator(), documentId,
                uploaded(scope, documentId, scope.creator(), PDF, 300L)), 201);
        assertStatus(register(scope.creator(), documentId,
                uploaded(scope, documentId, scope.creator(), PDF, 40L)), 201);
        assertThat(usedBytes(scope)).as("計上されている").isEqualTo(before.usedBytes() + 340L);

        assertStatus(deleteDocument(scope, scope.admin(), documentId), 204);

        DbState after = state(scope, documentId);
        assertThat(after.deleted()).isTrue();
        assertThat(after.usedBytes()).isEqualTo(before.usedBytes());
        assertThat(after.fileCount()).isEqualTo(before.fileCount());
        assertThat(after.acls().values()).as("ダウンロードできる束縛が残らない").doesNotContain("CLAIMED");
        assertConfirmedObjects(Set.of());
    }

    private List<Map<String, Object>> usageLogs(Scope scope) {
        return jdbc.queryForList("SELECT delta_bytes, feature_type, reference_id, action, actor_id "
                + "FROM storage_usage_logs WHERE subscription_id = ? ORDER BY id", scope.subscriptionId());
    }

    // ─── AC-8 保存先の障害 ─────────────────────────────

    @ParameterizedTest(name = "{displayName} [{0} の障害]")
    @EnumSource(value = InMemoryObjectStorage.Op.class, names = {"HEAD", "COPY"})
    @DisplayName("AC-8 登録中の保存先の障害は 5xx のまま返し、何も増えない")
    void 登録中の保存先の障害(InMemoryObjectStorage.Op failing) throws Exception {
        Scope scope = newScope("TEAM");
        Long documentId = newDraft(scope);
        Pending file = uploaded(scope, documentId, scope.creator(), PDF, 100L);
        storage.failOn(failing, failing == InMemoryObjectStorage.Op.HEAD
                ? StorageErrorCode.DOWNLOAD_FAILED : StorageErrorCode.UPLOAD_FAILED);
        DbState before = state(scope, documentId);

        Response response = register(scope.creator(), documentId, file);

        assertThat(response.status()).as(response.body()).isBetween(500, 599);
        assertNothingChanged(scope, documentId, before, Set.of());
    }

    @Test
    @DisplayName("AC-8 コピーは済んだが、続く確認で保存先が落ちたら 5xx。何も増えず、コピー先も残さない")
    void コピー後の確認で保存先が落ちる() throws Exception {
        Scope scope = newScope("TEAM");
        Long documentId = newDraft(scope);
        Pending file = uploaded(scope, documentId, scope.creator(), PDF, 100L);
        storage.afterCopy(() -> storage.failOn(InMemoryObjectStorage.Op.HEAD, StorageErrorCode.DOWNLOAD_FAILED));
        DbState before = state(scope, documentId);

        Response response = register(scope.creator(), documentId, file);

        assertThat(response.status()).as(response.body()).isBetween(500, 599);
        assertNothingChanged(scope, documentId, before, Set.of());
    }

    @Test
    @DisplayName("AC-8 presign で URL を作れなければ 5xx で、保留 ACL も残らない")
    void presignの保存先の障害() throws Exception {
        Scope scope = newScope("TEAM");
        Long documentId = newDraft(scope);
        storage.failOn(InMemoryObjectStorage.Op.SIGN_UPLOAD, StorageErrorCode.PRESIGNED_URL_FAILED);
        DbState before = state(scope, documentId);

        Response response = presign(scope.creator(), documentId, PDF, 100L);

        assertThat(response.status()).as(response.body()).isBetween(500, 599);
        assertNothingChanged(scope, documentId, before, Set.of());
    }

    // ─── トランザクションの外 ───────────────────────────

    @Test
    @DisplayName("AC-8 登録中の保存先への問い合わせ・コピーの時点で、実トランザクションが無い。コピー先の実体も確かめる")
    void 保存先とのやり取りはトランザクションの外() throws Exception {
        Scope scope = newScope("TEAM");
        Long documentId = newDraft(scope);
        Pending file = uploaded(scope, documentId, scope.creator(), PDF, 100L);

        assertStatus(register(scope.creator(), documentId, file), 201);

        assertThat(storage.calls(InMemoryObjectStorage.Op.COPY)).singleElement().satisfies(copy -> {
            assertConfirmedKeyOf(file.fileKey(), copy.key());
            assertThat(copy.inTransaction()).as("コピー中のトランザクション").isFalse();
        });
        List<InMemoryObjectStorage.Call> heads = storage.calls(InMemoryObjectStorage.Op.HEAD);
        assertThat(heads).as("問い合わせ中のトランザクション").allSatisfy(head ->
                assertThat(head.inTransaction()).isFalse());
        assertThat(heads).extracting(InMemoryObjectStorage.Call::key).as("コピー先の実体を確かめる")
                .contains(storage.calls(InMemoryObjectStorage.Op.COPY).get(0).key());
        assertThat(storage.calls(InMemoryObjectStorage.Op.DELETE)).as("一時側の削除中のトランザクション").isNotEmpty()
                .allSatisfy(delete -> assertThat(delete.inTransaction()).isFalse());
    }

    @Test
    @DisplayName("AC-8 登録に失敗したときのコピー先の削除も、実トランザクションの外")
    void 失敗時の後始末もトランザクションの外() throws Exception {
        Scope scope = newScope("TEAM");
        Long documentId = newDraft(scope);
        Pending file = uploaded(scope, documentId, scope.creator(), PDF, 100L);
        storage.beforeCopy(() -> setPlanBytes(scope, 0));

        assertError(register(scope.creator(), documentId, file), 409, "STORAGE_QUOTA_001");

        String copied = storage.calls(InMemoryObjectStorage.Op.COPY).get(0).key();
        assertThat(storage.calls(InMemoryObjectStorage.Op.DELETE)).singleElement().satisfies(delete -> {
            assertThat(delete.key()).as("自分のコピー先だけを消す").isEqualTo(copied);
            assertThat(delete.inTransaction()).as("削除中のトランザクション").isFalse();
        });
        assertThat(storage.exists(file.fileKey())).as("再送できるよう一時側は残す").isTrue();
    }

    @Test
    @DisplayName("一時キーの形でない fileKey は台帳に無いキーと同じ 404。上の階層を指しても登録済みの添付に当たらない")
    void 一時キーの形でないキーは拒否() throws Exception {
        Scope scope = newScope("TEAM");
        Long documentId = newDraft(scope);
        seedLegacyAttachment(scope, documentId, 10L);
        Pending file = uploaded(scope, documentId, scope.creator(), PDF, 100L);
        Response registered = register(scope.creator(), documentId, file);
        assertStatus(registered, 201);
        String confirmedKey = data(registered).path("fileKey").asText();
        String documentFolder = file.fileKey().substring(0, file.fileKey().lastIndexOf('/'));
        DbState before = state(scope, documentId);
        Set<String> confirmed = storage.confirmedKeys();

        for (String fileKey : List.of(documentFolder, documentFolder + "/", file.fileKey() + "/", confirmedKey,
                "tmp/" + confirmedKey)) {
            assertError(register(scope.creator(), documentId, fileKey, PDF, 100L), 404, "STORAGE_005");
        }
        assertNothingChanged(scope, documentId, before, confirmed);
    }

    // ─── AC-19 登録後の差し替え ────────────────────────

    @Test
    @DisplayName("AC-19 登録後・配布後に同じアップロード URL で上書きしても、あて先に渡る中身は変わらない")
    void 登録後の上書きは配布される中身を変えない() throws Exception {
        Scope scope = newScope("TEAM");
        Long documentId = newDraft(scope);
        Response presigned = presign(scope.creator(), documentId, PDF, 100L);
        assertStatus(presigned, 200);
        String uploadUrl = data(presigned).path("uploadUrl").asText();
        storage.putByUrl(uploadUrl, "押印する前の中身", 100L);
        Response registered = register(scope.creator(), documentId, data(presigned).path("fileKey").asText(), PDF,
                100L);
        assertStatus(registered, 201);
        Long attachmentId = data(registered).path("id").asLong();

        storage.putByUrl(uploadUrl, "差し替えた中身", 100L);
        assertStatus(documentAction(scope, scope.admin(), documentId, "activate"), 200);
        storage.putByUrl(uploadUrl, "さらに差し替えた中身", 100L);

        Response download = downloadUrl(scope.recipient(), documentId, attachmentId);
        assertStatus(download, 200);
        assertThat(storage.getByUrl(data(download).path("downloadUrl").asText())).isEqualTo("押印する前の中身");
    }

    @Test
    @DisplayName("AC-19 登録が確定したら、一時側の実体は消える")
    void 登録後に一時側は消える() throws Exception {
        Scope scope = newScope("TEAM");
        Long documentId = newDraft(scope);
        Pending file = uploaded(scope, documentId, scope.creator(), PDF, 100L);
        Response registered = register(scope.creator(), documentId, file);
        assertStatus(registered, 201);
        awaitTemporaryRemoved(file);
        assertThat(storage.confirmedKeys()).containsExactly(data(registered).path("fileKey").asText());
    }

    private void awaitTemporaryRemoved(Pending file) {
        await("一時側の実体が消える").atMost(Duration.ofSeconds(5)).pollInterval(Duration.ofMillis(50))
                .until(() -> !storage.exists(file.fileKey()));
    }

    // ─── AC-20 再送 ─────────────────────────────────

    @Test
    @DisplayName("AC-20 同じ fileKey の再送は、一時側が消えた後でも同じ添付を返し、件数・使用量が増えない")
    void 登録の再送は冪等() throws Exception {
        Scope scope = newScope("TEAM");
        Long documentId = newDraft(scope);
        Pending file = uploaded(scope, documentId, scope.creator(), PDF, 100L);
        Response first = register(scope.creator(), documentId, file);
        assertStatus(first, 201);
        awaitTemporaryRemoved(file);
        DbState after = state(scope, documentId);
        assertThat(after.attachmentIds()).containsExactly(data(first).path("id").asLong());

        Response second = register(scope.creator(), documentId, file);

        assertThat(second.status()).as(second.body()).isBetween(200, 299);
        assertThat(data(second).path("id").asLong()).isEqualTo(data(first).path("id").asLong());
        String confirmedKey = data(first).path("fileKey").asText();
        assertThat(data(second).path("fileKey").asText()).isEqualTo(confirmedKey);
        assertNothingChanged(scope, documentId, after, Set.of(confirmedKey));
    }
}
