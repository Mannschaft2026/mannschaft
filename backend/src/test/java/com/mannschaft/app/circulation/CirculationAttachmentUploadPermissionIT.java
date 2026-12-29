package com.mannschaft.app.circulation;

import com.mannschaft.app.support.test.MembershipTestHelper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.Set;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261227-0758 試練: 回覧の添付の presign・登録・削除を、誰が・いつできるか（AC-1・AC-2・AC-3）。
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261227-0758 回覧の添付の権限と時期（presign・登録・削除）")
class CirculationAttachmentUploadPermissionIT extends AbstractCirculationAttachmentFlowIT {

    private static final Long ABSENT_DOCUMENT_ID = 9_227_075_800_000L;

    enum Op { PRESIGN, REGISTER, DELETE }

    enum Persona {
        CREATOR, ADMIN, DEPUTY_ADMIN, RECIPIENT_MEMBER, NON_RECIPIENT_MEMBER, LEFT_CREATOR, OTHER_TENANT_ADMIN,
        SYSTEM_ADMIN_OUTSIDE, SYSTEM_ADMIN_RECIPIENT, ANONYMOUS;

        boolean canManage() {
            return this == CREATOR || this == ADMIN || this == DEPUTY_ADMIN;
        }

        /** 回覧中なら読めるが、添付は管理できない人。 */
        boolean readsOnlyWhenActive() {
            return this == RECIPIENT_MEMBER || this == SYSTEM_ADMIN_RECIPIENT;
        }
    }

    // ─── AC-1 ───────────────────────────────────

    static Stream<Arguments> managers() {
        return Stream.of("TEAM", "ORGANIZATION").flatMap(type ->
                Stream.of(Persona.CREATOR, Persona.ADMIN, Persona.DEPUTY_ADMIN)
                        .map(persona -> Arguments.of(type, persona)));
    }

    @ParameterizedTest(name = "{displayName} [{0} の {1}]")
    @MethodSource("managers")
    @DisplayName("AC-1 下書きに presign → PUT → 登録でき、件数が合い、配布後にあて先が同じ中身を開ける")
    void 下書きに添付を付けて配布できる(String type, Persona persona) throws Exception {
        Scope scope = newScope(type);
        Long documentId = newDraft(scope);
        Long actor = actor(scope, persona);

        Response presigned = presign(actor, documentId, PDF, 1234L);
        assertStatus(presigned, 200);
        String temporaryKey = data(presigned).path("fileKey").asText();
        assertThat(temporaryKey).as("アップロード先は一時側")
                .startsWith("tmp/circulation/" + type + "/" + scope.id() + "/" + documentId + "/");
        storage.putByUrl(data(presigned).path("uploadUrl").asText(), "議事録の中身", 1234L);

        Response registered = register(actor, documentId, temporaryKey, PDF, 1234L);
        assertStatus(registered, 201);
        assertThat(data(registered).path("fileKey").asText()).as("登録後は確定キー")
                .isEqualTo(confirmedKey(temporaryKey));
        Long attachmentId = data(registered).path("id").asLong();
        DbState after = state(scope, documentId);
        assertThat(after.attachmentIds()).containsExactly(attachmentId);
        assertThat(after.attachmentCount()).isEqualTo(1);

        assertStatus(documentAction(scope, scope.admin(), documentId, "activate"), 200);
        Response download = downloadUrl(scope.recipient(), documentId, attachmentId);
        assertStatus(download, 200);
        assertThat(storage.getByUrl(data(download).path("downloadUrl").asText())).isEqualTo("議事録の中身");
    }

    // ─── AC-2 ───────────────────────────────────

    static Stream<Arguments> afterDraft() {
        return Stream.of(CirculationStatus.ACTIVE, CirculationStatus.COMPLETED, CirculationStatus.CANCELLED)
                .flatMap(status -> Stream.of(Op.PRESIGN, Op.REGISTER).map(op -> Arguments.of(status, op)));
    }

    @ParameterizedTest(name = "{displayName} [{0} への {1}]")
    @MethodSource("afterDraft")
    @DisplayName("AC-2 下書きでない回覧への presign・登録は 409 CIRCULATION_005 で、何も増えない")
    void 下書き以外には添付できない(CirculationStatus status, Op op) throws Exception {
        Scope scope = newScope("TEAM");
        Long documentId = newDocument(scope, status, scope.creator(), scope.recipient());
        Pending file = uploaded(scope, documentId, scope.creator(), PDF, 100L);
        DbState before = state(scope, documentId);

        Response response = perform(op, scope.creator(), documentId, file, null);

        assertError(response, 409, "CIRCULATION_005");
        assertNothingChanged(scope, documentId, before, Set.of());
        assertThat(storage.calls(InMemoryObjectStorage.Op.SIGN_UPLOAD)).as("アップロード URL を作らない").isEmpty();
    }

    // ─── AC-3 ───────────────────────────────────

    static Stream<Arguments> matrix() {
        return Stream.of("TEAM", "ORGANIZATION").flatMap(type ->
                Stream.of(CirculationStatus.DRAFT, CirculationStatus.ACTIVE).flatMap(status ->
                        Stream.of(Persona.values()).flatMap(persona ->
                                Stream.of(Op.values()).map(op -> Arguments.of(type, status, persona, op)))));
    }

    /**
     * 読めない人は存在しない回覧と本文まで同じ 404、読めるが管理できない人は 403、管理できる人は下書きなら成功・
     * 回覧中なら状態違いの 409、未ログインは 401。拒否では何も変わらない。
     */
    @ParameterizedTest(name = "{displayName} [{0} {1} {2} {3}]")
    @MethodSource("matrix")
    @DisplayName("AC-3 権限表（操作 × チーム/組織 × 利用者 × 下書き/回覧中）")
    void 権限表(String type, CirculationStatus status, Persona persona, Op op) throws Exception {
        Scope scope = newScope(type);
        Long actor = actor(scope, persona);
        Long createdBy = persona == Persona.LEFT_CREATOR ? actor : scope.creator();
        Long documentId = persona == Persona.SYSTEM_ADMIN_RECIPIENT
                ? newDocument(scope, status, createdBy, scope.recipient(), actor)
                : newDocument(scope, status, createdBy, scope.recipient());
        Long attachmentId = seedLegacyAttachment(scope, documentId, 10L);
        // 本人の名義の保留 ACL と実体をそろえ、権限以外の理由（キーの持ち主違い等）で止まらないようにする
        Pending file = uploaded(scope, documentId, actor == null ? scope.creator() : actor, PDF, 100L);
        DbState before = state(scope, documentId);
        Set<String> confirmedBefore = storage.confirmedKeys();

        Response response = perform(op, actor, documentId, file, attachmentId);

        if (persona.canManage() && status == CirculationStatus.DRAFT) {
            assertStatus(response, switch (op) {
                case PRESIGN -> 200;
                case REGISTER -> 201;
                case DELETE -> 204;
            });
            return;
        }
        if (persona == Persona.ANONYMOUS) {
            assertStatus(response, 401);
        } else if (persona.canManage()) {
            assertError(response, 409, op == Op.DELETE ? "CIRCULATION_020" : "CIRCULATION_005");
        } else if (persona.readsOnlyWhenActive() && status == CirculationStatus.ACTIVE) {
            assertError(response, 403, "COMMON_002");
        } else {
            assertError(response, 404, "CIRCULATION_001");
            Response absent = perform(op, actor, ABSENT_DOCUMENT_ID, file, attachmentId);
            assertThat(response).as("存在しない回覧と、状態も本文も同じ").isEqualTo(absent);
        }
        assertNothingChanged(scope, documentId, before, confirmedBefore);
        assertThat(storage.calls(InMemoryObjectStorage.Op.SIGN_UPLOAD)).as("アップロード URL を作らない").isEmpty();
        assertThat(storage.calls(InMemoryObjectStorage.Op.COPY)).as("保存先でコピーしない").isEmpty();
    }

    // ─── 判定順（読取 → 権限 → 状態 → 入力 → 容量） ─────

    @ParameterizedTest(name = "{displayName} [{0}]")
    @CsvSource({"PRESIGN", "REGISTER"})
    @DisplayName("判定順: 入力（形式・サイズ）と容量より先に、読めない 404・権限 403・状態 409 を返す")
    void 入力より先に権限と状態を判定する(Op op) throws Exception {
        Scope scope = newScope("TEAM");
        Scope other = newScope("TEAM");
        Long active = newDocument(scope, CirculationStatus.ACTIVE, scope.creator(), scope.recipient());
        setPlanBytes(scope, 1L);

        assertError(performInvalid(op, scope, other.admin(), active), 404, "CIRCULATION_001");
        assertError(performInvalid(op, scope, scope.recipient(), active), 403, "COMMON_002");
        assertError(performInvalid(op, scope, scope.admin(), active), 409, "CIRCULATION_005");
        assertError(performInvalid(op, scope, scope.admin(), newDraft(scope)), 400, "CIRCULATION_027");
    }

    /** 許可外の形式で、容量も超えている要求。 */
    private Response performInvalid(Op op, Scope scope, Long actor, Long documentId) throws Exception {
        return perform(op, actor, documentId, uploaded(scope, documentId, actor, "application/zip", 100L), null);
    }

    private Response perform(Op op, Long actor, Long documentId, Pending file, Long attachmentId) throws Exception {
        return switch (op) {
            case PRESIGN -> presign(actor, documentId, file.contentType(), file.size());
            case REGISTER -> register(actor, documentId, file);
            case DELETE -> deleteAttachment(actor, documentId, attachmentId);
        };
    }

    private Long actor(Scope scope, Persona persona) {
        return switch (persona) {
            case CREATOR -> scope.creator();
            case ADMIN -> scope.admin();
            case DEPUTY_ADMIN -> scope.deputy();
            case RECIPIENT_MEMBER -> scope.recipient();
            case NON_RECIPIENT_MEMBER -> scope.member();
            case LEFT_CREATOR -> inTx(() -> {
                Long id = newUser();
                joinScope(scope, id);
                em.flush();
                leaveScope(scope, id);
                return id;
            });
            case OTHER_TENANT_ADMIN -> newScope(scope.type()).admin();
            case SYSTEM_ADMIN_OUTSIDE -> inTx(this::newSystemAdmin);
            case SYSTEM_ADMIN_RECIPIENT -> inTx(() -> {
                Long id = newSystemAdmin();
                joinScope(scope, id);
                return id;
            });
            case ANONYMOUS -> null;
        };
    }

    private Long newSystemAdmin() {
        Long id = newUser();
        MembershipTestHelper.insertUserRole(em, id, "SYSTEM_ADMIN", null, null);
        return id;
    }
}
