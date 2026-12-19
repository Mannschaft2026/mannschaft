package com.mannschaft.app.gdpr.snapshotpurge;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.dto.RequestWithdrawalRequest;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.service.UserService;
import com.mannschaft.app.common.visibility.perf.SqlIntentCounter;
import com.mannschaft.app.gdpr.event.AccountPurgeFailureAuditListener;
import com.mannschaft.app.gdpr.dto.RetryResultResponse;
import com.mannschaft.app.gdpr.entity.AccountPurgeCompletionStatusEntity;
import com.mannschaft.app.gdpr.event.AccountPurgedEvent;
import com.mannschaft.app.gdpr.repository.AccountPurgeCompletionStatusRepository;
import com.mannschaft.app.gdpr.service.AccountPurgeService;
import com.mannschaft.app.gdpr.service.GdprPurgeRetryFacade;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.ThreadLocalRandom;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * CMP-261217-1530（試練B）: 退会30日後の強匿名化で、投稿系テーブルの {@code author_real_name_snapshot} を
 * 固定文字列「退会済みユーザー」に上書きすることの受け入れ試験の共通シナリオ。
 *
 * <p>正本: F19.1 §11.1 / F12.3 Phase 2。マスター裁可（2026-12-17）:
 * {@code AccountPurgedEvent} を各ドメインのリスナーが別TX（REQUIRES_NEW・非同期）で処理し、完了を
 * {@code account_purge_completion_status} に記録、失敗時は {@code POST /api/v1/system-admin/gdpr/purge-status/{userId}/retry/{domain}}
 * で再試行する。作者 ID は孤児 ID のまま残し、行は物理削除しない。{@code updated_at} は変えない。</p>
 *
 * <p>派生クラスがテーブル名・作者列・ドメインキー・行の挿入方法を与える。検証はすべて論理削除行も読める JDBC で、
 * 対象 ID 集合を処理前に作者 ID で確定してから ID で行う（実装クラス名には依存せず、イベント→DB 結果・完了記録で検査する）。</p>
 *
 * <p>本番スキーマの {@code updated_at} は {@code ON UPDATE CURRENT_TIMESTAMP} を持つが、試験の {@code ddl-auto=create} の
 * スキーマには付かない。本番と同じ条件で「updated_at を変えない」ことを検査するため、試験中だけ列定義に
 * {@code ON UPDATE} を付け、終了時に元の定義へ戻す。</p>
 */
public abstract class AuthorSnapshotPurgeScenarioBase extends AbstractMySqlIntegrationTest {

    /** 裁可済みの固定文字列。 */
    protected static final String WITHDRAWN = "退会済みユーザー";
    /** 対象外列不変の比較用に、事前に固定する過去時刻。 */
    protected static final String FIXED_PAST = "2020-01-02 03:04:05";
    private static final String RETRY_URL = "/api/v1/system-admin/gdpr/purge-status/{userId}/retry/{domain}";

    @Autowired protected JdbcTemplate jdbc;
    @Autowired protected TransactionTemplate transactionTemplate;
    @Autowired protected ApplicationEventPublisher eventPublisher;
    @Autowired protected GdprPurgeRetryFacade retryService;
    @Autowired protected AccountPurgeCompletionStatusRepository completionStatusRepository;
    @Autowired protected AccountPurgeService accountPurgeService;
    @Autowired protected UserService userService;
    @Autowired protected MockMvc mvc;
    @Autowired protected ObjectMapper json;
    @Autowired @Qualifier("purge-pool") protected Executor purgeExecutor;
    @PersistenceContext protected EntityManager entityManager;

    private final List<Long> authors = new ArrayList<>();
    private final List<String> triggers = new ArrayList<>();
    private String originalUpdatedAtDefinition;

    // ---- 派生クラスが与えるもの ----

    /** 対象テーブル名。 */
    protected abstract String table();

    /** 作者 ID の列名（孤児 ID のまま残ることを検査する）。 */
    protected abstract String authorColumn();

    /** 完了記録・retry のドメインキー。 */
    protected abstract String domainKey();

    /** 主キーが文字列（UUID）か。trigger 条件の引用に使う。 */
    protected boolean stringId() {
        return false;
    }

    /** {@code updated_at} 列を持つか（本番は ON UPDATE CURRENT_TIMESTAMP）。 */
    protected boolean hasUpdatedAt() {
        return true;
    }

    /**
     * 行を1件挿入して主キーを返す。{@code updated_at} を持つテーブルは {@link #FIXED_PAST} に固定する。
     *
     * @param author   作者 ID
     * @param snapshot 本名スナップショット（null 可）
     * @param scope    スコープの変種（0〜2。テーブルごとに別スコープ・別テナントへ割り当てる）
     * @param tenant   テナント（スコープ ID の帯）
     * @param body     本文
     * @param deleted  論理削除済みにするか
     */
    protected abstract Object insertRow(long author, String snapshot, int scope, long tenant, String body,
            boolean deleted);

    // ---- 前後処理 ----

    @BeforeEach
    void emulateProductionOnUpdate() {
        awaitPurgePoolIdle();
        if (!hasUpdatedAt()) {
            return;
        }
        Map<String, Object> column = jdbc.queryForMap("SELECT COLUMN_TYPE, IS_NULLABLE, COLUMN_DEFAULT, EXTRA "
                + "FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ? "
                + "AND COLUMN_NAME = 'updated_at'", table());
        String extra = String.valueOf(column.get("EXTRA")).toLowerCase();
        if (extra.contains("on update")) {
            originalUpdatedAtDefinition = null;
            return;
        }
        String type = String.valueOf(column.get("COLUMN_TYPE"));
        String nullability = "YES".equals(column.get("IS_NULLABLE")) ? "NULL" : "NOT NULL";
        originalUpdatedAtDefinition = type + " " + nullability;
        String fsp = type.contains("(") ? type.substring(type.indexOf('(')) : "";
        executeAsRoot("ALTER TABLE " + table() + " MODIFY COLUMN updated_at " + type + " " + nullability
                + " DEFAULT CURRENT_TIMESTAMP" + fsp + " ON UPDATE CURRENT_TIMESTAMP" + fsp);
    }

    @AfterEach
    void cleanUp() {
        awaitPurgePoolIdle();
        for (String trigger : triggers) {
            executeAsRoot("DROP TRIGGER IF EXISTS " + trigger);
        }
        triggers.clear();
        if (!authors.isEmpty()) {
            String ids = authors.stream().map(String::valueOf).collect(Collectors.joining(","));
            jdbc.update("DELETE FROM " + table() + " WHERE " + authorColumn() + " IN (" + ids + ")");
            jdbc.update("DELETE FROM account_purge_completion_status WHERE user_id IN (" + ids + ")");
            jdbc.update("DELETE FROM users WHERE id IN (" + ids + ")");
            authors.clear();
        }
        if (originalUpdatedAtDefinition != null) {
            executeAsRoot("ALTER TABLE " + table() + " MODIFY COLUMN updated_at " + originalUpdatedAtDefinition);
            originalUpdatedAtDefinition = null;
        }
    }

    // ---- 受け入れ条件 ----

    @Test
    @DisplayName("AC-1/AC-5: 実 purge バッチで退会者の行（生存・論理削除・複数スコープ・本名の異なる時点）が「退会済みユーザー」になり、ドメイン完了が PENDING 登録→SUCCESS になる")
    void ac1_実バッチで退会者の本名スナップショットが匿名化される() {
        long u = createRealUser();
        Scenario s = seedScenario(u);
        prepareExpiredWithdrawal(u);

        accountPurgeService.purgeExpiredAccounts();

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM users WHERE id = ?", Long.class, u))
                .as("前提: users は物理削除済み").isZero();
        await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> {
            assertThat(countDomain(u, null)).as("バッチが PENDING を登録したドメイン: " + domainKey()).isEqualTo(1);
            assertThat(countDomain(u, "SUCCESS")).as("ドメイン完了 SUCCESS: " + domainKey()).isEqualTo(1);
            assertAllAnonymized(s);
        });
        assertNonTargetColumnsUnchanged(s);
        assertControlsUnchanged(s);
    }

    @Test
    @DisplayName("AC-1: イベント処理で退会者の全対象行（論理削除行を含む）が「退会済みユーザー」になる")
    void ac1_イベントで退会者の全対象行が匿名化される() {
        long u = newOrphanAuthor();
        Scenario s = seedScenario(u);
        insertPending(u);

        publishCommitted(u);

        await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> {
            assertAllAnonymized(s);
            assertThat(countDomain(u, "SUCCESS")).isEqualTo(1);
        });
    }

    @Test
    @DisplayName("AC-2: 作者 ID（孤児 ID）・本文・deleted_at・version・updated_at 等の対象外列は変わらず、行は物理削除されない")
    void ac2_対象外列は不変() {
        long u = newOrphanAuthor();
        Scenario s = seedScenario(u);
        insertPending(u);

        publishCommitted(u);

        await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> assertAllAnonymized(s));
        awaitPurgePoolIdle();
        assertNonTargetColumnsUnchanged(s);
    }

    @Test
    @DisplayName("AC-3: 他作者・同姓同名の他人・別テナント・本名が元々 NULL の行は変わらない")
    void ac3_対照群は不変() {
        long u = newOrphanAuthor();
        Scenario s = seedScenario(u);
        insertPending(u);

        publishCommitted(u);

        await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> assertAllAnonymized(s));
        awaitPurgePoolIdle();
        assertControlsUnchanged(s);
    }

    @Test
    @DisplayName("AC-5: 対象行が0件でも例外なく SUCCESS を記録する")
    void ac5_対象0件でもSUCCESS() {
        long u = newOrphanAuthor();
        insertPending(u);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM " + table() + " WHERE " + authorColumn() + " = ?",
                Long.class, u)).as("前提: 対象0件").isZero();

        publishCommitted(u);

        await().atMost(Duration.ofSeconds(15)).untilAsserted(() ->
                assertThat(countDomain(u, "SUCCESS")).isEqualTo(1));
    }

    @Test
    @DisplayName("AC-6a: 発行元TXがロールバックすると匿名化は実行されず PENDING のまま。コミットした発行では実行される")
    void ac6a_発行元ロールバックでは実行されない() {
        long u = newOrphanAuthor();
        Scenario s = seedScenario(u);
        insertPending(u);

        transactionTemplate.executeWithoutResult(tx -> {
            eventPublisher.publishEvent(new AccountPurgedEvent(u, emailHash(u)));
            tx.setRollbackOnly();
        });
        awaitPurgePoolIdle();
        sleepQuietly(500);
        awaitPurgePoolIdle();
        assertThat(readRows(s.targets)).as("ロールバック時は不実行").isEqualTo(s.before(s.targets));
        assertThat(countDomain(u, "PENDING")).isEqualTo(1);

        // 対照: コミットした発行では実行される（実装が無いことによる「不実行」と区別する）
        publishCommitted(u);
        await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> {
            assertAllAnonymized(s);
            assertThat(countDomain(u, "SUCCESS")).isEqualTo(1);
        });
    }

    @Test
    @DisplayName("AC-6b/AC-6d: 匿名化 UPDATE の失敗で当該ドメイン全体がロールバックし PENDING のまま。障害解消後の実 retry で SUCCESS に回復する")
    void ac6b_UPDATE失敗でロールバックしPENDING_実retryで回復() {
        long u = newOrphanAuthor();
        Scenario s = seedScenario(u);
        insertPending(u);
        Object failing = s.targets.get(s.targets.size() - 1);
        String trigger = "cmp1530b_upd_" + table() + "_" + Math.abs(u % 1_000_000);
        createTrigger(trigger, "BEFORE UPDATE ON " + table() + " FOR EACH ROW BEGIN IF OLD.id = " + literal(failing)
                + " AND NOT (NEW.author_real_name_snapshot <=> OLD.author_real_name_snapshot) THEN "
                + "SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'cmp1530 snapshot update failure'; END IF; END");

        publishCommitted(u);
        awaitPurgePoolIdle();
        sleepQuietly(500);
        awaitPurgePoolIdle();
        assertThat(countDomain(u, "PENDING")).as("UPDATE 失敗時は PENDING のまま").isEqualTo(1);
        // 監査ログは別スレッド（event-pool）で書かれるため待つ
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(15)).untilAsserted(() ->
                assertThat(failureAuditCount(u)).as("非同期リスナーの失敗は監査ログに残る（匿名化TXの巻き戻しに巻き込まれない）")
                        .isEqualTo(1));
        assertThat(readRows(s.targets)).as("当該ドメイン全体のロールバック（先行行も元のまま）")
                .isEqualTo(s.before(s.targets));

        RetryResultResponse failed = retryService.retryDomainPurge(u, domainKey());
        assertThat(failed.succeeded()).isFalse();
        assertThat(failed.newStatus()).isEqualTo("PENDING");
        assertThat(readRows(s.targets)).isEqualTo(s.before(s.targets));

        dropTrigger(trigger);
        RetryResultResponse recovered = retryService.retryDomainPurge(u, domainKey());
        assertThat(recovered.succeeded()).isTrue();
        assertThat(recovered.newStatus()).isEqualTo("SUCCESS");
        assertThat(recovered.retryCount()).isEqualTo(2);
        assertAllAnonymized(s);
        assertNonTargetColumnsUnchanged(s);
        assertControlsUnchanged(s);
    }

    /** 退会強匿名化リスナーの失敗を記録した監査行（対象ユーザー・当該ドメイン）の件数。 */
    private int failureAuditCount(long userId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM audit_logs WHERE event_type = ? AND target_user_id = ? "
                + "AND JSON_UNQUOTE(JSON_EXTRACT(metadata, '$.domain')) = ?", Integer.class,
                AccountPurgeFailureAuditListener.EVENT_TYPE, userId, domainKey());
    }

    @Test
    @DisplayName("AC-6c: 匿名化コミット後に完了記録が失敗しても匿名化は維持され PENDING のまま。実 retry で SUCCESS に回復する")
    void ac6c_完了記録失敗でも匿名化維持_PENDING() {
        long u = newOrphanAuthor();
        Scenario s = seedScenario(u);
        insertPending(u);
        String trigger = "cmp1530b_done_" + Math.abs(u % 1_000_000);
        createTrigger(trigger, "BEFORE UPDATE ON account_purge_completion_status FOR EACH ROW BEGIN IF OLD.user_id = "
                + u + " AND OLD.domain_name = '" + domainKey() + "' AND NEW.status = 'SUCCESS' THEN "
                + "SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'cmp1530 completion failure'; END IF; END");

        publishCommitted(u);
        await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> assertAllAnonymized(s));
        awaitPurgePoolIdle();
        assertThat(countDomain(u, "PENDING")).isEqualTo(1);
        await().atMost(Duration.ofSeconds(15))
                .untilAsserted(() -> assertThat(failureAuditCount(u)).as("AC-6c 完了記録の失敗も監査ログに残る").isEqualTo(1));
        assertAllAnonymized(s);

        dropTrigger(trigger);
        RetryResultResponse recovered = retryService.retryDomainPurge(u, domainKey());
        assertThat(recovered.succeeded()).isTrue();
        assertThat(recovered.newStatus()).isEqualTo("SUCCESS");
        assertThat(recovered.retryCount()).isEqualTo(1);
        assertAllAnonymized(s);
        assertNonTargetColumnsUnchanged(s);
        assertControlsUnchanged(s);
    }

    @Test
    @DisplayName("AC-6d: イベントを経ない PENDING を実 retry すると匿名化して SUCCESS になる")
    void ac6d_実retryでSUCCESS回復() {
        long u = newOrphanAuthor();
        Scenario s = seedScenario(u);
        insertPending(u);

        RetryResultResponse result = retryService.retryDomainPurge(u, domainKey());

        assertThat(result.succeeded()).isTrue();
        assertThat(result.newStatus()).isEqualTo("SUCCESS");
        assertThat(result.retryCount()).isEqualTo(1);
        assertAllAnonymized(s);
        assertNonTargetColumnsUnchanged(s);
        assertControlsUnchanged(s);
    }

    @Test
    @DisplayName("AC-7: 二重配送でも完了記録は1行・結果は同じで、2回目の配送も完了まで進む")
    void ac7_二重配送は冪等() {
        long u = newOrphanAuthor();
        Scenario s = seedScenario(u);
        insertPending(u);

        publishCommitted(u);
        publishCommitted(u);
        await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> {
            assertAllAnonymized(s);
            assertThat(countDomain(u, "SUCCESS")).isEqualTo(1);
        });
        awaitPurgePoolIdle();
        assertThat(countDomain(u, null)).as("完了記録は1行").isEqualTo(1);
        Map<Object, Map<String, Object>> afterFirst = readRows(s.targets);

        // 2回目の完了を観測するため PENDING に戻してから再配送する
        jdbc.update("UPDATE account_purge_completion_status SET status = 'PENDING', completed_at = NULL "
                + "WHERE user_id = ? AND domain_name = ?", u, domainKey());
        publishCommitted(u);
        await().atMost(Duration.ofSeconds(15)).untilAsserted(() ->
                assertThat(countDomain(u, "SUCCESS")).as("2回目の配送の完了").isEqualTo(1));
        awaitPurgePoolIdle();
        assertThat(readRows(s.targets)).as("再配送で行は変わらない（updated_at を含む）").isEqualTo(afterFirst);
        assertNonTargetColumnsUnchanged(s);
        assertControlsUnchanged(s);
    }

    @Test
    @DisplayName("AC-7: 直接再実行（PENDING へ戻して retry）でも結果は同じ。SUCCESS 後の再要求はドメイン操作を省略する")
    void ac7_直接再実行とSUCCESS後再要求() {
        long u = newOrphanAuthor();
        Scenario s = seedScenario(u);
        insertPending(u);
        publishCommitted(u);
        await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> {
            assertAllAnonymized(s);
            assertThat(countDomain(u, "SUCCESS")).isEqualTo(1);
        });
        awaitPurgePoolIdle();
        Map<Object, Map<String, Object>> afterFirst = readRows(s.targets);

        jdbc.update("UPDATE account_purge_completion_status SET status = 'PENDING', completed_at = NULL "
                + "WHERE user_id = ? AND domain_name = ?", u, domainKey());
        RetryResultResponse rerun = retryService.retryDomainPurge(u, domainKey());
        assertThat(rerun.succeeded()).isTrue();
        assertThat(rerun.newStatus()).isEqualTo("SUCCESS");
        assertThat(rerun.retryCount()).isEqualTo(1);
        assertThat(readRows(s.targets)).isEqualTo(afterFirst);

        RetryResultResponse again = retryService.retryDomainPurge(u, domainKey());
        assertThat(again.succeeded()).isTrue();
        assertThat(again.newStatus()).isEqualTo("SUCCESS");
        assertThat(again.retryCount()).as("SUCCESS 後の再要求は試行回数を増やさない").isEqualTo(1);
        assertThat(readRows(s.targets)).isEqualTo(afterFirst);
        assertControlsUnchanged(s);
    }

    @Test
    @DisplayName("AC-8: SYSTEM_ADMIN の正規 retry（HTTP）は対象者の行だけを匿名化し、対象者以外は変えない")
    void ac8_HTTP正規retryでも対象者以外不変() throws Exception {
        long u = newOrphanAuthor();
        Scenario s = seedScenario(u);
        insertPending(u);

        var result = mvc.perform(post(RETRY_URL, u, domainKey()).with(user("1").roles("SYSTEM_ADMIN")))
                .andExpect(status().isOk()).andReturn();

        JsonNode data = json.readTree(result.getResponse().getContentAsByteArray()).path("data");
        assertThat(data.path("succeeded").asBoolean()).isTrue();
        assertThat(data.path("newStatus").asText()).isEqualTo("SUCCESS");
        assertAllAnonymized(s);
        assertNonTargetColumnsUnchanged(s);
        assertControlsUnchanged(s);
    }

    @Test
    @DisplayName("AC-9: 匿名化 UPDATE は対象行が1件でも20件でも1本、対象テーブルの SELECT 本数も件数に比例しない")
    void ac9_クエリ本数は件数に比例しない() {
        List<String> one = capturePurgeSql(1);
        List<String> many = capturePurgeSql(20);

        Pattern update = Pattern.compile("^\\s*update\\s+`?" + table() + "`?\\b.*author_real_name_snapshot",
                Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
        Pattern select = Pattern.compile("^\\s*select\\b.*\\b" + table() + "\\b",
                Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
        long updatesOne = one.stream().filter(sql -> update.matcher(sql).find()).count();
        long updatesMany = many.stream().filter(sql -> update.matcher(sql).find()).count();
        assertThat(updatesOne).as("N=1 の匿名化 UPDATE 本数").isEqualTo(1);
        assertThat(updatesMany).as("N=20 の匿名化 UPDATE 本数").isEqualTo(1);
        assertThat(many.stream().filter(sql -> select.matcher(sql).find()).count()).as("SELECT 本数は非比例")
                .isEqualTo(one.stream().filter(sql -> select.matcher(sql).find()).count());
    }

    // ---- シナリオ ----

    /** 退会者 U の対象行・NULL 行と対照群を作り、処理前の値を確定する。 */
    protected Scenario seedScenario(long u) {
        long other = newOrphanAuthor();
        long sameName = newOrphanAuthor();
        long otherTenantAuthor = newOrphanAuthor();
        long tenantA = 7_000_000_000L + Math.abs(u % 1_000_000);
        long tenantB = tenantA + 1_000_000L;

        List<Object> targets = new ArrayList<>();
        targets.add(insertRow(u, "山田 太郎", 0, tenantA, "退会者の生存行", false));
        targets.add(insertRow(u, "山田 太郎", 1, tenantA, "退会者の論理削除行", true));
        targets.add(insertRow(u, "旧姓 山田花子", 2, tenantB, "退会者の別スコープ・別時点の本名", false));

        List<Object> controls = new ArrayList<>();
        Object nullOfU = insertRow(u, null, 0, tenantA, "退会者の本名なし行", false);
        controls.add(nullOfU);
        controls.add(insertRow(other, "佐藤 次郎", 0, tenantA, "他作者の行", false));
        controls.add(insertRow(other, "佐藤 次郎", 1, tenantA, "他作者の論理削除行", true));
        controls.add(insertRow(sameName, "山田 太郎", 0, tenantA, "同姓同名の他人", false));
        controls.add(insertRow(otherTenantAuthor, "高橋 三郎", 2, tenantB + 1_000_000L, "別テナントの行", false));
        controls.add(insertRow(other, null, 2, tenantB, "他作者の本名なし行", false));

        // 対象 ID 集合を処理前に作者 ID で確定する（非 NULL 本名の行だけ）
        List<Object> resolved = jdbc.queryForList("SELECT id FROM " + table() + " WHERE " + authorColumn()
                + " = ? AND author_real_name_snapshot IS NOT NULL", Object.class, u);
        assertThat(normalizeIds(resolved)).as("前提: 対象 ID 集合").containsExactlyInAnyOrderElementsOf(normalizeIds(targets));
        Map<Object, Map<String, Object>> before = new LinkedHashMap<>();
        before.putAll(readRows(targets));
        before.putAll(readRows(controls));
        for (Object id : targets) {
            assertThat(before.get(key(id)).get("author_real_name_snapshot")).as("前提: 非NULL本名").isNotNull();
        }
        assertThat(before.get(key(nullOfU)).get("author_real_name_snapshot")).as("前提: 元々 NULL").isNull();
        return new Scenario(u, targets, controls, before);
    }

    protected void assertAllAnonymized(Scenario s) {
        Map<Object, Map<String, Object>> rows = readRows(s.targets);
        assertThat(rows).hasSize(s.targets.size());
        for (Map.Entry<Object, Map<String, Object>> e : rows.entrySet()) {
            assertThat(e.getValue().get("author_real_name_snapshot")).as("匿名化: id=" + e.getKey())
                    .isEqualTo(WITHDRAWN);
        }
    }

    protected void assertNonTargetColumnsUnchanged(Scenario s) {
        Map<Object, Map<String, Object>> rows = readRows(s.targets);
        assertThat(rows.keySet()).as("行は物理削除されない").containsExactlyInAnyOrderElementsOf(
                s.targets.stream().map(this::key).toList());
        for (Object id : s.targets) {
            Map<String, Object> expected = new LinkedHashMap<>(s.beforeAll().get(key(id)));
            Map<String, Object> actual = new LinkedHashMap<>(rows.get(key(id)));
            expected.remove("author_real_name_snapshot");
            actual.remove("author_real_name_snapshot");
            assertThat(actual).as("対象外列（作者 ID・本文・deleted_at・version・updated_at 等）: id=" + id)
                    .isEqualTo(expected);
            assertThat(actual.get(authorColumn())).as("作者 ID は孤児 ID のまま").isEqualTo(expected.get(authorColumn()));
        }
    }

    protected void assertControlsUnchanged(Scenario s) {
        assertThat(readRows(s.controls)).as("対照群（他作者・同姓同名・別テナント・元 NULL）は不変")
                .isEqualTo(s.before(s.controls));
    }

    protected record Scenario(long u, List<Object> targets, List<Object> controls,
            Map<Object, Map<String, Object>> beforeAll) {
        Map<Object, Map<String, Object>> before(List<Object> ids) {
            Map<Object, Map<String, Object>> subset = new LinkedHashMap<>();
            for (Object id : ids) {
                Object k = id instanceof Number n ? (Object) n.longValue() : String.valueOf(id);
                subset.put(k, beforeAll.get(k));
            }
            return subset;
        }

        Map<Object, Map<String, Object>> before() {
            return beforeAll;
        }
    }

    // ---- 補助 ----

    private List<String> capturePurgeSql(int n) {
        long u = newOrphanAuthor();
        for (int i = 0; i < n; i++) {
            insertRow(u, "山田 太郎", i % 3, 7_100_000_000L + Math.abs(u % 1_000_000), "性能試験の行" + i, i % 2 == 1);
        }
        insertPending(u);
        awaitPurgePoolIdle();
        SqlIntentCounter.reset();
        publishCommitted(u);
        await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> {
            assertThat(countDomain(u, "SUCCESS")).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM " + table() + " WHERE " + authorColumn()
                    + " = ? AND author_real_name_snapshot = ?", Long.class, u, WITHDRAWN)).isEqualTo(n);
        });
        awaitPurgePoolIdle();
        return SqlIntentCounter.capturedSqls();
    }

    /** 論理削除行も読める JDBC で、主キー → 全列の値を読む。 */
    protected Map<Object, Map<String, Object>> readRows(List<Object> ids) {
        Map<Object, Map<String, Object>> rows = new LinkedHashMap<>();
        if (ids.isEmpty()) {
            return rows;
        }
        String in = ids.stream().map(this::literal).collect(Collectors.joining(","));
        for (Map<String, Object> row : jdbc.queryForList("SELECT * FROM " + table() + " WHERE id IN (" + in + ")")) {
            Map<String, Object> normalized = new LinkedHashMap<>();
            row.forEach((k, v) -> normalized.put(k.toLowerCase(), v));
            rows.put(key(normalized.get("id")), normalized);
        }
        Map<Object, Map<String, Object>> ordered = new LinkedHashMap<>();
        for (Object id : ids) {
            if (rows.containsKey(key(id))) {
                ordered.put(key(id), rows.get(key(id)));
            }
        }
        return ordered;
    }

    private Set<Object> normalizeIds(List<Object> ids) {
        return ids.stream().map(this::key).collect(Collectors.toCollection(LinkedHashSet::new));
    }

    private Object key(Object id) {
        return id instanceof Number n ? (Object) n.longValue() : String.valueOf(id);
    }

    protected String literal(Object id) {
        return stringId() ? "'" + id + "'" : String.valueOf(((Number) id).longValue());
    }

    /** users 行を持たない孤児の作者 ID（物理削除後の状態を表す）。 */
    protected long newOrphanAuthor() {
        long id = 8_000_000_000L + ThreadLocalRandom.current().nextLong(1_000_000_000L);
        authors.add(id);
        return id;
    }

    private long createRealUser() {
        Long id = transactionTemplate.execute(tx -> {
            UserEntity user = UserEntity.builder()
                    .email("cmp1530b-" + System.nanoTime() + "@example.com")
                    .lastName("山田").firstName("太郎").displayName("やまだ")
                    .status(UserEntity.UserStatus.ACTIVE).locale("ja").timezone("Asia/Tokyo")
                    .isSearchable(true).build();
            entityManager.persist(user);
            entityManager.flush();
            return user.getId();
        });
        authors.add(id);
        return id;
    }

    private void prepareExpiredWithdrawal(long u) {
        userService.requestWithdrawal(u, new RequestWithdrawalRequest(null));
        jdbc.update("UPDATE users SET deleted_at = DATE_SUB(NOW(), INTERVAL 31 DAY) WHERE id = ?", u);
    }

    protected void insertPending(long u) {
        // AccountPurgeService が users 削除と同じTXで登録する PENDING 行と同じ形（主キーは UUIDv7 の実 Entity で採番）
        AccountPurgeCompletionStatusEntity pending = new AccountPurgeCompletionStatusEntity();
        pending.setUserId(u);
        pending.setEmailHash(emailHash(u));
        pending.setDomainName(domainKey());
        pending.setStatus("PENDING");
        pending.setAttemptedAt(LocalDateTime.now());
        completionStatusRepository.save(pending);
    }

    protected void publishCommitted(long u) {
        transactionTemplate.executeWithoutResult(tx ->
                eventPublisher.publishEvent(new AccountPurgedEvent(u, emailHash(u))));
    }

    private static String emailHash(long u) {
        String hex = Long.toHexString(u);
        return "0".repeat(64 - hex.length()) + hex;
    }

    protected long countDomain(long u, String statusValue) {
        return statusValue == null
                ? jdbc.queryForObject("SELECT COUNT(*) FROM account_purge_completion_status WHERE user_id = ? "
                        + "AND domain_name = ?", Long.class, u, domainKey())
                : jdbc.queryForObject("SELECT COUNT(*) FROM account_purge_completion_status WHERE user_id = ? "
                        + "AND domain_name = ? AND status = ?", Long.class, u, domainKey(), statusValue);
    }

    protected void awaitPurgePoolIdle() {
        ThreadPoolTaskExecutor pool = (ThreadPoolTaskExecutor) purgeExecutor;
        await().atMost(Duration.ofSeconds(15)).until(() ->
                pool.getActiveCount() == 0 && pool.getThreadPoolExecutor().getQueue().isEmpty());
    }

    private void createTrigger(String name, String body) {
        triggers.add(name);
        executeAsRoot("DROP TRIGGER IF EXISTS " + name);
        executeAsRoot("CREATE TRIGGER " + name + " " + body);
    }

    private void dropTrigger(String name) {
        executeAsRoot("DROP TRIGGER IF EXISTS " + name);
    }

    /** trigger・列定義の DDL は所有 container の root で実行する（PersonalSettingsAccountPurgeIT と同じ金型）。 */
    private void executeAsRoot(String sql) {
        try (Connection connection = DriverManager.getConnection(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword());
             Statement statement = connection.createStatement()) {
            statement.execute(sql);
        } catch (SQLException failure) {
            throw new IllegalStateException("試練の DDL 失敗: " + sql, failure);
        }
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
