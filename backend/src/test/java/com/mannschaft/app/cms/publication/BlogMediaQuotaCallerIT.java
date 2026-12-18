package com.mannschaft.app.cms.publication;

import com.mannschaft.app.common.visibility.perf.SqlIntentCounter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * CMP-261217-0206 試練（呼び出し元・ブログの媒体・実 DB）: 確定時に契約行のロック後の値で上限を判定し（A1・A2）、超過で巻き戻ると
 * 何も残らず、動画は multipart の補償（abort、失敗時は補償台帳）が働く。部外者の確定は容量を動かさない。
 * AC-15i・AC-16i・AC-29・AC-43a・AC-43b（ブログ側）。
 *
 * <p>R2 は {@link BlogPublicationMediaSupport} の {@code @MockitoBean}（同じ構成キー）。AC-16i・AC-43 は、山田さんの個人の契約行を
 * 別の取引が未コミットの加算で握る間に動画の発行を走らせ、presign 前の目安の判定（ロックを取らない読み取り）は通り、確定時の
 * within-quota がロック待ちの後に最新の値で超過を判定することを、{@code performance_schema.data_lock_waits} で観測して作る。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261217-0206 ブログの媒体の確定時の上限判定（実 DB）")
class BlogMediaQuotaCallerIT extends BlogPublicationMediaSupport {

    private static final long VIDEO_BYTES = 2_000L;
    private static final long HOLDER_BYTES = 2_000L;

    private final List<String> uploadIds = new ArrayList<>();

    @AfterEach
    void removeCompensationRows() {
        for (String uploadId : uploadIds) {
            jdbc.update("DELETE FROM multipart_abort_cleanups WHERE upload_id = ?", uploadId);
            jdbc.update("DELETE FROM multipart_upload_sessions WHERE upload_id = ?", uploadId);
        }
    }

    // ── AC-15i: 画像の確定 ─────────────────────────────────────────────────

    @Test
    @DisplayName("AC-15i 画像の確定で上限を超えると 409 CMS_023。媒体は UPLOADING・ACL は PENDING のまま、used とログは不変")
    void AC15i_画像の確定の超過は何も確定しない() throws Exception {
        MvcResult issued = send(post("/api/v1/blog/media/upload-url"), c.yamada, Map.of(
                "media_type", "IMAGE", "content_type", "image/png", "file_size", SIZE,
                "scope_type", "PERSONAL", "scope_id", c.yamada));
        assertThat(outcome(issued)).isEqualTo("200");
        long mediaId = data(issued).path("media_id").asLong();
        String key = data(issued).path("file_key").asText();
        scopePlan("PERSONAL", c.yamada, SIZE - 1, null, null, 0);

        MvcResult result = send(post("/api/v1/blog/media/{id}/complete", mediaId), c.yamada, null);

        assertThat(outcome(result)).isEqualTo("409 CMS_023");
        assertThat(jdbc.queryForObject("SELECT processing_status FROM blog_media_uploads WHERE id = ?", String.class,
                mediaId)).isEqualTo("UPLOADING");
        assertThat(aclStatus(key)).isEqualTo("PENDING");
        assertThat(personalUsed()).isZero();
        assertThat(logs("PERSONAL", c.yamada)).isZero();
    }

    // ── AC-29: 部外者の確定 ───────────────────────────────────────────────

    @Test
    @DisplayName("AC-29 部外者（野球部の部長）がサッカー部の媒体の mediaId で complete すると 404 STORAGE_005。サッカー部の used とログは不変")
    void AC29_部外者の確定は容量を動かさない() throws Exception {
        MvcResult issued = send(post("/api/v1/blog/media/upload-url"), c.bucho, Map.of(
                "media_type", "IMAGE", "content_type", "image/png", "file_size", SIZE,
                "scope_type", "TEAM", "scope_id", c.soccer));
        assertThat(outcome(issued)).isEqualTo("200");
        long mediaId = data(issued).path("media_id").asLong();

        MvcResult result = send(post("/api/v1/blog/media/{id}/complete", mediaId), c.outsider, null);

        assertThat(outcome(result)).isEqualTo("404 STORAGE_005");
        assertThat(jdbc.queryForObject("SELECT processing_status FROM blog_media_uploads WHERE id = ?", String.class,
                mediaId)).isEqualTo("UPLOADING");
        assertThat(teamUsed(c.soccer)).isZero();
        assertThat(logs("TEAM", c.soccer)).isZero();
    }

    // ── AC-16i・AC-43a・AC-43b: 動画（ロック待ちの後に超過） ─────────────────

    @Test
    @DisplayName("AC-16i・AC-43a ロック待ちの後に超過した動画は 409 CMS_023。媒体の行・セッション・ACL・ログは残らず、その uploadId を 1 回だけ abort")
    void AC16i_AC43a_動画の超過は何も残さずabortする() throws Exception {
        String uploadId = stubMultipart();

        MvcResult result = videoWhileHeld();

        assertThat(outcome(result)).isEqualTo("409 CMS_023");
        assertNothingLeft(uploadId);
        verify(r2StorageService, times(1)).abortMultipartUpload(anyString(), org.mockito.ArgumentMatchers.eq(uploadId));
        assertThat(count("SELECT COUNT(*) FROM multipart_abort_cleanups WHERE upload_id = ?", uploadId)).isZero();
    }

    @Test
    @DisplayName("AC-43b abort が失敗したときは補償台帳にその uploadId が登録される")
    void AC43b_abortの失敗は補償台帳に残す() throws Exception {
        String uploadId = stubMultipart();
        willThrow(new IllegalStateException("R2 の abort に失敗")).given(r2StorageService)
                .abortMultipartUpload(anyString(), anyString());

        MvcResult result = videoWhileHeld();

        assertThat(outcome(result)).isEqualTo("409 CMS_023");
        assertNothingLeft(uploadId);
        assertThat(count("SELECT COUNT(*) FROM multipart_abort_cleanups WHERE upload_id = ?", uploadId)).isEqualTo(1);
    }

    @Test
    @DisplayName("AC-16i 対照: 握られていなければ同じ動画は 200 で、used が 1 回だけ進む（abort は呼ばない）")
    void AC16i_対照_上限内の動画は計上される() throws Exception {
        String uploadId = stubMultipart();
        scopePlan("PERSONAL", c.yamada, HOLDER_BYTES + VIDEO_BYTES - 1, null, null, 0);

        MvcResult result = send(post("/api/v1/blog/media/upload-url"), c.yamada, videoBody());

        assertThat(outcome(result)).isEqualTo("200");
        assertThat(personalUsed()).isEqualTo(VIDEO_BYTES);
        assertThat(logs("PERSONAL", c.yamada)).isEqualTo(1);
        verify(r2StorageService, never()).abortMultipartUpload(anyString(), anyString());
        assertThat(count("SELECT COUNT(*) FROM multipart_upload_sessions WHERE upload_id = ?", uploadId)).isEqualTo(1);
    }

    // ── 準備と観測 ────────────────────────────────────────────────────────

    // ── AC-45a（A3）: ブログ複製の一括の加算 ─────────────────────────────────

    @Test
    @DisplayName("AC-45a A3 承認で画像 1 枚と 10 枚を複製しても、掲載先の契約とプランへの SELECT の回数は変わらない（一括の加算を 1 回）")
    void AC45a_A3_複製の枚数で契約とプランのSELECTが増えない() throws Exception {
        teamPlan(c.soccer, 1_000_000L, null, null, 0);
        UUID one = applyWithImages(1);
        UUID ten = applyWithImages(10);

        List<String> sqlOne = captureSql(() -> approveOk(one));
        List<String> sqlTen = captureSql(() -> approveOk(ten));

        long subOne = selectsOn(sqlOne, "storage_subscriptions");
        long planOne = selectsOn(sqlOne, "storage_plans");
        System.out.printf("[0206 AC-45a A3] 1 枚: subscriptions=%d plans=%d / 10 枚: subscriptions=%d plans=%d%n",
                subOne, planOne, selectsOn(sqlTen, "storage_subscriptions"), selectsOn(sqlTen, "storage_plans"));
        assertThat(subOne).as("計測できている（掲載先の契約を読んでいる）").isPositive();
        assertThat(selectsOn(sqlTen, "storage_subscriptions")).as("契約への SELECT（1 枚: %d）", subOne)
                .isEqualTo(subOne);
        assertThat(selectsOn(sqlTen, "storage_plans")).as("プランへの SELECT（1 枚: %d）", planOne)
                .isEqualTo(planOne);
        assertThat(teamUsed(c.soccer)).as("11 枚分が計上される").isEqualTo(11 * SIZE);
    }

    private UUID applyWithImages(int images) throws Exception {
        StringBuilder body = new StringBuilder();
        for (int i = 0; i < images; i++) {
            body.append(img(uploadPersonal(c.yamada))).append("\n");
        }
        return applyToSoccer(createPersonal(c.yamada, body.toString(), null));
    }

    private void approveOk(UUID id) {
        try {
            assertThat(outcome(approve(c.bucho, id, approveBody(requestVersion(id), "MEMBERS_ONLY"))))
                    .as("承認").isEqualTo("200");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static List<String> captureSql(Runnable action) {
        try (SqlIntentCounter.CurrentThreadCapture capture = SqlIntentCounter.captureCurrentThread()) {
            action.run();
            return capture.capturedSqls();
        }
    }

    private static long selectsOn(List<String> sqls, String table) {
        return sqls.stream().map(sql -> sql.toLowerCase(Locale.ROOT))
                .filter(sql -> sql.stripLeading().startsWith("select") && sql.contains(" " + table + " "))
                .count();
    }

    private String stubMultipart() {
        String uploadId = "upl-0206-" + UUID.randomUUID();
        uploadIds.add(uploadId);
        given(r2StorageService.createMultipartUpload(anyString(), anyString())).willReturn(uploadId);
        return uploadId;
    }

    private static Map<String, Object> videoBody(long yamada) {
        return Map.of("media_type", "VIDEO", "content_type", "video/mp4", "file_size", VIDEO_BYTES,
                "scope_type", "PERSONAL", "scope_id", yamada);
    }

    private Map<String, Object> videoBody() {
        return videoBody(c.yamada);
    }

    /**
     * 上限は「握られた加算」と動画のどちらか単独なら入る値にする。別の取引が +2000 を未コミットで握る間に動画（2000）を発行し、
     * presign 前の目安の判定は古い値（0）で通り、確定時の within-quota が契約行のロック待ちに入るのを観測してから解放する。
     */
    private MvcResult videoWhileHeld() throws Exception {
        scopePlan("PERSONAL", c.yamada, HOLDER_BYTES + VIDEO_BYTES - 1, null, null, 0);
        Long subscriptionId = jdbc.queryForObject("SELECT id FROM storage_subscriptions WHERE scope_type = 'PERSONAL' "
                + "AND scope_id = ?", Long.class, c.yamada);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try {
            Future<?> holder = pool.submit(() -> new TransactionTemplate(transactionTemplate.getTransactionManager())
                    .executeWithoutResult(s -> {
                        jdbc.update("UPDATE storage_subscriptions SET used_bytes = used_bytes + ? WHERE id = ?",
                                HOLDER_BYTES, subscriptionId);
                        locked.countDown();
                        try {
                            if (!release.await(60, TimeUnit.SECONDS)) {
                                throw new IllegalStateException("解放待ちが時間切れ");
                            }
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            throw new IllegalStateException(e);
                        }
                    }));
            assertThat(locked.await(30, TimeUnit.SECONDS)).isTrue();
            Future<MvcResult> video = pool.submit(() -> send(post("/api/v1/blog/media/upload-url"), c.yamada,
                    videoBody()));
            awaitSubscriptionLockWait(video);
            release.countDown();
            holder.get(60, TimeUnit.SECONDS);
            return video.get(60, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    private void assertNothingLeft(String uploadId) {
        assertThat(count("SELECT COUNT(*) FROM blog_media_uploads WHERE uploader_id = ? AND media_type = 'VIDEO'",
                c.yamada)).as("媒体の行").isZero();
        assertThat(count("SELECT COUNT(*) FROM multipart_upload_sessions WHERE upload_id = ?", uploadId))
                .as("multipart のセッション").isZero();
        assertThat(count("SELECT COUNT(*) FROM storage_acls WHERE owner_id = ? AND file_key LIKE 'blog/%'", c.yamada))
                .as("ACL").isZero();
        assertThat(logs("PERSONAL", c.yamada)).as("使用量ログ").isZero();
        assertThat(personalUsed()).as("握られた加算だけが残る").isEqualTo(HOLDER_BYTES);
    }

    private long personalUsed() {
        return jdbc.queryForObject("SELECT used_bytes FROM storage_subscriptions WHERE scope_type = 'PERSONAL' "
                + "AND scope_id = ?", Long.class, c.yamada);
    }

    private long logs(String scopeType, Long scopeId) {
        return count("SELECT COUNT(*) FROM storage_usage_logs l JOIN storage_subscriptions s ON s.id = l.subscription_id "
                + "WHERE s.scope_type = ? AND s.scope_id = ?", scopeType, scopeId);
    }

    private String aclStatus(String key) {
        return jdbc.queryForObject("SELECT status FROM storage_acls WHERE file_key = ?", String.class, key);
    }

    private long count(String sql, Object... args) {
        return jdbc.queryForObject(sql, Long.class, args);
    }

    private void awaitSubscriptionLockWait(Future<?> contender) throws Exception {
        String sql = "SELECT COUNT(DISTINCT w.REQUESTING_ENGINE_TRANSACTION_ID) FROM performance_schema.data_lock_waits w "
                + "JOIN performance_schema.data_locks l "
                + "ON l.ENGINE = w.ENGINE AND l.ENGINE_LOCK_ID = w.REQUESTING_ENGINE_LOCK_ID "
                + "WHERE l.OBJECT_SCHEMA = DATABASE() AND l.LOCK_TYPE = 'RECORD' "
                + "AND l.OBJECT_NAME = 'storage_subscriptions'";
        try (Connection root = DriverManager.getConnection(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword());
             PreparedStatement statement = root.prepareStatement(sql)) {
            await("契約行のロック待ちが 1 本になる")
                    .atMost(Duration.ofSeconds(30))
                    .pollInterval(Duration.ofMillis(50))
                    .until(() -> {
                        if (contender.isDone()) {
                            throw new AssertionError("ロック待ちに入る前に動画の発行が終わった（競合を再現できていない）: "
                                    + outcome((MvcResult) contender.get()));
                        }
                        try (ResultSet rs = statement.executeQuery()) {
                            return rs.next() && rs.getInt(1) >= 1;
                        }
                    });
        }
    }
}
