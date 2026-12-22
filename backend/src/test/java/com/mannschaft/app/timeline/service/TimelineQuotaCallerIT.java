package com.mannschaft.app.timeline.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.common.storage.acl.StorageAclContentReference;
import com.mannschaft.app.common.storage.acl.StorageAclScope;
import com.mannschaft.app.common.storage.acl.StorageAclService;
import com.mannschaft.app.common.visibility.perf.SqlIntentCounter;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.timeline.PostStatus;
import com.mannschaft.app.timeline.dto.CreateAttachmentRequest;
import com.mannschaft.app.timeline.dto.CreatePostRequest;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * CMP-261217-0206 試練（呼び出し元・タイムライン・実 DB）: 添付の計上を一括の within-quota 1 回で行い（A6）、下書きでも計上し
 * （AC-21c、F04.1:1781）、超過なら投稿ごと巻き戻る（AC-22）。使用量ログは添付ごとに順に加算した after を持つ（AC-45b）。
 * 契約とプランへの SELECT は添付の件数で増えない（AC-45a・A6）。
 *
 * <p>山田さんの個人（PERSONAL）の投稿に IMAGE を付ける（R2 を呼ばないので {@code @MockitoBean} は足さない）。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261217-0206 タイムライン添付の一括の上限判定（実 DB）")
class TimelineQuotaCallerIT extends AbstractMySqlIntegrationTest {

    @Autowired private TimelinePostService timelinePostService;
    @Autowired private StorageAclService storageAclService;
    @Autowired private ObjectMapper mapper;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private EntityManager em;
    @Autowired private PlatformTransactionManager transactionManager;

    private final List<String> keys = new ArrayList<>();
    private Long yamada;
    private Long planId;
    private Long subscriptionId;

    @BeforeEach
    void prepare() {
        yamada = 9_261_217_600_000L + ThreadLocalRandom.current().nextLong(100_000_000L);
        new TransactionTemplate(transactionManager).executeWithoutResult(s ->
                MembershipTestHelper.insertActiveUser(em, yamada));
        planId = insert("INSERT INTO storage_plans (name, scope_level, included_bytes, max_bytes, price_monthly, "
                + "price_per_extra_gb, is_default, sort_order, created_at, updated_at) VALUES ('0206 個人', 'PERSONAL', "
                + "1000000, NULL, 0, NULL, FALSE, 99, NOW(), NOW())");
        subscriptionId = insert("INSERT INTO storage_subscriptions (scope_type, scope_id, plan_id, used_bytes, "
                + "file_count, created_at, updated_at) VALUES ('PERSONAL', " + yamada + ", " + planId
                + ", 0, 0, NOW(), NOW())");
    }

    @AfterEach
    void cleanUp() {
        List<Long> posts = jdbc.queryForList("SELECT id FROM timeline_posts WHERE user_id = ?", Long.class, yamada);
        for (Long id : posts) {
            jdbc.update("DELETE FROM timeline_post_attachments WHERE timeline_post_id = ?", id);
        }
        jdbc.update("DELETE FROM timeline_posts WHERE user_id = ?", yamada);
        for (String key : keys) {
            jdbc.update("DELETE FROM storage_acls WHERE file_key = ?", key);
        }
        jdbc.update("DELETE FROM storage_usage_logs WHERE subscription_id = ?", subscriptionId);
        jdbc.update("DELETE FROM storage_subscriptions WHERE id = ?", subscriptionId);
        jdbc.update("DELETE FROM storage_plans WHERE id = ?", planId);
        jdbc.update("DELETE FROM users WHERE id = ?", yamada);
    }

    @Test
    @DisplayName("AC-21c 下書き（DRAFT）に添付 2 件を付けると、下書きの時点で計上する（used=30・ログ 2 行）")
    void AC21c_下書きでも計上する() throws Exception {
        timelinePostService.createPost(post(PostStatus.DRAFT, 10L, 20L), yamada);

        assertThat(usedBytes()).isEqualTo(30L);
        assertThat(logs()).isEqualTo(2);
        assertThat(count("SELECT COUNT(*) FROM timeline_posts WHERE user_id = ? AND status = 'DRAFT'", yamada))
                .isEqualTo(1);
    }

    @Test
    @DisplayName("AC-22 添付の合計が上限を超えると 409。投稿・添付行・ACL の claim・ログがすべて巻き戻り、投稿は 0 件のまま")
    void AC22_合計の超過は投稿ごと巻き戻る() throws Exception {
        jdbc.update("UPDATE storage_plans SET included_bytes = 100 WHERE id = ?", planId);
        CreatePostRequest request = post(PostStatus.PUBLISHED, 60L, 60L);

        assertThatThrownBy(() -> timelinePostService.createPost(request, yamada))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(ex -> assertThat(((ResponseStatusException) ex).getStatusCode()).isEqualTo(HttpStatus.CONFLICT));

        assertThat(count("SELECT COUNT(*) FROM timeline_posts WHERE user_id = ?", yamada)).isZero();
        assertThat(count("SELECT COUNT(*) FROM timeline_post_attachments a JOIN timeline_posts p "
                + "ON p.id = a.timeline_post_id WHERE p.user_id = ?", yamada)).isZero();
        for (String key : keys) {
            assertThat(jdbc.queryForObject("SELECT status FROM storage_acls WHERE file_key = ?", String.class, key))
                    .isEqualTo("PENDING");
        }
        assertThat(logs()).isZero();
        assertThat(usedBytes()).isZero();
    }

    @Test
    @DisplayName("AC-22b 添付の合計が long の上限を超える（Long.MAX_VALUE と 1）と、500 にせず容量超過と同じ 409。投稿・添付行・ACL の claim・ログは残らない")
    void AC22b_合計の桁あふれは容量超過と同じ409() throws Exception {
        CreatePostRequest request = post(PostStatus.PUBLISHED, Long.MAX_VALUE, 1L);

        assertThatThrownBy(() -> timelinePostService.createPost(request, yamada))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(ex -> assertThat(((ResponseStatusException) ex).getStatusCode()).isEqualTo(HttpStatus.CONFLICT));

        assertNothingRecorded();
    }

    @Test
    @DisplayName("AC-22c 境界: 合計がちょうど Long.MAX_VALUE（Long.MAX_VALUE - 1 と 1）は桁あふれではなく、上限の判定で 409。何も残らない")
    void AC22c_合計がちょうどlongの上限なら上限の判定で409() throws Exception {
        CreatePostRequest request = post(PostStatus.PUBLISHED, Long.MAX_VALUE - 1, 1L);

        assertThatThrownBy(() -> timelinePostService.createPost(request, yamada))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(ex -> assertThat(((ResponseStatusException) ex).getStatusCode()).isEqualTo(HttpStatus.CONFLICT));

        assertNothingRecorded();
    }

    private void assertNothingRecorded() {
        assertThat(count("SELECT COUNT(*) FROM timeline_posts WHERE user_id = ?", yamada)).isZero();
        assertThat(count("SELECT COUNT(*) FROM timeline_post_attachments a JOIN timeline_posts p "
                + "ON p.id = a.timeline_post_id WHERE p.user_id = ?", yamada)).isZero();
        for (String key : keys) {
            assertThat(jdbc.queryForObject("SELECT status FROM storage_acls WHERE file_key = ?", String.class, key))
                    .isEqualTo("PENDING");
        }
        assertThat(logs()).isZero();
        assertThat(usedBytes()).isZero();
    }

    @Test
    @DisplayName("AC-45b 使用量ログの行数は添付の数と同じで、各行の after は順に加算した値（10・30・60）")
    void AC45b_ログは添付ごとに順に加算したafterを持つ() throws Exception {
        timelinePostService.createPost(post(PostStatus.PUBLISHED, 10L, 20L, 30L), yamada);

        assertThat(jdbc.queryForList("SELECT after_bytes FROM storage_usage_logs WHERE subscription_id = ? ORDER BY id",
                Long.class, subscriptionId)).containsExactly(10L, 30L, 60L);
        assertThat(usedBytes()).isEqualTo(60L);
    }

    @Test
    @DisplayName("AC-45a 添付 1 件と 10 件で、契約（storage_subscriptions）とプラン（storage_plans）への SELECT の回数が増えない")
    void AC45a_添付の件数で契約とプランのSELECTが増えない() throws Exception {
        CreatePostRequest one = post(PostStatus.PUBLISHED, 10L);
        long[] ten = new long[10];
        java.util.Arrays.fill(ten, 10L);
        CreatePostRequest many = post(PostStatus.PUBLISHED, ten);

        List<String> sqlOne = capture(() -> timelinePostService.createPost(one, yamada));
        List<String> sqlTen = capture(() -> timelinePostService.createPost(many, yamada));

        assertThat(selectsOn(sqlOne, "storage_subscriptions")).as("計測できている（契約を読んでいる）").isPositive();
        assertThat(selectsOn(sqlTen, "storage_subscriptions")).as("契約への SELECT（1 件: %d）", selectsOn(sqlOne,
                "storage_subscriptions")).isEqualTo(selectsOn(sqlOne, "storage_subscriptions"));
        assertThat(selectsOn(sqlTen, "storage_plans")).as("プランへの SELECT（1 件: %d）", selectsOn(sqlOne,
                "storage_plans")).isEqualTo(selectsOn(sqlOne, "storage_plans"));
        assertThat(usedBytes()).isEqualTo(110L);
    }

    // ── 準備 ──────────────────────────────────────────────────────────────

    private CreatePostRequest post(PostStatus status, long... sizes) throws Exception {
        List<CreateAttachmentRequest> attachments = new ArrayList<>();
        for (long size : sizes) {
            String key = "timeline/PERSONAL/" + yamada + "/0206-" + UUID.randomUUID() + ".png";
            keys.add(key);
            new TransactionTemplate(transactionManager).executeWithoutResult(s -> storageAclService.registerPending(key,
                    yamada, StorageAclScope.personal(yamada), "image/png", Duration.ofMinutes(10),
                    new StorageAclContentReference("TIMELINE_SCOPE", "PERSONAL:" + yamada)));
            attachments.add(mapper.readValue("{\"attachmentType\":\"IMAGE\",\"fileKey\":\"" + key
                    + "\",\"fileSize\":" + size + "}", CreateAttachmentRequest.class));
        }
        return new CreatePostRequest("0206 練習の写真", "PERSONAL", yamada.toString(), "USER",
                null, null, null, null, null, attachments, status, null, null);
    }

    private static List<String> capture(Runnable action) {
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
}
