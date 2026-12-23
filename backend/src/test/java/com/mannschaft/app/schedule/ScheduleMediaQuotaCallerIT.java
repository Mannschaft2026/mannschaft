package com.mannschaft.app.schedule;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.service.AuthTokenService;
import com.mannschaft.app.common.storage.PresignedUploadResult;
import com.mannschaft.app.common.storage.R2StorageService;
import com.mannschaft.app.schedule.entity.ScheduleEntity;
import com.mannschaft.app.schedule.repository.ScheduleRepository;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * CMP-261217-0206 試練（呼び出し元・スケジュールの媒体・実 DB・実 JWT）: 確定時に契約行のロック後の値で上限を判定し（A4・A5）、
 * 超過で巻き戻ると何も残らず、動画は multipart の補償（abort、失敗時は補償台帳）が働く。別のスケジュールでの確定は容量を動かさない。
 * AC-18i・AC-19i・AC-43a・AC-43b（スケジュール側）・AC-44c。
 *
 * <p>R2 は {@code @MockitoBean R2StorageService} だけ（既存の構成キーを共有する）。山田さんの個人のスケジュールに上げる
 * （計上先は山田さんの PERSONAL の契約）。動画の超過は、契約行を別の取引が未コミットの加算で握る間に発行し、presign 前の目安の
 * 判定は古い値で通り、確定時の within-quota がロック待ちの後に超過を判定することを観測して作る。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261217-0206 スケジュールの媒体の確定時の上限判定（実 DB・実 JWT）")
class ScheduleMediaQuotaCallerIT extends AbstractMySqlIntegrationTest {

    private static final long IMAGE_BYTES = 1_024L;
    private static final long VIDEO_BYTES = 2_000L;
    private static final long HOLDER_BYTES = 2_000L;

    @MockitoBean
    private R2StorageService r2StorageService;

    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper mapper;
    @Autowired private AuthTokenService tokens;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private EntityManager em;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private ScheduleRepository scheduleRepository;

    private final List<String> uploadIds = new ArrayList<>();
    private Long yamada;
    private Long schedule;
    private Long otherSchedule;
    private Long planId;
    private Long subscriptionId;

    @BeforeEach
    void prepare() {
        yamada = 9_261_217_500_000L + ThreadLocalRandom.current().nextLong(100_000_000L);
        new TransactionTemplate(transactionManager).executeWithoutResult(s ->
                MembershipTestHelper.insertActiveUser(em, yamada));
        schedule = personalSchedule("0206 練習メモ");
        otherSchedule = personalSchedule("0206 別の予定");
        planId = insert("INSERT INTO storage_plans (name, scope_level, included_bytes, max_bytes, price_monthly, "
                + "price_per_extra_gb, is_default, sort_order, created_at, updated_at) VALUES ('0206 個人', 'PERSONAL', "
                + "1000000, NULL, 0, NULL, FALSE, 99, NOW(), NOW())");
        subscriptionId = insert("INSERT INTO storage_subscriptions (scope_type, scope_id, plan_id, used_bytes, "
                + "file_count, created_at, updated_at) VALUES ('PERSONAL', " + yamada + ", " + planId
                + ", 0, 0, NOW(), NOW())");
        given(r2StorageService.generateUploadUrl(anyString(), anyString(), any(Duration.class))).willAnswer(inv ->
                new PresignedUploadResult("https://upload.invalid/" + inv.getArgument(0), inv.getArgument(0), 600));
        given(r2StorageService.objectExists(anyString())).willReturn(true);
        given(r2StorageService.getObjectSize(anyString())).willReturn(IMAGE_BYTES);
    }

    @AfterEach
    void cleanUp() {
        for (String uploadId : uploadIds) {
            jdbc.update("DELETE FROM multipart_abort_cleanups WHERE upload_id = ?", uploadId);
            jdbc.update("DELETE FROM multipart_upload_sessions WHERE upload_id = ?", uploadId);
        }
        jdbc.update("DELETE FROM storage_acls WHERE owner_id = ?", yamada);
        jdbc.update("DELETE FROM schedule_media_uploads WHERE uploader_id = ?", yamada);
        jdbc.update("DELETE FROM schedules WHERE user_id = ?", yamada);
        jdbc.update("DELETE FROM storage_usage_logs WHERE subscription_id = ?", subscriptionId);
        jdbc.update("DELETE FROM storage_subscriptions WHERE id = ?", subscriptionId);
        jdbc.update("DELETE FROM storage_plans WHERE id = ?", planId);
        jdbc.update("DELETE FROM users WHERE id = ?", yamada);
    }

    // ── AC-18i: 画像の確定 ─────────────────────────────────────────────────

    @Test
    @DisplayName("AC-18i 画像の確定で上限を超えると 409。媒体は UPLOADING・ACL は PENDING のまま、ログは無い")
    void AC18i_画像の確定の超過は何も確定しない() throws Exception {
        JsonNode issued = issueImage(schedule);
        setIncluded(IMAGE_BYTES - 1);

        MvcResult result = http(post("/api/v1/schedules/{s}/media/{m}/complete", schedule,
                issued.path("mediaId").asText()));

        assertThat(result.getResponse().getStatus()).isEqualTo(409);
        assertThat(jdbc.queryForObject("SELECT processing_status FROM schedule_media_uploads WHERE uploader_id = ?",
                String.class, yamada)).isEqualTo("UPLOADING");
        assertThat(jdbc.queryForObject("SELECT status FROM storage_acls WHERE file_key = ?", String.class,
                issued.path("r2Key").asText())).isEqualTo("PENDING");
        assertThat(usedBytes()).isZero();
        assertThat(logs()).isZero();
    }

    // ── AC-44c: 別のスケジュールでの確定 ───────────────────────────────────

    @Test
    @DisplayName("AC-44c 自分の mediaId を別の scheduleId で確定すると 404 STORAGE_005。UUID の使用量ログは無く used も不変")
    void AC44c_別のスケジュールでの確定は容量を動かさない() throws Exception {
        JsonNode issued = issueImage(schedule);

        MvcResult result = http(post("/api/v1/schedules/{s}/media/{m}/complete", otherSchedule,
                issued.path("mediaId").asText()));

        assertThat(outcome(result)).isEqualTo("404 STORAGE_005");
        assertThat(count("SELECT COUNT(*) FROM storage_usage_logs WHERE subscription_id = ? AND reference_uuid IS NOT NULL",
                subscriptionId)).isZero();
        assertThat(usedBytes()).isZero();
    }

    // ── AC-19i・AC-43a・AC-43b: 動画（ロック待ちの後に超過） ─────────────────

    @Test
    @DisplayName("AC-19i・AC-43a ロック待ちの後に超過した動画は 409。媒体の行・セッション・ACL・ログは残らず、その uploadId を 1 回だけ abort")
    void AC19i_AC43a_動画の超過は何も残さずabortする() throws Exception {
        String uploadId = stubMultipart();

        MvcResult result = videoWhileHeld();

        assertThat(result.getResponse().getStatus()).isEqualTo(409);
        assertNothingLeft(uploadId);
        verify(r2StorageService, times(1)).abortMultipartUpload(anyString(), eq(uploadId));
        assertThat(count("SELECT COUNT(*) FROM multipart_abort_cleanups WHERE upload_id = ?", uploadId)).isZero();
    }

    @Test
    @DisplayName("AC-43b abort が失敗したときは補償台帳にその uploadId が登録される")
    void AC43b_abortの失敗は補償台帳に残す() throws Exception {
        String uploadId = stubMultipart();
        willThrow(new IllegalStateException("R2 の abort に失敗")).given(r2StorageService)
                .abortMultipartUpload(anyString(), anyString());

        MvcResult result = videoWhileHeld();

        assertThat(result.getResponse().getStatus()).isEqualTo(409);
        assertNothingLeft(uploadId);
        assertThat(count("SELECT COUNT(*) FROM multipart_abort_cleanups WHERE upload_id = ?", uploadId)).isEqualTo(1);
    }

    // ── 準備と観測 ────────────────────────────────────────────────────────

    private Long personalSchedule(String title) {
        return new TransactionTemplate(transactionManager).execute(s -> scheduleRepository.save(ScheduleEntity.builder()
                .userId(yamada).title(title).startAt(LocalDateTime.now().plusDays(1))
                .eventType(EventType.PRACTICE).visibility(ScheduleVisibility.MEMBERS_ONLY)
                .minViewRole(MinViewRole.MEMBER_PLUS).status(ScheduleStatus.SCHEDULED).build()).getId());
    }

    private JsonNode issueImage(Long scheduleId) throws Exception {
        MvcResult issued = http(json(post("/api/v1/schedules/{s}/media/upload-url", scheduleId), Map.of(
                "mediaType", "IMAGE", "contentType", "image/png", "fileSize", IMAGE_BYTES,
                "fileName", "0206.png")));
        assertThat(outcome(issued)).as("upload-url").isEqualTo("200");
        return mapper.readTree(issued.getResponse().getContentAsString()).path("data");
    }

    private String stubMultipart() {
        String uploadId = "upl-0206-s-" + UUID.randomUUID();
        uploadIds.add(uploadId);
        given(r2StorageService.createMultipartUpload(anyString(), anyString())).willReturn(uploadId);
        return uploadId;
    }

    private void setIncluded(long includedBytes) {
        jdbc.update("UPDATE storage_plans SET included_bytes = ? WHERE id = ?", includedBytes, planId);
    }

    /** 別の取引が +2000 を未コミットで握る間に動画（2000）を発行し、契約行のロック待ちを観測してから解放する。 */
    private MvcResult videoWhileHeld() throws Exception {
        setIncluded(HOLDER_BYTES + VIDEO_BYTES - 1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try {
            Future<?> holder = pool.submit(() -> new TransactionTemplate(transactionManager).executeWithoutResult(s -> {
                jdbc.update("UPDATE storage_subscriptions SET used_bytes = used_bytes + ? WHERE id = ?", HOLDER_BYTES,
                        subscriptionId);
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
            Future<MvcResult> video = pool.submit(() -> http(json(post("/api/v1/schedules/{s}/media/upload-url",
                    schedule), Map.of("mediaType", "VIDEO", "contentType", "video/mp4", "fileSize", VIDEO_BYTES,
                    "fileName", "0206.mp4"))));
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
        assertThat(count("SELECT COUNT(*) FROM schedule_media_uploads WHERE uploader_id = ?", yamada)).as("媒体の行")
                .isZero();
        assertThat(count("SELECT COUNT(*) FROM multipart_upload_sessions WHERE upload_id = ?", uploadId))
                .as("multipart のセッション").isZero();
        assertThat(count("SELECT COUNT(*) FROM storage_acls WHERE owner_id = ?", yamada)).as("ACL").isZero();
        assertThat(logs()).as("使用量ログ").isZero();
        assertThat(usedBytes()).as("握られた加算だけが残る").isEqualTo(HOLDER_BYTES);
    }

    private long usedBytes() {
        return jdbc.queryForObject("SELECT used_bytes FROM storage_subscriptions WHERE id = ?", Long.class,
                subscriptionId);
    }

    private long logs() {
        return count("SELECT COUNT(*) FROM storage_usage_logs WHERE subscription_id = ?", subscriptionId);
    }

    private long count(String sql, Object... args) {
        return jdbc.queryForObject(sql, Long.class, args);
    }

    private Long insert(String sql) {
        KeyHolder holder = new GeneratedKeyHolder();
        jdbc.update(c -> c.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS), holder);
        return holder.getKey().longValue();
    }

    private MockHttpServletRequestBuilder json(MockHttpServletRequestBuilder request, Object body) throws Exception {
        return request.contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsString(body));
    }

    private MvcResult http(MockHttpServletRequestBuilder request) throws Exception {
        request.header("Authorization", "Bearer " + tokens.issueAccessToken(yamada, List.of("MEMBER")));
        return mvc.perform(request).andReturn();
    }

    private String outcome(MvcResult result) throws Exception {
        int status = result.getResponse().getStatus();
        if (status < 400) {
            return String.valueOf(status);
        }
        String body = result.getResponse().getContentAsString();
        String code = body.isBlank() ? null : mapper.readTree(body).path("error").path("code").asText(null);
        return code == null ? String.valueOf(status) : status + " " + code;
    }

    private void awaitSubscriptionLockWait(Future<MvcResult> contender) throws Exception {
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
                                    + outcome(contender.get()));
                        }
                        try (ResultSet rs = statement.executeQuery()) {
                            return rs.next() && rs.getInt(1) >= 1;
                        }
                    });
        }
    }
}
