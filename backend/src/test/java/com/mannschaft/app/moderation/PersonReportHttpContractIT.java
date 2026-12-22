package com.mannschaft.app.moderation;

import com.mannschaft.app.auth.service.AuthTokenService;
import com.mannschaft.app.auth.service.UserService;
import com.mannschaft.app.auth.service.UserOperationRunner;
import com.mannschaft.app.auth.dto.RequestWithdrawalRequest;
import com.mannschaft.app.moderation.person.PersonReportTransaction;
import com.mannschaft.app.moderation.person.PersonReportDtos;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import java.time.Duration;
import static org.awaitility.Awaitility.await;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.LockDataPageResidency;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.support.test.MembershipTestHelper;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.List;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.assertj.core.api.Assertions.assertThat;

/** 人通報の実 Security・MySQL を通す HTTP 契約（CMP-260929-2235）。 */
@AutoConfigureMockMvc
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class PersonReportHttpContractIT extends AbstractMySqlIntegrationTest {
    private static final long ACTOR = 9312301L;
    private static final long TARGET = 9312302L;
    private long teamId;
    private String platformReportId;
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper mapper;
    @Autowired AuthTokenService tokens;
    @Autowired EntityManager em;
    @Autowired PlatformTransactionManager txManager;
    @Autowired UserService userService;
    @Autowired UserOperationRunner userOperations;
    @Autowired PersonReportTransaction reportTransaction;
    @Autowired JdbcTemplate jdbc;
    @Autowired @Qualifier("event-pool") ThreadPoolTaskExecutor eventPool;

    @BeforeEach void seed() {
        new TransactionTemplate(txManager).executeWithoutResult(status -> seedInTransaction());
    }
    private void seedInTransaction() {
        MembershipTestHelper.insertActiveUser(em, ACTOR);
        MembershipTestHelper.insertActiveUser(em, TARGET);
        em.createNativeQuery("UPDATE users SET public_profile_enabled = true WHERE id = :id").setParameter("id", TARGET).executeUpdate();
        em.createNativeQuery("INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, created_at, updated_at) VALUES ('人通報試験', 'PUBLIC', 1, 0, 0, CONCAT('person-rpt-', LEFT(REPLACE(UUID(),'-',''),8)), NOW(), NOW())").executeUpdate();
        teamId = ((Number) em.createNativeQuery("SELECT LAST_INSERT_ID()").getSingleResult()).longValue();
        MembershipTestHelper.insertMembership(em, ACTOR, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, TARGET, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, ACTOR, "ADMIN", teamId, null);
        MembershipTestHelper.insertUserRole(em, TARGET, "ADMIN", teamId, null);
        em.flush();
    }
    @AfterEach void cleanup() {
        var executor = eventPool.getThreadPoolExecutor();
        await().atMost(Duration.ofSeconds(30)).until(() -> executor.getActiveCount() == 0
                && executor.getQueue().isEmpty() && executor.getCompletedTaskCount() == executor.getTaskCount());
        new TransactionTemplate(txManager).executeWithoutResult(status -> {
            Number table = (Number) em.createNativeQuery("select count(*) from information_schema.tables where table_schema = database() and table_name = 'person_reports'").getSingleResult();
            if (table.longValue() != 0) {
                if (platformReportId != null) {
                    em.createNativeQuery("delete from person_report_history where report_id = UNHEX(REPLACE(:id, '-', ''))")
                        .setParameter("id", platformReportId).executeUpdate();
                    em.createNativeQuery("delete from person_reports where id = UNHEX(REPLACE(:id, '-', ''))")
                        .setParameter("id", platformReportId).executeUpdate();
                }
                em.createNativeQuery("delete from person_report_history where report_id in (select id from person_reports where scope_type = 'TEAM' and scope_id = :team)")
                    .setParameter("team", teamId).executeUpdate();
                em.createNativeQuery("delete from person_reports where scope_type = 'TEAM' and scope_id = :team")
                    .setParameter("team", teamId).executeUpdate();
            }
            em.createNativeQuery("delete from audit_logs where user_id = :target and event_type = 'WITHDRAWAL_REQUESTED'")
                    .setParameter("target", TARGET).executeUpdate();
            em.createNativeQuery("delete from user_roles where user_id in (:actor, :target)").setParameter("actor", ACTOR).setParameter("target", TARGET).executeUpdate();
            em.createNativeQuery("delete from memberships where user_id in (:actor, :target)").setParameter("actor", ACTOR).setParameter("target", TARGET).executeUpdate();
            em.createNativeQuery("delete from teams where id = :team").setParameter("team", teamId).executeUpdate();
            em.createNativeQuery("delete from users where id in (:actor, :target)").setParameter("actor", ACTOR).setParameter("target", TARGET).executeUpdate();
        });
    }
    private String body() {
        return "{\"targetType\":\"USER\",\"targetKey\":\"" + TARGET
                + "\",\"scopeType\":\"TEAM\",\"scopeId\":\"" + teamId
                + "\",\"reason\":\"HARASSMENT\",\"description\":\"補足\"}";
    }
    @Test @DisplayName("公開対象と双方の現役所属から候補を表示")
    void commonActiveScopeIsEligible() throws Exception {
        mvc.perform(get("/api/v1/person-reports/eligible-scopes").header("Authorization", token())
                .param("targetType", "USER").param("targetKey", String.valueOf(TARGET)))
            .andExpect(status().isOk()).andExpect(jsonPath("$.data.content[0].scopeType").value("TEAM"))
            .andExpect(jsonPath("$.data.content[0].scopeId").value(String.valueOf(teamId)));
    }
    @Test @DisplayName("公開をやめた対象は空候補")
    void privateTargetIsNotEligible() throws Exception {
        new TransactionTemplate(txManager).executeWithoutResult(status ->
                em.createNativeQuery("UPDATE users SET public_profile_enabled = false WHERE id = :id").setParameter("id", TARGET).executeUpdate());
        mvc.perform(get("/api/v1/person-reports/eligible-scopes").header("Authorization", token())
                .param("targetType", "USER").param("targetKey", String.valueOf(TARGET)))
            .andExpect(status().isOk()).andExpect(jsonPath("$.data.content").isEmpty());
    }
    @Test @DisplayName("同一対象と宛先の未対応通報を重複受付しない")
    void duplicateOpenReportConflicts() throws Exception {
        mvc.perform(post("/api/v1/person-reports").header("Authorization", token()).contentType(MediaType.APPLICATION_JSON).content(body()))
            .andExpect(status().isCreated()).andExpect(jsonPath("$.data.reporterUserId").doesNotExist());
        mvc.perform(post("/api/v1/person-reports").header("Authorization", token()).contentType(MediaType.APPLICATION_JSON).content(body()))
            .andExpect(status().isConflict());
    }

    /** 指定接続の待機をDBで観測してからlock保持側を解放する。 */
    private void awaitLockWait(long blockingConnection) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (System.nanoTime() < deadline) {
            LockDataPageResidency.touch(jdbc, "users", TARGET);
            Integer count = jdbc.queryForObject("""
                SELECT COUNT(*) FROM performance_schema.data_lock_waits w
                JOIN performance_schema.threads t ON t.THREAD_ID = w.BLOCKING_THREAD_ID
                JOIN performance_schema.data_locks b ON b.ENGINE = w.ENGINE AND b.ENGINE_LOCK_ID = w.BLOCKING_ENGINE_LOCK_ID
                WHERE t.PROCESSLIST_ID = ? AND b.OBJECT_SCHEMA = DATABASE()
                  AND b.OBJECT_NAME = 'users' AND b.INDEX_NAME = 'PRIMARY' AND b.LOCK_DATA = CAST(? AS CHAR)
                """, Integer.class, blockingConnection, TARGET);
            if (count != null && count > 0) return;
            Thread.onSpinWait();
        }
        throw new AssertionError("Expected an InnoDB lock wait on connection " + blockingConnection);
    }

    @Test @DisplayName("通報先行は退会がロックを待ち受付後に匿名化される")
    void reportBeforeWithdrawal() throws Exception { assertReportBeforeWithdrawal("TEAM", teamId); }

    @Test @DisplayName("運営受付先行は退会がロックを待ち受付後に双方と本文を匿名化")
    void platformReportBeforeWithdrawal() throws Exception { assertReportBeforeWithdrawal("PLATFORM", 0L); }

    /** 共通のユーザー行ロックと、本番の宛先別受付トランザクションで commit の両順序を観測する。 */
    private void assertReportBeforeWithdrawal(String scopeType, long scopeId) throws Exception {
        var createdId = new java.util.concurrent.atomic.AtomicReference<String>();
        var holding = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var connection = new java.util.concurrent.atomic.AtomicLong();
        try (var pool = Executors.newFixedThreadPool(2)) {
            var report = pool.submit(() -> userOperations.withActiveUsers(ACTOR, TARGET, () -> {
                connection.set(jdbc.queryForObject("SELECT CONNECTION_ID()", Long.class));
                var created = "PLATFORM".equals(scopeType)
                        ? reportTransaction.createPlatform(ACTOR, TARGET,
                            new PersonReportDtos.PlatformCreate("USER", String.valueOf(TARGET), ReportReason.HARASSMENT, "補足"))
                        : reportTransaction.create(ACTOR, TARGET, scopeType, scopeId,
                            new PersonReportDtos.Create("USER", String.valueOf(TARGET), scopeType, String.valueOf(scopeId), ReportReason.HARASSMENT, "補足"));
                createdId.set(created.id());
                if ("PLATFORM".equals(scopeType)) platformReportId = created.id();
                holding.countDown();
                try { if (!release.await(60, TimeUnit.SECONDS)) throw new AssertionError("release timeout"); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new RuntimeException(e); }
                return created;
            }));
            try {
                assertThat(holding.await(30, TimeUnit.SECONDS)).isTrue();
                var withdrawal = pool.submit(() -> userService.requestWithdrawal(TARGET, new RequestWithdrawalRequest(null)));
                awaitLockWait(connection.get());
                release.countDown();
                assertThat(report.get(30, TimeUnit.SECONDS).status()).isEqualTo("OPEN");
                withdrawal.get(30, TimeUnit.SECONDS);
            } finally { release.countDown(); }
        }
        var row = jdbc.queryForMap("SELECT reporter_user_id, target_user_id, reason, description, status FROM person_reports WHERE id=UNHEX(REPLACE(?, '-', ''))", createdId.get());
        assertThat(row.get("reporter_user_id")).isNull();
        assertThat(row.get("target_user_id")).isNull();
        assertThat(row.get("reason")).isNull();
        assertThat(row.get("description")).isNull();
        assertThat(row.get("status")).isEqualTo("WITHDRAWN");
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM person_report_history h JOIN person_reports r ON r.id = h.report_id
                WHERE r.id=UNHEX(REPLACE(?, '-', '')) AND h.action = 'WITHDRAWN' AND h.actor_user_id IS NULL
                """, Integer.class, createdId.get())).isEqualTo(1);
    }

    @Test @DisplayName("退会先行は通報HTTPがロックを待ち個人情報を残さない")
    void withdrawalBeforeReport() throws Exception { assertWithdrawalBeforeReport("TEAM", teamId); }

    @Test @DisplayName("退会先行は運営受付HTTPがロックを待ち404で個人情報を残さない")
    void withdrawalBeforePlatformReport() throws Exception { assertWithdrawalBeforeReport("PLATFORM", 0L); }

    private void assertWithdrawalBeforeReport(String scopeType, long scopeId) throws Exception {
        String endpoint = "/api/v1/person-reports" + ("PLATFORM".equals(scopeType) ? "/platform" : "");
        String request = "PLATFORM".equals(scopeType)
                ? mapper.writeValueAsString(new PersonReportDtos.PlatformCreate("USER", String.valueOf(TARGET), ReportReason.HARASSMENT, "補足"))
                : body();
        var holding = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var connection = new java.util.concurrent.atomic.AtomicLong();
        String authorization = token();
        try (var pool = Executors.newFixedThreadPool(2)) {
            var withdrawal = pool.submit(() -> new TransactionTemplate(txManager).executeWithoutResult(status -> {
                userService.requestWithdrawal(TARGET, new RequestWithdrawalRequest(null));
                connection.set(jdbc.queryForObject("SELECT CONNECTION_ID()", Long.class));
                holding.countDown();
                try { if (!release.await(60, TimeUnit.SECONDS)) throw new AssertionError("release timeout"); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new RuntimeException(e); }
            }));
            try {
                assertThat(holding.await(30, TimeUnit.SECONDS)).isTrue();
                var report = pool.submit(() -> mvc.perform(post(endpoint).header("Authorization", authorization)
                        .contentType(MediaType.APPLICATION_JSON).content(request)).andReturn().getResponse().getStatus());
                awaitLockWait(connection.get());
                release.countDown();
                withdrawal.get(30, TimeUnit.SECONDS);
                assertThat(report.get(30, TimeUnit.SECONDS)).isEqualTo(404);
            } finally { release.countDown(); }
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM person_reports WHERE scope_type=? AND scope_id=? AND reporter_user_id=?", Integer.class, scopeType, scopeId, ACTOR)).isZero();
    }

    private String token() { return token(ACTOR); }
    private String token(long user) { return "Bearer " + tokens.issueAccessToken(user, List.of("USER")); }

    @Test @DisplayName("管理者は一覧から通報者IDを受け取らず対象本人は件数から除外")
    void administratorCannotSeeReporterAndTargetCannotSeeOwnReport() throws Exception {
        mvc.perform(post("/api/v1/person-reports").header("Authorization", token()).contentType(MediaType.APPLICATION_JSON).content(body()))
            .andExpect(status().isCreated());
        String url = "/api/v1/teams/" + teamId + "/person-reports";
        String response = mvc.perform(get(url).header("Authorization", token()))
            .andExpect(status().isOk()).andExpect(jsonPath("$.data.totalElements").value(1))
            .andExpect(jsonPath("$.data.content[0].reporterUserId").doesNotExist())
            .andReturn().getResponse().getContentAsString();
        assertThat(response).doesNotContain("reportedBy", "reporterId");
        mvc.perform(get(url).header("Authorization", token(TARGET)))
            .andExpect(status().isOk()).andExpect(jsonPath("$.data.totalElements").value(0));
    }

    @Test @DisplayName("対象管理者は自分の通報の詳細直リンクを読めない")
    void targetAdminCannotOpenOwnReport() throws Exception {
        String created = mvc.perform(post("/api/v1/person-reports").header("Authorization", token()).contentType(MediaType.APPLICATION_JSON).content(body()))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        String id = mapper.readTree(created).path("data").path("id").asText();
        mvc.perform(get("/api/v1/teams/" + teamId + "/person-reports/" + id).header("Authorization", token(TARGET)))
            .andExpect(status().isNotFound());
    }
    @Test @DisplayName("受付前に対象が脱退すれば404")
    void membershipLostBeforeSubmission() throws Exception {
        new TransactionTemplate(txManager).executeWithoutResult(status ->
                em.createNativeQuery("UPDATE memberships SET left_at = NOW() WHERE user_id = :user AND scope_type = 'TEAM' AND scope_id = :team")
                    .setParameter("user", TARGET).setParameter("team", teamId).executeUpdate());
        mvc.perform(post("/api/v1/person-reports").header("Authorization", token()).contentType(MediaType.APPLICATION_JSON).content(body()))
            .andExpect(status().isNotFound());
    }

    @Test @DisplayName("不存在の対象は空ページで候補を漏らさない")
    void missingTargetReturnsEmptyPage() throws Exception {
        mvc.perform(get("/api/v1/person-reports/eligible-scopes")
                .header("Authorization", token()).param("targetType", "USER")
                .param("targetKey", "987654321").param("page", "0").param("size", "20"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.data.content").isEmpty())
            .andExpect(jsonPath("$.data.totalElements").value(0));
    }

    @Test @DisplayName("存在しない対象への受付は404")
    void missingTargetCannotBeReported() throws Exception {
        mvc.perform(post("/api/v1/person-reports").header("Authorization", token())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"targetType\":\"USER\",\"targetKey\":\"987654321\",\"scopeType\":\"TEAM\",\"scopeId\":\"123\",\"reason\":\"HARASSMENT\"}"))
            .andExpect(status().isNotFound());
    }
}
