package com.mannschaft.app.circulation;

import com.mannschaft.app.support.test.LockDataPageResidency;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * CMP-261227-0758 試練: 添付の登録・削除と、配布開始・取消・回覧の削除・別の登録との競合（AC-7・AC-20）と、
 * コピー後に登録を確定できなかったときの後始末。
 *
 * <p>実際に別スレッド・別トランザクションで走らせる。割り込みの位置は sleep ではなく、(1) 先行の操作を未コミットの
 * まま止め、後続が行ロックを待つか終わるまでを {@code performance_schema.data_lock_waits} で観測する、(2) 保存先の
 * コピーの最中（登録がトランザクションの外にいる時）に相手を完了させる、のどちらかで決める。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261227-0758 回覧の添付の競合")
class CirculationAttachmentUploadConcurrencyIT extends AbstractCirculationAttachmentFlowIT {

    private static final long WAIT_SECONDS = 60;
    private static final String RECIPIENTS = "/api/v1/circulations/{documentId}/recipients";
    private static final String STAMP = "/api/v1/circulations/{documentId}/stamp";

    private final ExecutorService pool = Executors.newFixedThreadPool(3);

    @AfterEach
    void stopPool() throws InterruptedException {
        pool.shutdownNow();
        assertThat(pool.awaitTermination(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
    }

    // ─── 先行の操作が文書の行を握っている間に、後続が来る ─────────

    @ParameterizedTest(name = "{displayName} [{0}]")
    @CsvSource({"activate, ACTIVE", "cancel, CANCELLED"})
    @DisplayName("AC-7 配布開始・取消が確定する直前に来た登録は 409 CIRCULATION_005。状態は巻き戻らず、添付も増えない")
    void 状態変更が先なら登録は拒否(String action, String finalStatus) throws Exception {
        Scope scope = newScope("TEAM");
        Long documentId = newDraft(scope);
        Pending file = uploaded(scope, documentId, scope.creator(), PDF, 100L);
        DbState before = state(scope, documentId);

        Race race = race(documentId, () -> documentAction(scope, scope.admin(), documentId, action),
                () -> register(scope.creator(), documentId, file));

        assertStatus(race.first(), 200);
        DbState after = state(scope, documentId);
        assertThat(after.status()).as("確定した状態が後続の登録で巻き戻らない").isEqualTo(finalStatus);
        assertError(race.second(), 409, "CIRCULATION_005");
        assertUnchangedExceptStatus(before, after);
        assertConfirmedObjects(Set.of());
    }

    @Test
    @DisplayName("AC-7 回覧の削除が確定する直前に来た登録は 404。回覧は復活せず、添付も使用量も増えない")
    void 回覧の削除が先なら登録は拒否() throws Exception {
        Scope scope = newScope("TEAM");
        Long documentId = newDraft(scope);
        Pending file = uploaded(scope, documentId, scope.creator(), PDF, 100L);
        DbState before = state(scope, documentId);

        Race race = race(documentId, () -> deleteDocument(scope, scope.admin(), documentId),
                () -> register(scope.creator(), documentId, file));

        assertStatus(race.first(), 204);
        DbState after = state(scope, documentId);
        assertThat(after.deleted()).as("削除した回覧が後続の登録で復活しない").isTrue();
        assertError(race.second(), 404, "CIRCULATION_001");
        assertUnchangedExceptStatus(before, after);
        assertConfirmedObjects(Set.of());
    }

    @Test
    @DisplayName("AC-7 配布開始が確定する直前に来た添付の削除は 409 CIRCULATION_020。配布した添付は消えない")
    void 配布開始が先なら添付の削除は拒否() throws Exception {
        Scope scope = newScope("TEAM");
        Long documentId = newDraft(scope);
        Long attachmentId = seedLegacyAttachment(scope, documentId, 100L);
        DbState before = state(scope, documentId);
        Set<String> confirmed = storage.confirmedKeys();

        Race race = race(documentId, () -> documentAction(scope, scope.admin(), documentId, "activate"),
                () -> deleteAttachment(scope.creator(), documentId, attachmentId));

        assertStatus(race.first(), 200);
        DbState after = state(scope, documentId);
        assertThat(after.status()).as("配布開始が後続の削除で巻き戻らない").isEqualTo("ACTIVE");
        assertError(race.second(), 409, "CIRCULATION_020");
        assertUnchangedExceptStatus(before, after);
        assertConfirmedObjects(confirmed);
    }

    @Test
    @DisplayName("AC-7 添付の削除が確定する直前に来た配布開始は成功し、件数は削除後の数のまま")
    void 添付の削除が先なら配布開始後の件数は合う() throws Exception {
        Scope scope = newScope("TEAM");
        Long documentId = newDraft(scope);
        Long attachmentId = seedLegacyAttachment(scope, documentId, 100L);

        Race race = race(documentId, () -> deleteAttachment(scope.creator(), documentId, attachmentId),
                () -> documentAction(scope, scope.admin(), documentId, "activate"));

        assertStatus(race.first(), 204);
        assertStatus(race.second(), 200);
        DbState after = state(scope, documentId);
        assertThat(after.status()).isEqualTo("ACTIVE");
        assertThat(after.attachmentIds()).isEmpty();
        assertThat(after.attachmentCount()).as("削除前の件数で上書きしない").isZero();
    }

    // ─── 登録が文書の行を握って容量の行を待つ間に、相手が来る ─────────

    @Test
    @DisplayName("AC-7 登録の確定の途中に来た配布開始: どちらが先でも、配布開始の後に添付が増えず、件数と使用量が合う")
    void 登録の確定中の配布開始() throws Exception {
        Scope scope = newScope("TEAM");
        Long documentId = newDraft(scope);
        Pending file = uploaded(scope, documentId, scope.creator(), PDF, 100L);
        DbState before = state(scope, documentId);

        MidRegistration result = duringRegistration(scope, documentId, file,
                () -> documentAction(scope, scope.admin(), documentId, "activate"));

        assertStatus(result.rival(), 200);
        DbState after = state(scope, documentId);
        assertThat(after.status()).isEqualTo("ACTIVE");
        if (result.rivalFinishedFirst()) {
            assertError(result.registration(), 409, "CIRCULATION_005");
        } else {
            assertStatus(result.registration(), 201);
        }
        int added = result.registration().status() == 201 ? 1 : 0;
        assertThat(after.attachmentIds()).hasSize(added);
        assertThat(after.attachmentCount()).as("attachment_count と行数").isEqualTo(added);
        assertThat(after.usedBytes()).isEqualTo(before.usedBytes() + added * 100L);
    }

    @Test
    @DisplayName("AC-7 登録の確定の途中に来た回覧の削除: どちらが先でも、使用量・束縛・実体が残らない")
    void 登録の確定中の回覧の削除() throws Exception {
        Scope scope = newScope("TEAM");
        Long documentId = newDraft(scope);
        Pending file = uploaded(scope, documentId, scope.creator(), PDF, 100L);
        DbState before = state(scope, documentId);

        MidRegistration result = duringRegistration(scope, documentId, file,
                () -> deleteDocument(scope, scope.admin(), documentId));

        assertStatus(result.rival(), 204);
        if (result.rivalFinishedFirst()) {
            assertError(result.registration(), 404, "CIRCULATION_001");
        } else {
            assertStatus(result.registration(), 201);
        }
        DbState after = state(scope, documentId);
        assertThat(after.deleted()).isTrue();
        assertThat(after.usedBytes()).isEqualTo(before.usedBytes());
        assertThat(after.fileCount()).isEqualTo(before.fileCount());
        assertThat(after.acls().values()).doesNotContain("CLAIMED");
        assertConfirmedObjects(Set.of());
    }

    // ─── 保存先でコピーしている最中に、相手が完了する ─────────────

    @Test
    @DisplayName("AC-7 コピーの最中に配布開始が完了したら、登録は 409 CIRCULATION_005 で、コピー先も消える")
    void コピー中に配布開始が完了() throws Exception {
        Scope scope = newScope("TEAM");
        Long documentId = newDraft(scope);
        Pending file = uploaded(scope, documentId, scope.creator(), PDF, 100L);
        DbState before = state(scope, documentId);

        Response registration = registerWithRivalDuringCopy(scope, documentId, file, 200,
                () -> documentAction(scope, scope.admin(), documentId, "activate"));

        assertError(registration, 409, "CIRCULATION_005");
        DbState after = state(scope, documentId);
        assertThat(after.status()).isEqualTo("ACTIVE");
        assertUnchangedExceptStatus(before, after);
        assertConfirmedObjects(Set.of());
    }

    @Test
    @DisplayName("AC-7 コピーの最中に回覧の削除が完了したら、登録は 404 で、コピー先も消える")
    void コピー中に回覧の削除が完了() throws Exception {
        Scope scope = newScope("TEAM");
        Long documentId = newDraft(scope);
        Pending file = uploaded(scope, documentId, scope.creator(), PDF, 100L);
        DbState before = state(scope, documentId);

        Response registration = registerWithRivalDuringCopy(scope, documentId, file, 204,
                () -> deleteDocument(scope, scope.admin(), documentId));

        assertError(registration, 404, "CIRCULATION_001");
        DbState after = state(scope, documentId);
        assertThat(after.deleted()).isTrue();
        assertUnchangedExceptStatus(before, after);
        assertConfirmedObjects(Set.of());
    }

    @Test
    @DisplayName("AC-6/AC-8 コピーの最中に容量が埋まり DB への登録に失敗したら 409 STORAGE_QUOTA_001 で、コピー先も消える")
    void DBの登録に失敗したらコピー先を消す() throws Exception {
        Scope scope = newScope("TEAM");
        Long documentId = newDraft(scope);
        Pending file = uploaded(scope, documentId, scope.creator(), PDF, 100L);
        CountDownLatch copied = new CountDownLatch(1);
        storage.beforeCopy(() -> {
            setPlanBytes(scope, usedBytes(scope) + 99L);
            copied.countDown();
        });
        DbState before = state(scope, documentId);

        Response registration = register(scope.creator(), documentId, file);

        assertThat(copied.getCount()).as("コピーまで進んだ").isZero();
        assertError(registration, 409, "STORAGE_QUOTA_001");
        assertNothingChanged(scope, documentId, before, Set.of());
    }

    // ─── 登録どうし ────────────────────────────────

    @Test
    @DisplayName("AC-7 9件ある回覧へ2件を同時に登録すると、1件だけ通り、もう1件は CIRCULATION_024。10件を超えない")
    void 同時登録で十一件目を作らない() throws Exception {
        Scope scope = newScope("TEAM");
        Long documentId = newDraft(scope);
        for (int i = 0; i < 9; i++) {
            seedLegacyAttachment(scope, documentId, 1L);
        }
        assertOnlyOneOfTwoIsAdded(scope, documentId, 1L, 10, "CIRCULATION_024", 400);
    }

    @Test
    @DisplayName("AC-7 残り 10MB の回覧へ 6MB を2件同時に登録すると、1件だけ通り、もう1件は CIRCULATION_026")
    void 同時登録で合計を超えない() throws Exception {
        Scope scope = newScope("TEAM");
        Long documentId = newDraft(scope);
        seedLegacyAttachment(scope, documentId, MAX_FILE_SIZE);
        seedLegacyAttachment(scope, documentId, MAX_FILE_SIZE);
        assertOnlyOneOfTwoIsAdded(scope, documentId, 6 * MB, 3, "CIRCULATION_026", 413);
    }

    private void assertOnlyOneOfTwoIsAdded(Scope scope, Long documentId, long size, int expectedRows,
                                           String rejectionCode, int rejectionStatus) throws Exception {
        Pending one = uploaded(scope, documentId, scope.creator(), PDF, size);
        Pending two = uploaded(scope, documentId, scope.admin(), PDF, size);
        DbState before = state(scope, documentId);
        int objectsBefore = storage.confirmedKeys().size();

        List<Response> responses = simultaneously(
                () -> register(scope.creator(), documentId, one), () -> register(scope.admin(), documentId, two));

        DbState after = state(scope, documentId);
        assertThat(after.attachmentIds()).as("応答: " + responses).hasSize(expectedRows);
        assertThat(after.attachmentCount()).as("attachment_count と行数").isEqualTo(expectedRows);
        assertThat(after.usedBytes()).isEqualTo(before.usedBytes() + size);
        assertThat(responses).filteredOn(response -> response.status() == 201).hasSize(1);
        assertError(responses.stream().filter(response -> response.status() != 201).findFirst().orElseThrow(),
                rejectionStatus, rejectionCode);
        await("負けた側のコピー先が消える").atMost(Duration.ofSeconds(5)).pollInterval(Duration.ofMillis(50))
                .untilAsserted(() -> assertThat(storage.confirmedKeys()).hasSize(objectsBefore + 1));
    }

    @Test
    @DisplayName("AC-20 同じ fileKey を同時に登録しても添付は1件で、両方に同じ添付を返し、その実体は残る")
    void 同じキーの同時登録() throws Exception {
        Scope scope = newScope("TEAM");
        Long documentId = newDraft(scope);
        Pending file = uploaded(scope, documentId, scope.creator(), PDF, 100L);
        DbState before = state(scope, documentId);
        Callable<Response> registration = () -> register(scope.creator(), documentId, file);

        List<Response> responses = simultaneously(registration, registration);

        assertThat(responses).as("どちらも成功").allSatisfy(response ->
                assertThat(response.status()).as(response.body()).isBetween(200, 299));
        DbState after = state(scope, documentId);
        assertThat(after.attachmentIds()).hasSize(1);
        assertThat(after.attachmentCount()).isEqualTo(1);
        for (Response response : responses) {
            assertThat(data(response).path("id").asLong()).isEqualTo(after.attachmentIds().get(0));
        }
        assertThat(after.usedBytes()).isEqualTo(before.usedBytes() + 100L);
        assertThat(after.fileCount()).isEqualTo(before.fileCount() + 1);
        // 後始末（一時側の削除など）が終わってから、確定側の実体が巻き添えで消えていないことを見る
        await("一時側の実体が消える").atMost(Duration.ofSeconds(5)).pollInterval(Duration.ofMillis(50))
                .until(() -> !storage.exists(file.fileKey()));
        await("確定側の実体は消えないまま").during(Duration.ofMillis(500)).atMost(Duration.ofSeconds(5))
                .until(() -> storage.confirmedKeys().equals(
                        Set.of(data(responses.get(0)).path("fileKey").asText())));
    }

    // ─── 文書を書き換えるほかの操作と、添付の登録・配布開始・回覧の削除 ───────

    /** 文書の行を書き換える、添付以外の操作。 */
    enum Edit {
        UPDATE, ADD_RECIPIENT, REMOVE_RECIPIENT, COMMENT;

        int successStatus() {
            return switch (this) {
                case UPDATE -> 200;
                case REMOVE_RECIPIENT -> 204;
                case ADD_RECIPIENT, COMMENT -> 201;
            };
        }
    }

    @ParameterizedTest(name = "{displayName} [{0}]")
    @EnumSource(Edit.class)
    @DisplayName("AC-1/AC-7 登録の確定の途中に来た本文更新・あて先の増減・コメントは、添付の件数を古い値へ戻さない")
    void 登録と交差した編集は件数を戻さない(Edit edit) throws Exception {
        Scope scope = newScope("TEAM");
        Long documentId = newDocument(scope, CirculationStatus.DRAFT, scope.creator(), scope.recipient(),
                scope.deputy());
        Pending file = uploaded(scope, documentId, scope.creator(), PDF, 100L);

        MidRegistration result = duringRegistration(scope, documentId, file, () -> edit(edit, scope, documentId));

        assertStatus(result.registration(), 201);
        assertStatus(result.rival(), edit.successStatus());
        DbState after = state(scope, documentId);
        assertThat(after.attachmentIds()).hasSize(1);
        assertThat(after.attachmentCount()).as("attachment_count と行数").isEqualTo(1);
        assertThat(after.status()).isEqualTo("DRAFT");
        assertEdited(edit, documentId);
    }

    @ParameterizedTest(name = "{displayName} [{0}]")
    @EnumSource(Edit.class)
    @DisplayName("AC-7 配布開始が確定する直前に来た本文更新は 409、あて先の増減・コメントは通り、どれも下書きへ戻さない")
    void 配布開始と交差した編集は状態を戻さない(Edit edit) throws Exception {
        Scope scope = newScope("TEAM");
        Long documentId = newDocument(scope, CirculationStatus.DRAFT, scope.creator(), scope.recipient(),
                scope.deputy());
        seedLegacyAttachment(scope, documentId, 10L);

        Race race = race(documentId, () -> documentAction(scope, scope.admin(), documentId, "activate"),
                () -> edit(edit, scope, documentId));

        assertStatus(race.first(), 200);
        DbState after = state(scope, documentId);
        assertThat(after.status()).as("配布開始が巻き戻らない").isEqualTo("ACTIVE");
        assertThat(after.attachmentCount()).isEqualTo(1);
        if (edit == Edit.UPDATE) {
            assertError(race.second(), 409, "CIRCULATION_005");
            assertThat(column(documentId, "title")).isEqualTo("0758 回覧");
        } else {
            assertStatus(race.second(), edit.successStatus());
            assertEdited(edit, documentId);
        }
    }

    @ParameterizedTest(name = "{displayName} [{0}]")
    @EnumSource(Edit.class)
    @DisplayName("AC-7 回覧の削除が確定する直前に来た本文更新・あて先の増減・コメントは、削除した回覧を復活させない")
    void 削除と交差した編集は回覧を復活させない(Edit edit) throws Exception {
        Scope scope = newScope("TEAM");
        Long documentId = newDocument(scope, CirculationStatus.DRAFT, scope.creator(), scope.recipient(),
                scope.deputy());

        Race race = race(documentId, () -> deleteDocument(scope, scope.admin(), documentId),
                () -> edit(edit, scope, documentId));

        assertStatus(race.first(), 204);
        assertThat(state(scope, documentId).deleted()).as("削除した回覧が復活しない").isTrue();
        if (edit != Edit.COMMENT) {
            assertError(race.second(), 404, "CIRCULATION_001");
        }
    }

    @ParameterizedTest(name = "{displayName} [{0}]")
    @ValueSource(strings = {"skip", "adminSkip", "correct"})
    @DisplayName("あて先の削除と、同じあて先のスキップ・強制スキップ・押印訂正は、どちらも文書の行から順にロックする（逆順で止まらない）")
    void あて先の削除と受信者の操作のロック順(String action) throws Exception {
        Scope scope = newScope("TEAM");
        Long documentId = newDocument(scope, CirculationStatus.ACTIVE, scope.creator(), scope.recipient());
        if ("correct".equals(action)) {
            jdbc.update("UPDATE circulation_recipients SET status = 'STAMPED', stamped_at = NOW() "
                    + "WHERE document_id = ?", documentId);
            jdbc.update("UPDATE circulation_documents SET stamped_count = 1 WHERE id = ?", documentId);
        }

        // 後続が文書より先にあて先の行を取りに行くと、文書の行のロック待ちが観測できず、ここで時間切れになる
        Race race = race(documentId,
                () -> call(scope.admin(), delete(RECIPIENTS + "/{recipientId}", documentId,
                        recipientId(documentId, scope.recipient()))),
                () -> switch (action) {
                    case "skip" -> call(scope.recipient(), post(STAMP + "/skip", documentId));
                    case "adminSkip" -> call(scope.admin(), jsonBody(
                            post(RECIPIENTS + "/{userId}/skip", documentId, scope.recipient()),
                            "{\"reason\":\"退会したため\"}"));
                    default -> call(scope.recipient(), jsonBody(post(STAMP + "/correct", documentId),
                            "{\"reason\":\"押し間違い\"}"));
                });

        assertStatus(race.first(), 204);
        assertThat(race.second().status()).as(race.second().body()).isEqualTo(404);
        assertThat(state(scope, documentId).status()).isEqualTo("ACTIVE");
        assertThat(column(documentId, "total_recipient_count")).isEqualTo("0");
    }

    private Response edit(Edit edit, Scope scope, Long documentId) throws Exception {
        return switch (edit) {
            case UPDATE -> call(scope.admin(), jsonBody(
                    patch("/api/v1/teams/{teamId}/circulations/{documentId}", scope.id(), documentId),
                    "{\"title\":\"改題\"}"));
            case ADD_RECIPIENT -> call(scope.admin(), jsonBody(post(RECIPIENTS, documentId),
                    "{\"recipients\":[{\"userId\":" + scope.member() + ",\"sortOrder\":2}]}"));
            case REMOVE_RECIPIENT -> call(scope.admin(), delete(RECIPIENTS + "/{recipientId}", documentId,
                    recipientId(documentId, scope.deputy())));
            case COMMENT -> call(scope.creator(), jsonBody(
                    post("/api/v1/circulations/{documentId}/comments", documentId), "{\"body\":\"確認お願いします\"}"));
        };
    }

    private void assertEdited(Edit edit, Long documentId) {
        assertThat(column(documentId, "title")).isEqualTo(edit == Edit.UPDATE ? "改題" : "0758 回覧");
        assertThat(column(documentId, "comment_count")).isEqualTo(edit == Edit.COMMENT ? "1" : "0");
        assertThat(column(documentId, "total_recipient_count")).isEqualTo(switch (edit) {
            case ADD_RECIPIENT -> "3";
            case REMOVE_RECIPIENT -> "1";
            default -> "2";
        });
    }

    private String column(Long documentId, String name) {
        return jdbc.queryForObject("SELECT " + name + " FROM circulation_documents WHERE id = ?", String.class,
                documentId);
    }

    private Long recipientId(Long documentId, Long userId) {
        return jdbc.queryForObject("SELECT id FROM circulation_recipients WHERE document_id = ? AND user_id = ?",
                Long.class, documentId, userId);
    }

    private static MockHttpServletRequestBuilder jsonBody(MockHttpServletRequestBuilder request, String body) {
        return request.contentType(MediaType.APPLICATION_JSON).content(body);
    }

    // ─── 走らせ方 ─────────────────────────────────

    /** 先行（{@code first}）と後続（{@code second}）の応答。 */
    private record Race(Response first, Response second) {
    }

    /** 登録と、その途中に来た相手の応答。 */
    private record MidRegistration(Response registration, Response rival, boolean rivalFinishedFirst) {
    }

    /** 文書の行の状態（配布開始・取消・削除）以外が変わっていないこと。 */
    private static void assertUnchangedExceptStatus(DbState before, DbState after) {
        assertThat(after).isEqualTo(new DbState(after.status(), after.deleted(), before.attachmentCount(),
                before.attachmentIds(), before.acls(), before.usedBytes(), before.fileCount(), before.usageLogs()));
    }

    /**
     * 先行の API を実行して未コミットのまま止め、後続が文書の行のロック待ちに入るか終わるのを待ってから、
     * 先行をコミットさせる。
     */
    private Race race(Long documentId, Callable<Response> first, Callable<Response> second) throws Exception {
        CountDownLatch executed = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try {
            Future<Response> holder = pool.submit(() -> new TransactionTemplate(transactionManager).execute(status -> {
                Response response = call(first);
                em.flush();
                executed.countDown();
                awaitLatch(release);
                return response;
            }));
            await("先行の操作が未コミットで止まる").atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(20))
                    .failFast("先行の操作が止まらずに終わった", holder::isDone)
                    .until(() -> executed.getCount() == 0);
            Future<Response> contender = pool.submit(second);
            awaitLockWaitOrDone("circulation_documents", documentId, contender);
            release.countDown();
            return new Race(holder.get(WAIT_SECONDS, TimeUnit.SECONDS),
                    contender.get(WAIT_SECONDS, TimeUnit.SECONDS));
        } finally {
            release.countDown();
        }
    }

    /**
     * 容量の契約行を別の取引が握り、登録を「文書の行を確保した後・使用量を加算する前」で止めてから、相手を走らせる。
     */
    private MidRegistration duringRegistration(Scope scope, Long documentId, Pending file,
                                               Callable<Response> rivalCall) throws Exception {
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try {
            Future<?> holder = pool.submit(() -> new TransactionTemplate(transactionManager)
                    .executeWithoutResult(status -> {
                        jdbc.queryForObject("SELECT id FROM storage_subscriptions WHERE id = ? FOR UPDATE",
                                Long.class, scope.subscriptionId());
                        locked.countDown();
                        awaitLatch(release);
                    }));
            assertThat(locked.await(30, TimeUnit.SECONDS)).as("契約行を先に握れた").isTrue();
            Future<Response> registration = pool.submit(() -> register(scope.creator(), documentId, file));
            awaitLockWaitOrDone("storage_subscriptions", scope.subscriptionId(), registration);
            assertThat(registration.isDone())
                    .as("登録は使用量を加算するために容量の契約行を待つ（待たずに終わった＝使用量を計上していない）").isFalse();
            Future<Response> rival = pool.submit(rivalCall);
            awaitLockWaitOrDone("circulation_documents", documentId, rival);
            boolean rivalFinishedFirst = rival.isDone();
            release.countDown();
            holder.get(WAIT_SECONDS, TimeUnit.SECONDS);
            return new MidRegistration(registration.get(WAIT_SECONDS, TimeUnit.SECONDS),
                    rival.get(WAIT_SECONDS, TimeUnit.SECONDS), rivalFinishedFirst);
        } finally {
            release.countDown();
        }
    }

    /** 保存先のコピーの最中に、別スレッドの相手を完了させてから登録を続ける。 */
    private Response registerWithRivalDuringCopy(Scope scope, Long documentId, Pending file, int rivalStatus,
                                                 Callable<Response> rivalCall) throws Exception {
        AtomicReference<Response> rival = new AtomicReference<>();
        storage.beforeCopy(() -> rival.set(call(() ->
                pool.submit(rivalCall).get(WAIT_SECONDS, TimeUnit.SECONDS))));
        Response registration = register(scope.creator(), documentId, file);
        assertThat(rival.get()).as("登録の途中で保存先のコピーが行われ、その間に相手が完了した").isNotNull();
        assertStatus(rival.get(), rivalStatus);
        return registration;
    }

    /**
     * 2つを同時に走らせる。開始と、保存先のコピー（事前の検査を通った後・登録の確定前）で足並みをそろえる。
     * 実装が片方を先に待たせてコピーで出会えないときは、待つのをやめて進む（どちらの順でも不変条件で判定する）。
     */
    private List<Response> simultaneously(Callable<Response> one, Callable<Response> two) throws Exception {
        CyclicBarrier start = new CyclicBarrier(2);
        CyclicBarrier copying = new CyclicBarrier(2);
        storage.beforeCopy(() -> meet(copying, 5));
        Future<Response> first = pool.submit(() -> {
            start.await(30, TimeUnit.SECONDS);
            return one.call();
        });
        Future<Response> second = pool.submit(() -> {
            start.await(30, TimeUnit.SECONDS);
            return two.call();
        });
        return List.of(first.get(WAIT_SECONDS, TimeUnit.SECONDS), second.get(WAIT_SECONDS, TimeUnit.SECONDS));
    }

    private static void meet(CyclicBarrier barrier, long seconds) {
        try {
            barrier.await(seconds, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        } catch (BrokenBarrierException | TimeoutException e) {
            // 相手がコピーへ来ない実装（先に行ロックで直列にする等）。そのまま進む
        }
    }

    private static <T> T call(Callable<T> action) {
        try {
            return action.call();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static void awaitLatch(CountDownLatch latch) {
        try {
            if (!latch.await(WAIT_SECONDS, TimeUnit.SECONDS)) {
                throw new IllegalStateException("解放待ちが時間切れ");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    /** {@code contender} が、表の対象行のロックを待つか、終わるまで待つ。 */
    private void awaitLockWaitOrDone(String table, Long id, Future<?> contender) throws SQLException {
        String sql = "SELECT COUNT(*) FROM performance_schema.data_lock_waits w "
                + "JOIN performance_schema.data_locks l "
                + "ON l.ENGINE = w.ENGINE AND l.ENGINE_LOCK_ID = w.REQUESTING_ENGINE_LOCK_ID "
                + "WHERE l.OBJECT_SCHEMA = DATABASE() AND l.LOCK_TYPE = 'RECORD' AND l.OBJECT_NAME = ?";
        try (Connection root = DriverManager.getConnection(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword());
             PreparedStatement statement = root.prepareStatement(sql)) {
            statement.setString(1, table);
            await(table + " の行ロック待ちに入るか、終わる").atMost(Duration.ofSeconds(30))
                    .pollInterval(Duration.ofMillis(50)).until(() -> {
                        if (contender.isDone()) {
                            return true;
                        }
                        LockDataPageResidency.touch(root, table, id);
                        try (ResultSet rs = statement.executeQuery()) {
                            return rs.next() && rs.getInt(1) >= 1;
                        }
                    });
        }
    }
}
