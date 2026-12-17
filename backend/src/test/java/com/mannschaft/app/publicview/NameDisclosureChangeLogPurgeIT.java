package com.mannschaft.app.publicview;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.dto.RequestWithdrawalRequest;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.service.UserService;
import com.mannschaft.app.common.visibility.perf.SqlIntentCounter;
import com.mannschaft.app.gdpr.dto.RetryResultResponse;
import com.mannschaft.app.gdpr.entity.AccountPurgeCompletionStatusEntity;
import com.mannschaft.app.gdpr.event.AccountPurgedEvent;
import com.mannschaft.app.gdpr.event.AccountPurgeFailureAuditListener;
import com.mannschaft.app.gdpr.service.AccountPurgeService;
import com.mannschaft.app.gdpr.service.GdprPurgeRetryFacade;
import com.mannschaft.app.publicview.entity.OrganizationNameDisclosureChangeLogEntity;
import com.mannschaft.app.publicview.entity.TeamNameDisclosureChangeLogEntity;
import com.mannschaft.app.publicview.enums.NameDisclosureMode;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.support.TransactionTemplate;

import java.lang.reflect.Method;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * CMP-261217-1530 退会30日後の強匿名化で、名義の切替監査ログ
 * （{@code team_name_disclosure_change_logs}・{@code organization_name_disclosure_change_logs}）の
 * {@code changed_by} を NULL にする（試練）。
 *
 * <p>正本: F19.1 §11.1・F12.3 Phase 2。マスター裁可（2026-12-17）: {@code AccountPurgedEvent} を publicview ドメインの
 * リスナーが別トランザクション（REQUIRES_NEW・非同期 purge-pool）で処理し、完了を domain キー {@code "publicview"} で
 * 記録する（{@code AccountPurgeService} の対象ドメイン一覧に登録し、{@code GdprSettingsPurgeRetryService} の
 * 再試行対象にもする）。ログ行は物理削除しない。</p>
 *
 * <p>リスナーのクラス名は実装に委ねる（publicview パッケージにあり、{@code boolean retryPurge(Long)} を持つ
 * Bean を 1 つ探す。既存の各ドメインの purge リスナーと同じ形）。性能（AC-9）は {@link SqlIntentCounter} で数えるので、
 * UPDATE は JPA（{@code @Modifying} のネイティブクエリ等）経由で発行すること。</p>
 */
@AutoConfigureMockMvc
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261217-1530 退会30日後の名義切替ログ changed_by の匿名化（試練）")
class NameDisclosureChangeLogPurgeIT extends AbstractMySqlIntegrationTest {

    private static final String DOMAIN = "publicview";
    private static final String RETRY_URL = "/api/v1/system-admin/gdpr/purge-status/{userId}/retry/{domain}";
    private static final String TEAM_LOGS = "team_name_disclosure_change_logs";
    private static final String ORG_LOGS = "organization_name_disclosure_change_logs";

    @Autowired private TransactionTemplate transactionTemplate;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ApplicationEventPublisher events;
    @Autowired private GdprPurgeRetryFacade retryFacade;
    @Autowired private AccountPurgeService accountPurgeService;
    @Autowired private UserService userService;
    @Autowired private ApplicationContext context;
    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired @Qualifier("purge-pool") private Executor purgeExecutor;
    @PersistenceContext private EntityManager em;

    private final List<String> triggers = new ArrayList<>();
    private String key;

    @BeforeEach
    void setUpKey() {
        key = UUID.randomUUID().toString().substring(0, 8);
    }

    @AfterEach
    void dropTriggers() {
        awaitPurgePoolIdle();
        triggers.forEach(t -> rootDdl("DROP TRIGGER IF EXISTS " + t));
        triggers.clear();
    }

    // ═════════════════════════════════════════════════════════════════════
    // 土台
    // ═════════════════════════════════════════════════════════════════════

    private <T> T inTx(Supplier<T> work) {
        return transactionTemplate.execute(status -> work.get());
    }

    private void inTx(Runnable work) {
        transactionTemplate.executeWithoutResult(status -> work.run());
    }

    private long newUser(String label) {
        return inTx(() -> {
            UserEntity user = UserEntity.builder().email("ndcl-" + label + "-" + key + "-" + System.nanoTime() + "@example.com")
                    .lastName("名義").firstName(label).displayName("名義 " + label).isSearchable(true)
                    .locale("ja").timezone("Asia/Tokyo").status(UserEntity.UserStatus.ACTIVE).build();
            em.persist(user);
            em.flush();
            return user.getId();
        });
    }

    private long newTeam(String label) {
        return inTx(() -> TeamOrgFixtureHelper.insertTeam(em, "名義チーム " + label, "ndcl-t-" + label + "-" + key));
    }

    private long newOrg(String label) {
        return inTx(() -> TeamOrgFixtureHelper.insertOrganization(em, "名義組織 " + label, "ndcl-o-" + label + "-" + key));
    }

    private UUID teamLog(long teamId, long changedBy) {
        return inTx(() -> {
            TeamNameDisclosureChangeLogEntity e = TeamNameDisclosureChangeLogEntity.builder().teamId(teamId)
                    .changedBy(changedBy).oldMode(NameDisclosureMode.DISPLAY_NAME).newMode(NameDisclosureMode.REAL_NAME)
                    .confirmed(true).changedAt(LocalDateTime.of(2026, 1, 2, 3, 4, 5)).build();
            em.persist(e);
            em.flush();
            return e.getId();
        });
    }

    private UUID orgLog(long orgId, long changedBy) {
        return inTx(() -> {
            OrganizationNameDisclosureChangeLogEntity e = OrganizationNameDisclosureChangeLogEntity.builder()
                    .organizationId(orgId).changedBy(changedBy).oldMode(NameDisclosureMode.REAL_NAME)
                    .newMode(NameDisclosureMode.DISPLAY_NAME).confirmed(false)
                    .changedAt(LocalDateTime.of(2026, 2, 3, 4, 5, 6)).build();
            em.persist(e);
            em.flush();
            return e.getId();
        });
    }

    private record Log(String table, UUID id) {
    }

    /** U の切替ログ（targets）と、他人・別テナントのログ（controls）。 */
    private record World(long user, List<Log> targets, List<Log> controls) {
        List<Log> all() {
            List<Log> logs = new ArrayList<>(targets);
            logs.addAll(controls);
            return logs;
        }
    }

    private World world() {
        long u = newUser("target");
        long other = newUser("other");
        long team = newTeam("a");
        long otherTeam = newTeam("b");
        long org = newOrg("a");
        long otherOrg = newOrg("b");
        List<Log> targets = List.of(
                new Log(TEAM_LOGS, teamLog(team, u)), new Log(TEAM_LOGS, teamLog(otherTeam, u)),
                new Log(ORG_LOGS, orgLog(org, u)), new Log(ORG_LOGS, orgLog(otherOrg, u)));
        List<Log> controls = List.of(
                new Log(TEAM_LOGS, teamLog(team, other)), new Log(TEAM_LOGS, teamLog(otherTeam, other)),
                new Log(ORG_LOGS, orgLog(org, other)), new Log(ORG_LOGS, orgLog(otherOrg, other)));
        World w = new World(u, targets, controls);
        for (Log log : targets) {
            assertThat(((Number) row(log).get("changed_by")).longValue()).as("前提: changed_by=U").isEqualTo(u);
        }
        return w;
    }

    private Map<String, Object> row(Log log) {
        Map<String, Object> row = new LinkedHashMap<>(jdbc.queryForMap(
                "SELECT * FROM " + log.table() + " WHERE id = ?", (Object) bin(log.id())));
        row.replaceAll((k, v) -> v instanceof byte[] bytes ? java.util.HexFormat.of().formatHex(bytes) : v);
        return row;
    }

    private Map<Log, Map<String, Object>> rows(List<Log> logs) {
        Map<Log, Map<String, Object>> rows = new LinkedHashMap<>();
        logs.forEach(log -> rows.put(log, row(log)));
        return rows;
    }

    private static byte[] bin(UUID id) {
        return java.nio.ByteBuffer.allocate(16).putLong(id.getMostSignificantBits())
                .putLong(id.getLeastSignificantBits()).array();
    }

    private static Map<String, Object> without(Map<String, Object> row, String column) {
        Map<String, Object> copy = new LinkedHashMap<>(row);
        copy.remove(column);
        return copy;
    }

    private void assertAnonymized(World w, Map<Log, Map<String, Object>> before) {
        for (Log log : w.targets()) {
            Map<String, Object> after = row(log);
            assertThat(after.get("changed_by")).as("AC-4 %s の changed_by は NULL", log).isNull();
            assertThat(without(after, "changed_by")).as("AC-2 %s の他列（team/org・モード・確認・日時）は不変", log)
                    .isEqualTo(without(before.get(log), "changed_by"));
        }
        for (Log log : w.controls()) {
            assertThat(row(log)).as("AC-3 対照群 %s は不変", log).isEqualTo(before.get(log));
        }
        assertThat(countChangedBy(w.user())).as("U を指すログが残らない").isZero();
    }

    private long countChangedBy(long userId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + TEAM_LOGS + " WHERE changed_by = ?", Long.class, userId)
                + jdbc.queryForObject("SELECT COUNT(*) FROM " + ORG_LOGS + " WHERE changed_by = ?", Long.class, userId);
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

    /** publicview パッケージで {@code boolean retryPurge(Long)} を持ち AccountPurgedEvent を購読する Bean を 1 つ探して直接呼ぶ。 */
    private boolean invokeListenerDirectly(long userId) throws Exception {
        List<Object> candidates = new ArrayList<>();
        for (String name : context.getBeanDefinitionNames()) {
            Class<?> type = context.getType(name);
            if (type == null || !type.getName().startsWith("com.mannschaft.app.publicview.")) {
                continue;
            }
            Class<?> target = AopUtils.getTargetClass(context.getBean(name));
            boolean subscribes = false;
            for (Method m : target.getMethods()) {
                if (m.getParameterCount() == 1 && m.getParameterTypes()[0] == AccountPurgedEvent.class) {
                    subscribes = true;
                }
            }
            if (subscribes) {
                candidates.add(context.getBean(name));
            }
        }
        assertThat(candidates).as("publicview に AccountPurgedEvent を購読する purge リスナーが 1 つある").hasSize(1);
        Object listener = candidates.get(0);
        Method retry = listener.getClass().getMethod("retryPurge", Long.class);
        return (Boolean) retry.invoke(listener, userId);
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-4・AC-2・AC-3
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-4: 退会の確定で、U が切り替えたチーム・組織の名義ログの changed_by が NULL になり、publicview が SUCCESS になる")
    void ac4_changedByをNULLに() {
        World w = world();
        Map<Log, Map<String, Object>> before = rows(w.all());
        pending(w.user());
        publishPurge(w.user());
        awaitSuccess(w.user());
        assertAnonymized(w, before);
    }

    @Test
    @DisplayName("AC-2・AC-3: changed_by 以外の列（team_id/organization_id・old_mode・new_mode・confirmed・changed_at）は不変で、"
            + "他人・別テナントのログは 1 行も変わらない")
    void ac2_ac3_他列と対照群は不変() {
        World w = world();
        Map<Log, Map<String, Object>> before = rows(w.all());
        pending(w.user());
        publishPurge(w.user());
        awaitSuccess(w.user());
        awaitPurgePoolIdle();
        for (Log log : w.targets()) {
            Map<String, Object> after = row(log);
            for (String column : List.of("id", "old_mode", "new_mode", "confirmed", "changed_at")) {
                assertThat(after.get(column)).as("%s の %s", log, column).isEqualTo(before.get(log).get(column));
            }
        }
        assertAnonymized(w, before);
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-5
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-5: 名義ログが 0 件の利用者でも例外なく publicview を SUCCESS に記録し、他人のログに触れない")
    void ac5_ゼロ件でもSUCCESS() {
        World w = world();
        Map<Log, Map<String, Object>> before = rows(w.all());
        long empty = newUser("empty");
        pending(empty);
        publishPurge(empty);
        awaitSuccess(empty);
        assertThat(completion(empty).get("completed_at")).isNotNull();
        assertThat(rows(w.all())).isEqualTo(before);
    }

    @Test
    @DisplayName("AC-5（実フロー）: AccountPurgeService の 30 日後バッチが publicview の PENDING を登録し、users 削除後に SUCCESS へ進め changed_by を NULL にする")
    void ac5_実バッチがpublicviewを登録して完了() {
        World w = world();
        Map<Log, Map<String, Object>> before = rows(w.all());
        userService.requestWithdrawal(w.user(), new RequestWithdrawalRequest(null));
        inTx(() -> em.createNativeQuery("UPDATE users SET deleted_at = DATE_SUB(NOW(), INTERVAL 31 DAY) WHERE id = :id")
                .setParameter("id", w.user()).executeUpdate());
        accountPurgeService.purgeExpiredAccounts();
        await().atMost(Duration.ofSeconds(15)).until(() -> jdbc.queryForObject(
                "SELECT COUNT(*) FROM users WHERE id = ?", Long.class, w.user()) == 0);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM account_purge_completion_status "
                + "WHERE user_id = ? AND domain_name = ?", Long.class, w.user(), DOMAIN))
                .as("publicview が完了管理の対象ドメインに登録される").isEqualTo(1);
        awaitSuccess(w.user());
        assertAnonymized(w, before);
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-6 トランザクション境界
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-6a: 発行元トランザクションがロールバックされたら後片付けは走らず、commit されたときだけ NULL になる")
    void ac6a_発行元ロールバック() {
        World w = world();
        Map<Log, Map<String, Object>> before = rows(w.all());
        pending(w.user());
        transactionTemplate.executeWithoutResult(tx -> {
            events.publishEvent(new AccountPurgedEvent(w.user(), "hash-" + w.user()));
            tx.setRollbackOnly();
        });
        awaitPurgePoolIdle();
        assertThat(rows(w.all())).isEqualTo(before);
        assertThat(status(w.user())).isEqualTo("PENDING");

        publishPurge(w.user());
        awaitSuccess(w.user());
        assertAnonymized(w, before);
    }

    @Test
    @DisplayName("AC-6b・AC-6d: 片方の表の UPDATE が失敗したら publicview 全体（もう片方の表を含む）がロールバックして PENDING に残り、"
            + "実 retry で SUCCESS に回復し、再実行しても対象外は変わらない")
    void ac6b_片表失敗で全体ロールバックし実retryで回復() {
        World w = world();
        Map<Log, Map<String, Object>> before = rows(w.all());
        String teamTrigger = "cmp1530_tl_" + w.user();
        String orgTrigger = "cmp1530_ol_" + w.user();
        // どちらの表を先に更新する実装でも「後の表で失敗して先の表が巻き戻る」ことを検査するため、2 通りを順に試す。
        trigger(orgTrigger, "CREATE TRIGGER " + orgTrigger + " BEFORE UPDATE ON " + ORG_LOGS + " FOR EACH ROW BEGIN "
                + "IF OLD.changed_by = " + w.user() + " THEN SIGNAL SQLSTATE '45000' "
                + "SET MESSAGE_TEXT = 'cmp1530 org log failure'; END IF; END");
        pending(w.user());
        publishPurge(w.user());
        awaitPurgePoolIdle();
        awaitPurgePoolIdle();
        assertThat(status(w.user())).as("AC-6b 失敗は PENDING").isEqualTo("PENDING");
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(15)).untilAsserted(() ->
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_logs WHERE event_type = ? AND target_user_id = ? "
                + "AND JSON_UNQUOTE(JSON_EXTRACT(metadata, '$.domain')) = ?", Integer.class,
                AccountPurgeFailureAuditListener.EVENT_TYPE, w.user(), DOMAIN))
                .as("AC-6b 非同期リスナーの失敗は監査ログに残る").isEqualTo(1));
        assertThat(rows(w.all())).as("AC-6b 組織表で失敗→チーム表も巻き戻る").isEqualTo(before);

        rootDdl("DROP TRIGGER IF EXISTS " + orgTrigger);
        trigger(teamTrigger, "CREATE TRIGGER " + teamTrigger + " BEFORE UPDATE ON " + TEAM_LOGS + " FOR EACH ROW BEGIN "
                + "IF OLD.changed_by = " + w.user() + " THEN SIGNAL SQLSTATE '45000' "
                + "SET MESSAGE_TEXT = 'cmp1530 team log failure'; END IF; END");
        RetryResultResponse failed = retryFacade.retryDomainPurge(w.user(), DOMAIN);
        assertThat(failed.succeeded()).isFalse();
        assertThat(failed.newStatus()).isEqualTo("PENDING");
        assertThat(rows(w.all())).as("AC-6b チーム表で失敗→組織表も巻き戻る").isEqualTo(before);

        rootDdl("DROP TRIGGER IF EXISTS " + teamTrigger);
        RetryResultResponse recovered = retryFacade.retryDomainPurge(w.user(), DOMAIN);
        assertThat(recovered.succeeded()).as("AC-6d 実 retry で回復").isTrue();
        assertThat(recovered.newStatus()).isEqualTo("SUCCESS");
        assertAnonymized(w, before);

        Map<Log, Map<String, Object>> once = rows(w.all());
        RetryResultResponse again = retryFacade.retryDomainPurge(w.user(), DOMAIN);
        assertThat(again.retryCount()).isEqualTo(recovered.retryCount());
        assertThat(rows(w.all())).isEqualTo(once);
    }

    @Test
    @DisplayName("AC-6c・AC-6d: NULL 化の commit 後に完了記録が失敗しても NULL 化は維持されて PENDING に残り、実 retry で SUCCESS に回復する")
    void ac6c_完了記録失敗() {
        World w = world();
        Map<Log, Map<String, Object>> before = rows(w.all());
        String name = "cmp1530_pv_done_" + w.user();
        trigger(name, "CREATE TRIGGER " + name + " BEFORE UPDATE ON account_purge_completion_status FOR EACH ROW BEGIN "
                + "IF OLD.user_id = " + w.user() + " AND OLD.domain_name = '" + DOMAIN + "' AND NEW.status = 'SUCCESS' "
                + "THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'cmp1530 completion failure'; END IF; END");
        pending(w.user());
        publishPurge(w.user());
        await().atMost(Duration.ofSeconds(15)).until(() -> countChangedBy(w.user()) == 0);
        awaitPurgePoolIdle();
        assertThat(status(w.user())).as("AC-6c 完了記録の失敗は PENDING").isEqualTo("PENDING");
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(15)).untilAsserted(() ->
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_logs WHERE event_type = ? AND target_user_id = ? "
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
    @DisplayName("AC-7: 二重配送（2 回目の完了を観測）・リスナーの直接再実行・SUCCESS 後の再要求のいずれでも状態が変わらない")
    void ac7_冪等() throws Exception {
        World w = world();
        Map<Log, Map<String, Object>> before = rows(w.all());
        pending(w.user());

        awaitPurgePoolIdle();
        long c0 = completedTasks();
        publishPurge(w.user());
        awaitSuccess(w.user());
        awaitPurgePoolIdle();
        long perDelivery = completedTasks() - c0;
        assertThat(perDelivery).isPositive();
        assertAnonymized(w, before);
        Map<Log, Map<String, Object>> once = rows(w.all());
        Map<String, Object> doneOnce = completion(w.user());

        long c1 = completedTasks();
        publishPurge(w.user());
        await().atMost(Duration.ofSeconds(15)).until(() -> completedTasks() >= c1 + perDelivery);
        awaitPurgePoolIdle();
        assertThat(rows(w.all())).as("二重配送で変わらない").isEqualTo(once);
        // completed_at は共通の markSuccess が配送のたびに更新する既存の振る舞いなので比べない
        assertThat(completion(w.user()).get("status")).as("完了記録は SUCCESS のまま").isEqualTo("SUCCESS");
        assertThat(completion(w.user()).get("retry_count")).isEqualTo(doneOnce.get("retry_count"));

        assertThat(invokeListenerDirectly(w.user())).isTrue();
        assertThat(rows(w.all())).as("直接再実行で変わらない").isEqualTo(once);

        // SUCCESS 後の再要求は処理を省略する（後から生じた U のログにも触れない）
        Log late = new Log(TEAM_LOGS, teamLog(newTeam("late"), w.user()));
        RetryResultResponse skipped = retryFacade.retryDomainPurge(w.user(), DOMAIN);
        assertThat(skipped.newStatus()).isEqualTo("SUCCESS");
        assertThat(skipped.retryCount()).isEqualTo(((Number) doneOnce.get("retry_count")).intValue());
        assertThat(((Number) row(late).get("changed_by")).longValue()).as("SUCCESS 後は処理を省略").isEqualTo(w.user());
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
    @DisplayName("AC-8: retry は未認証 401・SYSTEM_ADMIN 以外 403（何も変えない）、SYSTEM_ADMIN の正規 retry は対象者のログだけを NULL にする")
    void ac8_retryのHTTP認可() throws Exception {
        World w = world();
        long admin = newUser("sysadmin");
        long member = newUser("member");
        Map<Log, Map<String, Object>> before = rows(w.all());
        pending(w.user());

        assertThat(retryHttp(null, null, w.user()).getResponse().getStatus()).isEqualTo(401);
        assertThat(retryHttp(member, "USER", w.user()).getResponse().getStatus()).isEqualTo(403);
        assertThat(retryHttp(member, "ADMIN", w.user()).getResponse().getStatus()).isEqualTo(403);
        assertThat(rows(w.all())).isEqualTo(before);
        assertThat(status(w.user())).isEqualTo("PENDING");

        MvcResult ok = retryHttp(admin, "SYSTEM_ADMIN", w.user());
        assertThat(ok.getResponse().getStatus()).isEqualTo(200);
        JsonNode data = objectMapper.readTree(ok.getResponse().getContentAsString()).path("data");
        assertThat(data.path("succeeded").asBoolean()).isTrue();
        assertThat(data.path("newStatus").asText()).isEqualTo("SUCCESS");
        assertAnonymized(w, before);
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-9 性能
    // ═════════════════════════════════════════════════════════════════════

    private long authorWithLogs(int n) {
        long u = newUser("n" + n);
        long team = newTeam("perf" + n);
        long org = newOrg("perf" + n);
        for (int i = 0; i < n; i++) {
            teamLog(team, u);
            orgLog(org, u);
        }
        pending(u);
        return u;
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

    private static Predicate<String> updateOf(String table) {
        Pattern p = Pattern.compile("^update\\s+`?" + table + "`?\\b.*changed_by.*", Pattern.DOTALL);
        return s -> p.matcher(s).matches();
    }

    private static Predicate<String> selectOn(String table) {
        Pattern p = Pattern.compile("\\b" + table + "\\b");
        return s -> s.startsWith("select") && p.matcher(s).find();
    }

    @Test
    @DisplayName("AC-9: changed_by の NULL 化 UPDATE は各表 1 本で、ログの SELECT は件数（1 件と 30 件）に比例しない")
    void ac9_件数に比例しない() {
        long one = authorWithLogs(1);
        long many = authorWithLogs(30);
        List<String> sqlOne = retryCaptured(one);
        List<String> sqlMany = retryCaptured(many);
        for (String table : List.of(TEAM_LOGS, ORG_LOGS)) {
            assertThat(count(sqlOne, updateOf(table))).as("N=1 の %s UPDATE", table).isEqualTo(1);
            assertThat(count(sqlMany, updateOf(table))).as("N=30 の %s UPDATE", table).isEqualTo(1);
            assertThat(count(sqlMany, selectOn(table))).as("%s の SELECT は件数に比例しない", table)
                    .isEqualTo(count(sqlOne, selectOn(table)));
        }
        assertThat(countChangedBy(many)).isZero();
    }
}
