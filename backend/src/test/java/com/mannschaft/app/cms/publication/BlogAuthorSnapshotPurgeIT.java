package com.mannschaft.app.cms.publication;

import com.fasterxml.jackson.databind.JsonNode;
import com.mannschaft.app.cms.PostStatus;
import com.mannschaft.app.cms.Visibility;
import com.mannschaft.app.cms.entity.UserBlogSettingsEntity;
import com.mannschaft.app.cms.event.UserBlogSettingsPurgeEventListener;
import com.mannschaft.app.common.visibility.perf.SqlIntentCounter;
import com.mannschaft.app.gdpr.dto.RetryResultResponse;
import com.mannschaft.app.gdpr.entity.AccountPurgeCompletionStatusEntity;
import com.mannschaft.app.gdpr.event.AccountPurgedEvent;
import com.mannschaft.app.gdpr.event.AccountPurgeFailureAuditListener;
import com.mannschaft.app.gdpr.service.GdprPurgeRetryFacade;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.web.servlet.MvcResult;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.function.Predicate;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * CMP-261217-1530 退会30日後の強匿名化で、ブログ記事の本名の写し（{@code blog_posts.author_real_name_snapshot}）を
 * 固定文字列「退会済みユーザー」に上書きする（試練）。
 *
 * <p>正本: F19.1 §11.1・F12.3 Phase 2。マスター裁可（2026-12-17）: {@code AccountPurgedEvent} の cms ドメインの
 * 後片付け（{@link UserBlogSettingsPurgeEventListener}・REQUIRES_NEW・非同期）に入れ、完了は既存の domain キー
 * {@code "cms"} で記録し、{@code GdprSettingsPurgeRetryService} と
 * {@code POST /api/v1/system-admin/gdpr/purge-status/{userId}/retry/cms} で再試行できる。写しの author_id は孤児 ID の
 * まま残し（V104.001 裁可）、行は物理削除しない。{@code updated_at}・{@code version} は変えない。</p>
 *
 * <p>検証は論理削除行も読める JDBC（{@link #postRow(long)}）で行う。対象 ID 集合は処理前に {@code author_id} で確定し、
 * ID で照合する（同姓同名の他人の行は対照群として変わらない）。テストのトランザクションは持たない（実 commit を観測する）。</p>
 *
 * <p>性能（AC-9）の計測は {@link SqlIntentCounter}（Hibernate の StatementInspector）で行う。匿名化の UPDATE は
 * JPA（{@code @Modifying} のネイティブクエリ等）経由で発行すること（JdbcTemplate だと捕捉できず AC-9 が落ちる）。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261217-1530 退会30日後のブログ本名写しの匿名化（試練）")
class BlogAuthorSnapshotPurgeIT extends BlogPublicationItSupport {

    private static final String ANON = "退会済みユーザー";
    private static final String DOMAIN = "cms";

    @Autowired
    private JdbcTemplate auditJdbc;
    private static final String RETRY_URL = "/api/v1/system-admin/gdpr/purge-status/{userId}/retry/{domain}";
    private static final Timestamp FIXED_UPDATED_AT = Timestamp.valueOf("2020-01-02 03:04:05");
    private static final Pattern SNAPSHOT_UPDATE = Pattern.compile(
            "^\\s*update\\s+`?blog_posts`?\\b.*author_real_name_snapshot.*", Pattern.DOTALL);
    private static final Pattern BLOG_POSTS = Pattern.compile("\\bblog_posts\\b");

    @Autowired
    private ApplicationEventPublisher events;

    @Autowired
    private GdprPurgeRetryFacade retryFacade;

    @Autowired
    private UserBlogSettingsPurgeEventListener cmsListener;

    @Autowired
    @Qualifier("purge-pool")
    private Executor purgeExecutor;

    private final List<String> triggers = new ArrayList<>();

    @AfterEach
    void dropTriggers() {
        awaitPurgePoolIdle();
        triggers.forEach(t -> rootDdl("DROP TRIGGER IF EXISTS " + t));
        triggers.clear();
    }

    // ═════════════════════════════════════════════════════════════════════
    // 土台
    // ═════════════════════════════════════════════════════════════════════

    /**
     * 山田さん（U）の本名の写しを持つ行（targets）、U の行で写しが元々 NULL の行（ownNull）、
     * 他人の行（controls: 他作者・同姓同名の他人・別テナント）。
     */
    private record World(long user, Set<Long> targets, Set<Long> ownNull, Set<Long> controls, long namesake) {
        Set<Long> all() {
            Set<Long> ids = new HashSet<>(targets);
            ids.addAll(ownNull);
            ids.addAll(controls);
            return ids;
        }
    }

    private World world() {
        long u = c.yamada;
        LocalDateTime now = LocalDateTime.now();
        long source = personalPost(u);
        // 同一掲載元・掲載先の取り下げ済み旧写し（論理削除・旧姓の本名）と、再掲載した新写し（現姓）
        long oldCopy = copyOf(source, u, c.soccer, null, Visibility.MEMBERS_ONLY, PostStatus.PUBLISHED,
                now.minusDays(3)).copyId();
        snapshot(oldCopy, "佐々木 花子", now.minusDays(2));
        long newCopy = copyOf(source, u, c.soccer, null, Visibility.MEMBERS_ONLY, PostStatus.PUBLISHED,
                now.minusHours(1)).copyId();
        snapshot(newCopy, "山田 花子", null);
        // 組織への写し（論理削除済み）
        long orgCopy = copyOf(source, u, null, c.association, Visibility.MEMBERS_ONLY, PostStatus.PUBLISHED,
                now.minusDays(1)).copyId();
        snapshot(orgCopy, "山田 花子", now.minusHours(2));
        // チーム・組織への直接投稿（生存・論理削除）
        long teamDirect = scopePost(c.soccer, null, u, PostStatus.PUBLISHED, Visibility.MEMBERS_ONLY, now.minusDays(1));
        snapshot(teamDirect, "山田 花子", null);
        long orgDirectDeleted = scopePost(null, c.association, u, PostStatus.PUBLISHED, Visibility.MEMBERS_ONLY,
                now.minusDays(1));
        snapshot(orgDirectDeleted, "山田 花子", now.minusHours(3));
        // U の行だが本名の写しが元々 NULL（個人記事・表示名モードのチームの直接投稿）
        long ownNullTeam = scopePost(c.futsal, null, u, PostStatus.PUBLISHED, Visibility.MEMBERS_ONLY, now.minusDays(1));
        snapshot(ownNullTeam, null, null);
        snapshot(source, null, null);

        // 対照群: 他作者・同姓同名の他人・別テナント
        long sato = scopePost(c.soccer, null, c.sato, PostStatus.PUBLISHED, Visibility.MEMBERS_ONLY, now.minusDays(1));
        snapshot(sato, "佐藤 次郎", null);
        long namesake = inTx(() -> {
            Long id = saveUser(c.key, "namesake", "山田", "花子");
            em.flush();
            return id;
        });
        long namesakePost = scopePost(c.futsal, null, namesake, PostStatus.PUBLISHED, Visibility.MEMBERS_ONLY,
                now.minusDays(1));
        snapshot(namesakePost, "山田 花子", null);
        long namesakeCopy = copyOf(personalPost(namesake), namesake, c.soccer, null, Visibility.MEMBERS_ONLY,
                PostStatus.PUBLISHED, now.minusDays(1)).copyId();
        snapshot(namesakeCopy, "山田 花子", now.minusHours(1));
        long outsider = scopePost(c.baseball, null, c.outsider, PostStatus.PUBLISHED, Visibility.MEMBERS_ONLY,
                now.minusDays(1));
        snapshot(outsider, "野球 部長", null);

        World w = new World(u, Set.of(oldCopy, newCopy, orgCopy, teamDirect, orgDirectDeleted),
                Set.of(source, ownNullTeam), Set.of(sato, namesakePost, namesakeCopy, outsider), namesake);
        // 前提: 対象集合は処理前に author_id で確定した集合と一致し、すべて非 NULL の本名を持つ
        assertThat(idsWithSnapshotOf(u)).as("処理前の対象集合（author_id=U かつ本名あり）").isEqualTo(w.targets());
        for (long id : w.targets()) {
            assertThat(postRow(id).get("author_real_name_snapshot")).as("事前に非 NULL の本名").isNotNull()
                    .isNotEqualTo(ANON);
        }
        assertThat(postRow(oldCopy).get("deleted_at")).as("旧写しは論理削除済み").isNotNull();
        assertThat(postRow(orgDirectDeleted).get("deleted_at")).as("直接投稿の論理削除").isNotNull();
        return w;
    }

    /** 本名の写しと論理削除を設定し、updated_at を過去の固定時刻にそろえる（明示代入なので ON UPDATE は働かない）。 */
    private void snapshot(long postId, String realName, LocalDateTime deletedAt) {
        jdbc.update("UPDATE blog_posts SET author_real_name_snapshot = ?, deleted_at = ?, updated_at = ? WHERE id = ?",
                realName, deletedAt == null ? null : Timestamp.valueOf(deletedAt), FIXED_UPDATED_AT, postId);
    }

    private Set<Long> idsWithSnapshotOf(long userId) {
        return new HashSet<>(jdbc.queryForList(
                "SELECT id FROM blog_posts WHERE author_id = ? AND author_real_name_snapshot IS NOT NULL",
                Long.class, userId));
    }

    private Map<Long, Map<String, Object>> rows(Set<Long> ids) {
        Map<Long, Map<String, Object>> rows = new LinkedHashMap<>();
        for (long id : ids) {
            rows.put(id, postRow(id));
        }
        return rows;
    }

    private static Map<String, Object> without(Map<String, Object> row, String... columns) {
        Map<String, Object> copy = new LinkedHashMap<>(row);
        for (String column : columns) {
            copy.remove(column);
        }
        return copy;
    }

    /** AC-1・AC-2・AC-3 の核: 対象だけが「退会済みユーザー」になり、ほかの列とほかの行は 1 バイトも変わらない。 */
    private void assertAnonymized(World w, Map<Long, Map<String, Object>> before) {
        for (long id : w.targets()) {
            Map<String, Object> after = postRow(id);
            assertThat(after.get("author_real_name_snapshot")).as("AC-1 対象 id=%s の本名", id).isEqualTo(ANON);
            assertThat(((Number) after.get("author_id")).longValue()).as("AC-2 author_id は孤児 ID のまま").isEqualTo(w.user());
            assertThat(without(after, "author_real_name_snapshot"))
                    .as("AC-2 対象 id=%s の他列（title・body・deleted_at・version・updated_at 等）", id)
                    .isEqualTo(without(before.get(id), "author_real_name_snapshot"));
        }
        for (long id : w.ownNull()) {
            assertThat(postRow(id)).as("AC-3 本名が元々 NULL の行 id=%s は NULL のまま", id).isEqualTo(before.get(id));
        }
        for (long id : w.controls()) {
            assertThat(postRow(id)).as("AC-3 対照群 id=%s は不変", id).isEqualTo(before.get(id));
        }
        assertThat(idsWithSnapshotOf(w.user())).as("U の本名の写しが 1 件も残らない（すべて固定文字列）")
                .allSatisfy(id -> assertThat(postRow(id).get("author_real_name_snapshot")).isEqualTo(ANON));
    }

    private void pending(long userId) {
        inTx(() -> {
            AccountPurgeCompletionStatusEntity e = new AccountPurgeCompletionStatusEntity();
            e.setUserId(userId);
            e.setEmailHash("a".repeat(64));
            e.setDomainName(DOMAIN);
            e.setStatus("PENDING");
            e.setAttemptedAt(LocalDateTime.now());
            em.persist(e);
            em.flush();
        });
    }

    private Map<String, Object> completion(long userId) {
        return jdbc.queryForMap("SELECT status, retry_count, completed_at FROM account_purge_completion_status "
                + "WHERE user_id = ? AND domain_name = ?", userId, DOMAIN);
    }

    private String status(long userId) {
        return String.valueOf(completion(userId).get("status"));
    }

    private void publishPurge(long userId) {
        inTx(() -> events.publishEvent(new AccountPurgedEvent(userId, "hash-" + userId)));
    }

    private void awaitSuccess(long userId) {
        await().atMost(Duration.ofSeconds(15)).until(() -> "SUCCESS".equals(status(userId)));
    }

    private ThreadPoolTaskExecutor pool() {
        return (ThreadPoolTaskExecutor) purgeExecutor;
    }

    private void awaitPurgePoolIdle() {
        await().atMost(Duration.ofSeconds(15)).until(() ->
                pool().getActiveCount() == 0 && pool().getThreadPoolExecutor().getQueue().isEmpty());
    }

    private long completedTasks() {
        return pool().getThreadPoolExecutor().getCompletedTaskCount();
    }

    private void rootDdl(String sql) {
        try (Connection connection = DriverManager.getConnection(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword());
             Statement statement = connection.createStatement()) {
            statement.execute(sql);
        } catch (SQLException failure) {
            throw new IllegalStateException("試練の trigger DDL 失敗: " + sql, failure);
        }
    }

    private void trigger(String name, String ddl) {
        triggers.add(name);
        rootDdl("DROP TRIGGER IF EXISTS " + name);
        rootDdl(ddl);
    }

    private long userBlogSettings(long userId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM user_blog_settings WHERE user_id = ?", Long.class, userId);
    }

    private void seedUserBlogSettings(long userId) {
        inTx(() -> {
            em.persist(UserBlogSettingsEntity.builder().userId(userId).build());
            em.flush();
        });
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-1・AC-2・AC-3
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-1: 退会の確定（AccountPurgedEvent）で、U の公開写し（取り下げ済み旧写し・再掲載の新写し・論理削除済み）と"
            + "チーム・組織の直接投稿（生存・論理削除）の本名がすべて「退会済みユーザー」になり、cms が SUCCESS になる")
    void ac1_本名の写しを固定文字列に上書き() {
        World w = world();
        Map<Long, Map<String, Object>> before = rows(w.all());
        pending(w.user());
        publishPurge(w.user());
        awaitSuccess(w.user());
        assertAnonymized(w, before);
    }

    @Test
    @DisplayName("AC-2: 匿名化は author_id（孤児 ID）・title・body・deleted_at・version・updated_at を変えない"
            + "（本番と同じ ON UPDATE CURRENT_TIMESTAMP の下でも updated_at が動かない）")
    void ac2_対象外列は不変() {
        World w = world();
        Map<Long, Map<String, Object>> before = rows(w.all());
        pending(w.user());
        String restore = emulateProductionOnUpdate();
        try {
            publishPurge(w.user());
            awaitSuccess(w.user());
            awaitPurgePoolIdle();
        } finally {
            jdbc.execute(restore);
        }
        for (long id : w.targets()) {
            Map<String, Object> after = postRow(id);
            assertThat(after.get("author_real_name_snapshot")).as("前提: 匿名化された").isEqualTo(ANON);
            for (String column : List.of("author_id", "title", "body", "deleted_at", "version", "updated_at",
                    "team_id", "organization_id", "user_id", "status", "source_post_id")) {
                assertThat(after.get(column)).as("AC-2 id=%s の %s", id, column).isEqualTo(before.get(id).get(column));
            }
        }
    }

    /**
     * テスト環境（ddl-auto=create）の {@code blog_posts.updated_at} を本番（V6.002）と同じ
     * {@code ON UPDATE CURRENT_TIMESTAMP} にし、元に戻す DDL を返す。匿名化 UPDATE が updated_at を明示的に据え置かないと
     * 本番では更新時刻が動くため、その差をこの試練で検出する。
     */
    private String emulateProductionOnUpdate() {
        Map<String, Object> column = jdbc.queryForMap("SELECT COLUMN_TYPE, IS_NULLABLE, COLUMN_DEFAULT, EXTRA "
                + "FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'blog_posts' "
                + "AND COLUMN_NAME = 'updated_at'");
        String type = String.valueOf(column.get("COLUMN_TYPE"));
        String nullable = "YES".equals(column.get("IS_NULLABLE")) ? "NULL" : "NOT NULL";
        String precision = type.contains("(") ? type.substring(type.indexOf('(')) : "";
        String original = String.valueOf(column.get("EXTRA"));
        Object def = column.get("COLUMN_DEFAULT");
        String defaultClause = def == null ? "" : (String.valueOf(def).toUpperCase().startsWith("CURRENT_TIMESTAMP")
                ? " DEFAULT " + def : " DEFAULT '" + def + "'");
        String restoreExtra = original.toLowerCase().contains("on update") ? " " + original : "";
        jdbc.execute("ALTER TABLE blog_posts MODIFY COLUMN updated_at " + type + " " + nullable
                + " DEFAULT CURRENT_TIMESTAMP" + precision + " ON UPDATE CURRENT_TIMESTAMP" + precision);
        return "ALTER TABLE blog_posts MODIFY COLUMN updated_at " + type + " " + nullable + defaultClause + restoreExtra;
    }

    @Test
    @DisplayName("AC-3: 他作者・同姓同名の他人・別テナント・本名が元々 NULL の行は不変で、既存の牧場資格（first_published_*）の消去は維持される")
    void ac3_対照群と既存の牧場資格消去() {
        World w = world();
        // U が初公開者として記録された他人の記事（牧場資格）と、他人が初公開者の記事（対照）
        long ranchOfU = scopePost(c.soccer, null, c.sato, PostStatus.PUBLISHED, Visibility.MEMBERS_ONLY,
                LocalDateTime.now().minusDays(1));
        long ranchOfOther = scopePost(c.soccer, null, c.sato, PostStatus.PUBLISHED, Visibility.MEMBERS_ONLY,
                LocalDateTime.now().minusDays(1));
        jdbc.update("UPDATE blog_posts SET author_real_name_snapshot = '佐藤 次郎', first_published_at = ?, "
                + "first_published_author_user_id = ?, updated_at = ? WHERE id = ?",
                Timestamp.valueOf(LocalDateTime.now().minusDays(1)), w.user(), FIXED_UPDATED_AT, ranchOfU);
        jdbc.update("UPDATE blog_posts SET author_real_name_snapshot = '佐藤 次郎', first_published_at = ?, "
                + "first_published_author_user_id = ?, updated_at = ? WHERE id = ?",
                Timestamp.valueOf(LocalDateTime.now().minusDays(1)), c.sato, FIXED_UPDATED_AT, ranchOfOther);
        Map<Long, Map<String, Object>> before = rows(w.all());
        Map<String, Object> ranchOfOtherBefore = postRow(ranchOfOther);
        Map<String, Object> ranchOfUBefore = postRow(ranchOfU);

        pending(w.user());
        publishPurge(w.user());
        awaitSuccess(w.user());

        assertAnonymized(w, before);
        Map<String, Object> ranchAfter = postRow(ranchOfU);
        assertThat(ranchAfter.get("first_published_at")).as("既存の牧場資格の消去").isNull();
        assertThat(ranchAfter.get("first_published_author_user_id")).isNull();
        assertThat(ranchAfter.get("author_real_name_snapshot")).as("他人の記事の本名は変えない").isEqualTo("佐藤 次郎");
        assertThat(without(ranchAfter, "first_published_at", "first_published_author_user_id", "updated_at"))
                .isEqualTo(without(ranchOfUBefore, "first_published_at", "first_published_author_user_id", "updated_at"));
        assertThat(postRow(ranchOfOther)).as("他人が初公開者の記事は不変").isEqualTo(ranchOfOtherBefore);
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-5
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-5: 本名の写しが 0 件の利用者でも例外なく cms を SUCCESS に記録する")
    void ac5_ゼロ件でもSUCCESS() {
        long empty = inTx(() -> {
            Long id = saveUser(c.key, "empty", "空", "太郎");
            em.flush();
            return id;
        });
        assertThat(idsWithSnapshotOf(empty)).isEmpty();
        World w = world();
        Map<Long, Map<String, Object>> before = rows(w.all());
        pending(empty);
        publishPurge(empty);
        awaitSuccess(empty);
        assertThat(completion(empty).get("completed_at")).isNotNull();
        awaitPurgePoolIdle();
        assertThat(rows(w.all())).as("0 件の利用者の後片付けは他人の行（U を含む）に触れない").isEqualTo(before);
        // 陽性対照: 同じ経路で U は匿名化される（0 件の SUCCESS が「何もしない実装」で緑にならないように）
        pending(w.user());
        publishPurge(w.user());
        awaitSuccess(w.user());
        assertAnonymized(w, before);
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-6 トランザクション境界
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-6a: 発行元トランザクションがロールバックされたら後片付けは走らず、commit されたときだけ匿名化される")
    void ac6a_発行元ロールバック() {
        World w = world();
        Map<Long, Map<String, Object>> before = rows(w.all());
        pending(w.user());
        transactionTemplate.executeWithoutResult(tx -> {
            events.publishEvent(new AccountPurgedEvent(w.user(), "hash-" + w.user()));
            tx.setRollbackOnly();
        });
        awaitPurgePoolIdle();
        assertThat(rows(w.all())).as("ロールバックでは何も変わらない").isEqualTo(before);
        assertThat(status(w.user())).isEqualTo("PENDING");

        publishPurge(w.user());
        awaitSuccess(w.user());
        assertAnonymized(w, before);
    }

    @Test
    @DisplayName("AC-6b・AC-6d: 匿名化 UPDATE が失敗したら cms ドメイン全体（個人設定の削除を含む）がロールバックして PENDING に残り、"
            + "実 retry で SUCCESS に回復し、再実行しても対象外は変わらない")
    void ac6b_匿名化失敗で全体ロールバックし実retryで回復() {
        World w = world();
        seedUserBlogSettings(w.user());
        seedUserBlogSettings(c.sato);
        Map<Long, Map<String, Object>> before = rows(w.all());
        String name = "cmp1530_bp_" + w.user();
        trigger(name, "CREATE TRIGGER " + name + " BEFORE UPDATE ON blog_posts FOR EACH ROW BEGIN "
                + "IF OLD.author_id = " + w.user() + " AND NOT (NEW.author_real_name_snapshot <=> OLD.author_real_name_snapshot) "
                + "THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'cmp1530 snapshot anonymize failure'; END IF; END");
        pending(w.user());
        publishPurge(w.user());
        awaitPurgePoolIdle();
        awaitPurgePoolIdle();

        assertThat(status(w.user())).as("AC-6b 匿名化失敗は PENDING に残る").isEqualTo("PENDING");
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(15)).untilAsserted(() ->
        assertThat(auditJdbc.queryForObject("SELECT COUNT(*) FROM audit_logs WHERE event_type = ? AND target_user_id = ? "
                + "AND JSON_UNQUOTE(JSON_EXTRACT(metadata, '$.domain')) = ?", Integer.class,
                AccountPurgeFailureAuditListener.EVENT_TYPE, w.user(), DOMAIN))
                .as("AC-6b 非同期リスナーの失敗は監査ログに残る").isEqualTo(1));
        assertThat(userBlogSettings(w.user())).as("AC-6b 同じドメインの個人設定の削除も巻き戻る").isEqualTo(1);
        assertThat(rows(w.all())).as("AC-6b 本名の写しは変わらない").isEqualTo(before);

        RetryResultResponse failed = retryFacade.retryDomainPurge(w.user(), DOMAIN);
        assertThat(failed.succeeded()).isFalse();
        assertThat(failed.newStatus()).isEqualTo("PENDING");
        assertThat(userBlogSettings(w.user())).isEqualTo(1);

        rootDdl("DROP TRIGGER IF EXISTS " + name);
        RetryResultResponse recovered = retryFacade.retryDomainPurge(w.user(), DOMAIN);
        assertThat(recovered.succeeded()).as("AC-6d 実 retry で回復").isTrue();
        assertThat(recovered.newStatus()).isEqualTo("SUCCESS");
        assertThat(userBlogSettings(w.user())).isZero();
        assertThat(userBlogSettings(c.sato)).as("他人の個人設定は残る").isEqualTo(1);
        assertAnonymized(w, before);

        Map<Long, Map<String, Object>> once = rows(w.all());
        RetryResultResponse again = retryFacade.retryDomainPurge(w.user(), DOMAIN);
        assertThat(again.newStatus()).isEqualTo("SUCCESS");
        assertThat(again.retryCount()).as("SUCCESS 後の再要求は試行回数を増やさない").isEqualTo(recovered.retryCount());
        assertThat(rows(w.all())).as("AC-6d 再実行で対象外（と対象）は変わらない").isEqualTo(once);
    }

    @Test
    @DisplayName("AC-6c・AC-6d: 匿名化の commit 後に完了記録が失敗しても匿名化は維持されて PENDING に残り、実 retry で SUCCESS に回復する")
    void ac6c_完了記録失敗() {
        World w = world();
        Map<Long, Map<String, Object>> before = rows(w.all());
        String name = "cmp1530_done_" + w.user();
        trigger(name, "CREATE TRIGGER " + name + " BEFORE UPDATE ON account_purge_completion_status FOR EACH ROW BEGIN "
                + "IF OLD.user_id = " + w.user() + " AND OLD.domain_name = '" + DOMAIN + "' AND NEW.status = 'SUCCESS' "
                + "THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'cmp1530 completion failure'; END IF; END");
        pending(w.user());
        publishPurge(w.user());
        await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> {
            assertThat(idsWithSnapshotOf(w.user())).isEqualTo(w.targets());
            for (long id : w.targets()) {
                assertThat(postRow(id).get("author_real_name_snapshot")).as("AC-6c 匿名化は commit 済み").isEqualTo(ANON);
            }
        });
        awaitPurgePoolIdle();
        assertThat(status(w.user())).as("AC-6c 完了記録の失敗は PENDING").isEqualTo("PENDING");
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(15)).untilAsserted(() ->
        assertThat(auditJdbc.queryForObject("SELECT COUNT(*) FROM audit_logs WHERE event_type = ? AND target_user_id = ? "
                + "AND JSON_UNQUOTE(JSON_EXTRACT(metadata, '$.domain')) = ?", Integer.class,
                AccountPurgeFailureAuditListener.EVENT_TYPE, w.user(), DOMAIN))
                .as("AC-6c 完了記録の失敗も監査ログに残る").isEqualTo(1));
        assertAnonymized(w, before);

        rootDdl("DROP TRIGGER IF EXISTS " + name);
        RetryResultResponse recovered = retryFacade.retryDomainPurge(w.user(), DOMAIN);
        assertThat(recovered.succeeded()).isTrue();
        assertThat(recovered.newStatus()).isEqualTo("SUCCESS");
        assertAnonymized(w, before);
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-7 冪等
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-7: 同じ AccountPurgedEvent の二重配送（2 回目の完了を観測）・リスナーの直接再実行・SUCCESS 後の再要求のいずれでも状態が変わらない")
    void ac7_冪等() {
        World w = world();
        Map<Long, Map<String, Object>> before = rows(w.all());
        pending(w.user());

        awaitPurgePoolIdle();
        long c0 = completedTasks();
        publishPurge(w.user());
        awaitSuccess(w.user());
        awaitPurgePoolIdle();
        long perDelivery = completedTasks() - c0;
        assertThat(perDelivery).as("1 回の配送で非同期の後片付けが走った").isPositive();
        assertAnonymized(w, before);
        Map<Long, Map<String, Object>> once = rows(w.all());
        Map<String, Object> doneOnce = completion(w.user());

        // 2 回目の配送: 1 回目と同じ数のタスクの完了を観測してから比べる
        long c1 = completedTasks();
        publishPurge(w.user());
        await().atMost(Duration.ofSeconds(15)).until(() -> completedTasks() >= c1 + perDelivery);
        awaitPurgePoolIdle();
        assertThat(rows(w.all())).as("二重配送で変わらない").isEqualTo(once);
        // completed_at は共通の markSuccess が配送のたびに更新する既存の振る舞いなので比べない
        assertThat(completion(w.user()).get("status")).as("完了記録は SUCCESS のまま").isEqualTo("SUCCESS");
        assertThat(completion(w.user()).get("retry_count")).isEqualTo(doneOnce.get("retry_count"));

        // リスナーの直接再実行
        assertThat(cmsListener.retryPurge(w.user())).isTrue();
        assertThat(rows(w.all())).as("直接再実行で変わらない").isEqualTo(once);

        // SUCCESS 後の再要求はドメイン処理を省略する: 後から生じた U の本名の写しにも触れない
        long late = scopePost(c.soccer, null, w.user(), PostStatus.PUBLISHED, Visibility.MEMBERS_ONLY,
                LocalDateTime.now());
        snapshot(late, "山田 花子", null);
        RetryResultResponse skipped = retryFacade.retryDomainPurge(w.user(), DOMAIN);
        assertThat(skipped.newStatus()).isEqualTo("SUCCESS");
        assertThat(skipped.retryCount()).isEqualTo(((Number) doneOnce.get("retry_count")).intValue());
        assertThat(postRow(late).get("author_real_name_snapshot")).as("SUCCESS 後は処理を省略").isEqualTo("山田 花子");
        assertThat(rows(w.all())).isEqualTo(once);
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-8 retry HTTP（実 Security）
    // ═════════════════════════════════════════════════════════════════════

    private MvcResult retryHttp(Long viewer, String role, long userId) throws Exception {
        var request = post(RETRY_URL, userId, DOMAIN);
        if (viewer != null) {
            request.with(user(viewer.toString()).roles(role));
        }
        return mockMvc.perform(request).andReturn();
    }

    @Test
    @DisplayName("AC-8: retry は未認証 401・SYSTEM_ADMIN 以外 403（何も変えない）、SYSTEM_ADMIN の正規 retry は対象者だけを匿名化して SUCCESS")
    void ac8_retryのHTTP認可() throws Exception {
        World w = world();
        seedUserBlogSettings(w.user());
        Map<Long, Map<String, Object>> before = rows(w.all());
        pending(w.user());

        assertThat(retryHttp(null, null, w.user()).getResponse().getStatus()).as("未認証").isEqualTo(401);
        assertThat(retryHttp(c.bucho, "USER", w.user()).getResponse().getStatus()).as("一般利用者").isEqualTo(403);
        assertThat(retryHttp(c.bucho, "ADMIN", w.user()).getResponse().getStatus()).as("テナント管理者").isEqualTo(403);
        assertThat(rows(w.all())).as("拒否された retry は何も変えない").isEqualTo(before);
        assertThat(status(w.user())).isEqualTo("PENDING");
        assertThat(userBlogSettings(w.user())).isEqualTo(1);

        MvcResult ok = retryHttp(c.sysAdmin, "SYSTEM_ADMIN", w.user());
        assertThat(ok.getResponse().getStatus()).isEqualTo(200);
        JsonNode data = data(ok);
        assertThat(data.path("succeeded").asBoolean()).isTrue();
        assertThat(data.path("newStatus").asText()).isEqualTo("SUCCESS");
        assertThat(status(w.user())).isEqualTo("SUCCESS");
        assertAnonymized(w, before);
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-9 性能
    // ═════════════════════════════════════════════════════════════════════

    private long authorWithPosts(String label, int n) {
        long author = inTx(() -> {
            Long id = saveUser(c.key, label, "量", label);
            em.flush();
            return id;
        });
        for (int i = 0; i < n; i++) {
            long id = scopePost(i % 2 == 0 ? c.soccer : null, i % 2 == 0 ? null : c.association, author,
                    PostStatus.PUBLISHED, Visibility.MEMBERS_ONLY, LocalDateTime.now().minusDays(1));
            snapshot(id, "量 " + label, i % 3 == 0 ? LocalDateTime.now().minusHours(1) : null);
        }
        pending(author);
        return author;
    }

    private List<String> retryCaptured(long userId) {
        try (var capture = SqlIntentCounter.captureCurrentThread()) {
            RetryResultResponse result = retryFacade.retryDomainPurge(userId, DOMAIN);
            assertThat(result.newStatus()).isEqualTo("SUCCESS");
            return new ArrayList<>(capture.capturedSqls());
        }
    }

    private static long count(List<String> sqls, Predicate<String> filter) {
        return sqls.stream().map(s -> s.toLowerCase().trim()).filter(filter).count();
    }

    @Test
    @DisplayName("AC-9: 匿名化の UPDATE は blog_posts に 1 本で、blog_posts の SELECT は写しの件数（1 件と 30 件）に比例しない")
    void ac9_件数に比例しない() {
        long one = authorWithPosts("one", 1);
        long many = authorWithPosts("many", 30);
        List<String> sqlOne = retryCaptured(one);
        List<String> sqlMany = retryCaptured(many);

        Predicate<String> update = s -> SNAPSHOT_UPDATE.matcher(s).matches();
        Predicate<String> select = s -> s.startsWith("select") && BLOG_POSTS.matcher(s).find();
        assertThat(count(sqlOne, update)).as("N=1 の匿名化 UPDATE").isEqualTo(1);
        assertThat(count(sqlMany, update)).as("N=30 の匿名化 UPDATE").isEqualTo(1);
        assertThat(count(sqlMany, select)).as("blog_posts の SELECT は件数に比例しない")
                .isEqualTo(count(sqlOne, select));
        assertThat(idsWithSnapshotOf(many)).allSatisfy(id ->
                assertThat(postRow(id).get("author_real_name_snapshot")).isEqualTo(ANON));
        assertThat(idsWithSnapshotOf(many)).hasSize(30);
    }
}
