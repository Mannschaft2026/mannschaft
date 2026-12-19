package com.mannschaft.app.moderation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.dto.RequestWithdrawalRequest;
import com.mannschaft.app.auth.service.AuthTokenService;
import com.mannschaft.app.auth.service.UserService;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.ExtendedScopeClosed;
import com.mannschaft.app.support.test.MembershipTestHelper;

import jakarta.persistence.EntityManager;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import javax.sql.DataSource;

/** 承認済み第2段階の試練。実 Security・実 MySQL で未実装の運営 API を red にする。 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class PlatformPersonReportHttpContractIT extends AbstractMySqlIntegrationTest {
    private static final long ACTOR = 9322301L;
    private static final long ADMIN = 9322302L;
    private static final long OTHER = 9322303L;
    private static final long TARGET = 9322310L;
    private static final String INTAKE = "/api/v1/person-reports/platform";
    private static final String INBOX = "/api/v1/admin/moderation/person-reports";
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper mapper;
    @Autowired AuthTokenService tokens;
    @Autowired EntityManager em;
    @Autowired PlatformTransactionManager tm;
    @Autowired JdbcTemplate jdbc;
    @Autowired UserService users;
    @Autowired DataSource dataSource;

    @Autowired
    @Qualifier("event-pool")
    ThreadPoolTaskExecutor events;

    private final List<String> ids = new ArrayList<>();

    @BeforeEach
    void seed() {
        new TransactionTemplate(tm)
                .executeWithoutResult(
                        s -> {
                            for (long id :
                                    List.of(
                                            ACTOR,
                                            ADMIN,
                                            OTHER,
                                            TARGET,
                                            TARGET + 1,
                                            TARGET + 2,
                                            TARGET + 3,
                                            TARGET + 4,
                                            TARGET + 5,
                                            TARGET + 6)) {
                                MembershipTestHelper.insertActiveUser(em, id);
                                em.createNativeQuery(
                                                "UPDATE users SET public_profile_enabled=true WHERE"
                                                        + " id=:id")
                                        .setParameter("id", id)
                                        .executeUpdate();
                            }
                            MembershipTestHelper.insertUserRole(
                                    em, ADMIN, "SYSTEM_ADMIN", null, null);
                            em.flush();
                        });
    }

    @AfterEach
    void cleanup() {
        var executor = events.getThreadPoolExecutor();
        await().atMost(Duration.ofSeconds(30))
                .until(() -> executor.getActiveCount() == 0 && executor.getQueue().isEmpty());
        jdbc.execute("DROP TRIGGER IF EXISTS cmp2235_platform_outcome_gate");
        jdbc.execute("DROP TRIGGER IF EXISTS cmp2235_platform_history_failure");
        jdbc.execute("DROP TRIGGER IF EXISTS cmp2235_platform_intake_failure");
        for (String id : ids) {
            jdbc.update(
                    "DELETE FROM person_report_history WHERE report_id=UNHEX(REPLACE(?,'-',''))",
                    id);
            jdbc.update("DELETE FROM person_reports WHERE id=UNHEX(REPLACE(?,'-',''))", id);
        }
        // 応答前に失敗した受付も試験専用利用者だけを対象に後始末する。
        jdbc.update(
                "DELETE h FROM person_report_history h JOIN person_reports r ON r.id=h.report_id"
                    + " WHERE r.reporter_user_id BETWEEN ? AND ? OR r.target_user_id BETWEEN ? AND"
                    + " ?",
                ACTOR,
                TARGET + 6,
                ACTOR,
                TARGET + 6);
        jdbc.update(
                "DELETE FROM person_reports WHERE reporter_user_id BETWEEN ? AND ? OR"
                        + " target_user_id BETWEEN ? AND ?",
                ACTOR,
                TARGET + 6,
                ACTOR,
                TARGET + 6);
        jdbc.update("DELETE FROM audit_logs WHERE user_id BETWEEN ? AND ?", ACTOR, TARGET + 6);
        jdbc.update("DELETE FROM user_roles WHERE user_id BETWEEN ? AND ?", ACTOR, TARGET + 6);
        jdbc.update("DELETE FROM users WHERE id BETWEEN ? AND ?", ACTOR, TARGET + 6);
    }

    private String token(long actor) {
        return "Bearer "
                + tokens.issueAccessToken(
                        actor, actor == ADMIN ? List.of("SYSTEM_ADMIN") : List.of("USER"));
    }

    private String body(long target, String description) throws Exception {
        var body = new HashMap<String, Object>();
        body.put("targetType", "USER");
        body.put("targetKey", String.valueOf(target));
        body.put("reason", "HARASSMENT");
        if (description != null) body.put("description", description);
        return mapper.writeValueAsString(body);
    }

    private ResultActions submit(long actor, long target, String description) throws Exception {
        return mvc.perform(
                post(INTAKE)
                        .header("Authorization", token(actor))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(target, description)));
    }

    private String created(long actor, long target) throws Exception {
        String json =
                submit(actor, target, "非公開の補足")
                        .andExpect(status().isCreated())
                        .andReturn()
                        .getResponse()
                        .getContentAsString();
        String id = mapper.readTree(json).path("data").path("id").asText();
        ids.add(id);
        return id;
    }

    private String fixture(long reporter, long target, String scope, long scopeId) {
        String id = UUID.randomUUID().toString();
        ids.add(id);
        jdbc.update(
                "INSERT INTO person_reports"
                    + " (id,scope_type,scope_id,reporter_user_id,target_user_id,reason,description,status,created_at,updated_at)"
                    + " VALUES"
                    + " (UNHEX(REPLACE(?,'-','')),?,?,?,?,'HARASSMENT','非公開の補足','OPEN',UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))",
                id,
                scope,
                scopeId,
                reporter,
                target);
        return id;
    }

    private ResultActions outcome(long actor, String id, String state) throws Exception {
        return mvc.perform(
                patch(INBOX + "/" + id + "/outcome")
                        .header("Authorization", token(actor))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(Map.of("status", state))));
    }

    @Test
    @DisplayName("AC1 共通所属ゼロでも運営へ受付し保存スコープを固定")
    void acceptsWithoutSharedMembership() throws Exception {
        String id = created(ACTOR, TARGET);
        assertThat(
                        jdbc.queryForObject(
                                "SELECT scope_type FROM person_reports WHERE"
                                        + " id=UNHEX(REPLACE(?,'-',''))",
                                String.class,
                                id))
                .isEqualTo("PLATFORM");
        assertThat(
                        jdbc.queryForObject(
                                "SELECT scope_id FROM person_reports WHERE"
                                        + " id=UNHEX(REPLACE(?,'-',''))",
                                Long.class,
                                id))
                .isZero();
    }

    @Test
    @DisplayName("AC2 未認証は401")
    void unauthenticatedIsUnauthorized() throws Exception {
        mvc.perform(
                        post(INTAKE)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(body(TARGET, null)))
                .andExpect(status().isUnauthorized());
    }

    @Test
    @DisplayName("AC2 自己・非公開・不存在は404")
    void unavailableTargetsAreNotFound() throws Exception {
        submit(ACTOR, ACTOR, null).andExpect(status().isNotFound());
        submit(ACTOR, 999999999L, null).andExpect(status().isNotFound());
        jdbc.update("UPDATE users SET public_profile_enabled=false WHERE id=?", TARGET);
        submit(ACTOR, TARGET, null).andExpect(status().isNotFound());
    }

    @Test
    @DisplayName("AC2 理由欠落と1001文字は400で枠を使わない")
    void invalidInputDoesNotConsumeQuota() throws Exception {
        mvc.perform(
                        post(INTAKE)
                                .header("Authorization", token(ACTOR))
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        "{\"targetType\":\"USER\",\"targetKey\":\""
                                                + TARGET
                                                + "\"}"))
                .andExpect(status().isBadRequest());
        submit(ACTOR, TARGET, "あ".repeat(1001)).andExpect(status().isBadRequest());
        for (int i = 0; i < 5; i++) created(ACTOR, TARGET + i);
    }

    @Test
    @DisplayName("AC2 補足省略と1000文字を受理")
    void acceptsDescriptionBoundaries() throws Exception {
        submit(ACTOR, TARGET, null).andExpect(status().isCreated());
        submit(ACTOR, TARGET + 1, "あ".repeat(1000)).andExpect(status().isCreated());
    }

    @Test
    @DisplayName("AC3 並行重複受付は201と409")
    void duplicateHasOneWinner() throws Exception {
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var a =
                    pool.submit(
                            () -> {
                                start.await();
                                return submit(ACTOR, TARGET, null)
                                        .andReturn()
                                        .getResponse()
                                        .getStatus();
                            });
            var b =
                    pool.submit(
                            () -> {
                                start.await();
                                return submit(ACTOR, TARGET, null)
                                        .andReturn()
                                        .getResponse()
                                        .getStatus();
                            });
            start.countDown();
            assertThat(List.of(a.get(30, TimeUnit.SECONDS), b.get(30, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(201, 409);
        }
        assertThat(
                        jdbc.queryForObject(
                                "SELECT COUNT(*) FROM person_reports WHERE reporter_user_id=? AND"
                                        + " scope_type='PLATFORM'",
                                Integer.class,
                                ACTOR))
                .isEqualTo(1);
    }

    @Test
    @DisplayName("AC3 所属先への通報と運営への明示送信は独立")
    void tenantReportIsIndependent() throws Exception {
        fixture(ACTOR, TARGET, "TEAM", 9322399L);
        created(ACTOR, TARGET);
    }

    @Test
    @DisplayName("AC4 5件・6件目429・重複409・別人の枠")
    void quotaAndDuplicatesAreIndependent() throws Exception {
        for (int i = 0; i < 5; i++) created(ACTOR, TARGET + i);
        submit(ACTOR, TARGET, null).andExpect(status().isConflict());
        var limited =
                submit(ACTOR, TARGET + 5, null)
                        .andExpect(status().isTooManyRequests())
                        .andReturn()
                        .getResponse();
        String retryAfter = limited.getHeader("Retry-After");
        assertThat(retryAfter).matches("[0-9]+");
        assertThat(Long.parseLong(retryAfter)).isBetween(1L, 86400L);
        created(OTHER, TARGET + 5);
    }

    @Test
    @DisplayName("AC4 24時間経過した受付は枠から除外")
    void expiredReportsDoNotConsumeQuota() throws Exception {
        for (int i = 0; i < 5; i++) {
            String id = fixture(ACTOR, TARGET + i, "PLATFORM", 0);
            jdbc.update(
                    "UPDATE person_reports SET created_at=UTC_TIMESTAMP(6)-INTERVAL 25 HOUR WHERE"
                            + " id=UNHEX(REPLACE(?,'-',''))",
                    id);
        }
        created(ACTOR, TARGET + 5);
    }

    @Test
    @DisplayName("AC4 残り1枠の並行送信は一方だけ201")
    void concurrentQuotaHasOneWinner() throws Exception {
        for (int i = 0; i < 4; i++) fixture(ACTOR, TARGET + i, "PLATFORM", 0);
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var a =
                    pool.submit(
                            () -> {
                                start.await();
                                return submit(ACTOR, TARGET + 4, null)
                                        .andReturn()
                                        .getResponse()
                                        .getStatus();
                            });
            var b =
                    pool.submit(
                            () -> {
                                start.await();
                                return submit(ACTOR, TARGET + 5, null)
                                        .andReturn()
                                        .getResponse()
                                        .getStatus();
                            });
            start.countDown();
            assertThat(List.of(a.get(30, TimeUnit.SECONDS), b.get(30, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(201, 429);
        }
    }

    @Test
    @DisplayName("AC5 一般利用者の運営一覧・詳細・更新直指定を拒否")
    void ordinaryUserCannotAccessInbox() throws Exception {
        String id = fixture(ACTOR, TARGET, "PLATFORM", 0);
        mvc.perform(get(INBOX).header("Authorization", token(OTHER)))
                .andExpect(status().isForbidden());
        mvc.perform(get(INBOX + "/" + id).header("Authorization", token(OTHER)))
                .andExpect(status().isForbidden());
        outcome(OTHER, id, "RESOLVED").andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("AC5 当事者とTEAM・ORGANIZATIONを件数から除外し詳細・更新404")
    void participantsAndTenantIdsAreExcluded() throws Exception {
        var hidden =
                List.of(
                        fixture(ADMIN, TARGET, "PLATFORM", 0),
                        fixture(ACTOR, ADMIN, "PLATFORM", 0),
                        fixture(ACTOR, TARGET, "TEAM", 9322399L),
                        fixture(ACTOR, TARGET, "ORGANIZATION", 9322399L));
        mvc.perform(get(INBOX).header("Authorization", token(ADMIN)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totalElements").value(0));
        for (String id : hidden) {
            mvc.perform(get(INBOX + "/" + id).header("Authorization", token(ADMIN)))
                    .andExpect(status().isNotFound());
            outcome(ADMIN, id, "RESOLVED").andExpect(status().isNotFound());
        }
    }

    @Test
    @DisplayName("AC5 権限喪失後は発行済みトークンでも拒否")
    void revokedAdminIsRejected() throws Exception {
        String authorization = token(ADMIN);
        jdbc.update("DELETE FROM user_roles WHERE user_id=?", ADMIN);
        mvc.perform(get(INBOX).header("Authorization", authorization))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("AC6 空一覧は200と空配列")
    void emptyInboxIsEmptyPage() throws Exception {
        mvc.perform(get(INBOX).header("Authorization", token(ADMIN)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.content").isEmpty())
                .andExpect(jsonPath("$.data.totalElements").value(0));
    }

    @Test
    @DisplayName("AC6 最大50件で安定ページングし補足と通報者を返さない")
    void pagingIsBoundedStableAndPrivate() throws Exception {
        // 同一対象でも対応済みなら重複制約の対象外。時刻同値でidによる安定順も検査する。
        for (int i = 0; i < 53; i++) {
            String id = fixture(ACTOR, TARGET, "PLATFORM", 0);
            jdbc.update(
                    "UPDATE person_reports SET status='RESOLVED',created_at=UTC_DATE() WHERE"
                            + " id=UNHEX(REPLACE(?,'-',''))",
                    id);
        }
        String first =
                mvc.perform(get(INBOX).param("size", "100").header("Authorization", token(ADMIN)))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.data.content.length()").value(50))
                        .andExpect(jsonPath("$.data.totalElements").value(53))
                        .andReturn()
                        .getResponse()
                        .getContentAsString();
        var content = mapper.readTree(first).path("data").path("content");
        for (var row : content) {
            assertThat(row.has("description")).isFalse();
            assertThat(row.has("reporterUserId")).isFalse();
        }
        String second =
                mvc.perform(get(INBOX).param("size", "100").header("Authorization", token(ADMIN)))
                        .andExpect(status().isOk())
                        .andReturn()
                        .getResponse()
                        .getContentAsString();
        assertThat(mapper.readTree(second).path("data").path("content")).isEqualTo(content);
        mvc.perform(
                        get(INBOX)
                                .param("size", "50")
                                .param("page", "1")
                                .header("Authorization", token(ADMIN)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.content.length()").value(3));
    }

    @Test
    @DisplayName("AC7 同じ結果の再送は履歴を増やさず詳細は通報者非公開")
    void outcomeIsIdempotentAndPrivate() throws Exception {
        String id = fixture(ACTOR, TARGET, "PLATFORM", 0);
        for (int attempt = 0; attempt < 2; attempt++) {
            String response =
                    outcome(ADMIN, id, "RESOLVED")
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.data.id").value(id))
                            .andExpect(jsonPath("$.data.status").value("RESOLVED"))
                            .andExpect(jsonPath("$.data.reviewedAt").isNotEmpty())
                            .andReturn()
                            .getResponse()
                            .getContentAsString();
            var data = mapper.readTree(response).path("data");
            var fields = new HashSet<String>();
            data.fieldNames().forEachRemaining(fields::add);
            assertThat(fields).containsExactlyInAnyOrder("id", "status", "reviewedAt");
        }
        assertThat(
                        jdbc.queryForObject(
                                "SELECT COUNT(*) FROM person_report_history WHERE"
                                    + " report_id=UNHEX(REPLACE(?,'-','')) AND action='RESOLVED'",
                                Integer.class,
                                id))
                .isEqualTo(1);
        String detail =
                mvc.perform(get(INBOX + "/" + id).header("Authorization", token(ADMIN)))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.data.description").value("非公開の補足"))
                        .andReturn()
                        .getResponse()
                        .getContentAsString();
        assertThat(detail)
                .doesNotContain("reporterUserId", "reporterId", "actorUserId", "reportedBy");
    }

    @Test
    @DisplayName("AC7 異なる対応結果の並行更新は200と409")
    void competingOutcomesHaveOneWinner() throws Exception {
        String id = fixture(ACTOR, TARGET, "PLATFORM", 0);
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var a =
                    pool.submit(
                            () -> {
                                start.await();
                                return outcome(ADMIN, id, "RESOLVED")
                                        .andReturn()
                                        .getResponse()
                                        .getStatus();
                            });
            var b =
                    pool.submit(
                            () -> {
                                start.await();
                                return outcome(ADMIN, id, "DISMISSED")
                                        .andReturn()
                                        .getResponse()
                                        .getStatus();
                            });
            start.countDown();
            assertThat(List.of(a.get(30, TimeUnit.SECONDS), b.get(30, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(200, 409);
        }
        assertThat(
                        jdbc.queryForObject(
                                "SELECT COUNT(*) FROM person_report_history WHERE"
                                        + " report_id=UNHEX(REPLACE(?,'-',''))",
                                Integer.class,
                                id))
                .isEqualTo(1);
    }

    @Test
    @DisplayName("AC7 履歴書込失敗時は案件もロールバック")
    void failedHistoryRollsBackOutcome() throws Exception {
        String id = fixture(ACTOR, TARGET, "PLATFORM", 0);
        jdbc.execute(
                "CREATE TRIGGER cmp2235_platform_history_failure BEFORE INSERT ON"
                        + " person_report_history FOR EACH ROW BEGIN IF NEW.report_id=UNHEX('"
                        + id.replace("-", "")
                        + "') THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='試験の履歴失敗'; END IF;"
                        + " END");
        try {
            outcome(ADMIN, id, "RESOLVED").andExpect(status().is5xxServerError());
        } finally {
            jdbc.execute("DROP TRIGGER cmp2235_platform_history_failure");
        }
        assertThat(
                        jdbc.queryForObject(
                                "SELECT status FROM person_reports WHERE"
                                        + " id=UNHEX(REPLACE(?,'-',''))",
                                String.class,
                                id))
                .isEqualTo("OPEN");
        assertThat(
                        jdbc.queryForObject(
                                "SELECT COUNT(*) FROM person_report_history WHERE"
                                        + " report_id=UNHEX(REPLACE(?,'-',''))",
                                Integer.class,
                                id))
                .isZero();
    }

    @Test
    @DisplayName("AC8 対象退会は双方と本文を消去し対応結果を保存")
    void targetWithdrawalPreservesOutcomeOnly() throws Exception {
        String id = created(ACTOR, TARGET);
        outcome(ADMIN, id, "RESOLVED").andExpect(status().isOk());
        users.requestWithdrawal(TARGET, new RequestWithdrawalRequest(null));
        assertAnonymous(id, "RESOLVED");
    }

    @Test
    @DisplayName("AC8 通報者退会は未対応を終了し後続更新で復元しない")
    void reporterWithdrawalClosesOpenReport() throws Exception {
        String id = created(ACTOR, TARGET);
        users.requestWithdrawal(ACTOR, new RequestWithdrawalRequest(null));
        outcome(ADMIN, id, "RESOLVED").andExpect(status().isConflict());
        assertAnonymous(id, "WITHDRAWN");
    }

    @Test
    @DisplayName("AC3 USERとSOCIAL_PROFILEで指定が異なっても重複409")
    void userAndSocialProfileResolveToSameTarget() throws Exception {
        jdbc.update(
                "INSERT INTO user_social_profiles"
                        + " (user_id,handle,display_name,is_active,created_at,updated_at) VALUES"
                        + " (?,'cmp2235-target','試験対象',true,UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))",
                TARGET);
        try {
            created(ACTOR, TARGET);
            mvc.perform(
                            post(INTAKE)
                                    .header("Authorization", token(ACTOR))
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content(
                                            mapper.writeValueAsString(
                                                    Map.of(
                                                            "targetType",
                                                            "SOCIAL_PROFILE",
                                                            "targetKey",
                                                            "cmp2235-target",
                                                            "reason",
                                                            "HARASSMENT"))))
                    .andExpect(status().isConflict());
        } finally {
            jdbc.update("DELETE FROM user_social_profiles WHERE user_id=?", TARGET);
        }
    }

    @Test
    @DisplayName("AC4 受付書込失敗は枠を消費せず案件も残さない")
    void failedIntakeDoesNotConsumeQuota() throws Exception {
        jdbc.execute(
                "CREATE TRIGGER cmp2235_platform_intake_failure BEFORE INSERT ON person_reports FOR"
                        + " EACH ROW BEGIN IF NEW.reporter_user_id="
                        + ACTOR
                        + " AND NEW.scope_type='PLATFORM' THEN SIGNAL SQLSTATE '45000' SET"
                        + " MESSAGE_TEXT='試験の受付失敗'; END IF; END");
        try {
            submit(ACTOR, TARGET, null).andExpect(status().is5xxServerError());
        } finally {
            jdbc.execute("DROP TRIGGER cmp2235_platform_intake_failure");
        }
        assertThat(
                        jdbc.queryForObject(
                                "SELECT COUNT(*) FROM person_reports WHERE reporter_user_id=? AND"
                                        + " scope_type='PLATFORM'",
                                Integer.class,
                                ACTOR))
                .isZero();
        for (int i = 0; i < 5; i++) created(ACTOR, TARGET + i);
    }

    @Test
    @DisplayName("AC4 匿名化された受付を通報者の枠に含めない")
    void anonymizedIntakeDoesNotConsumeQuota() throws Exception {
        for (int i = 0; i < 4; i++) fixture(ACTOR, TARGET + i, "PLATFORM", 0);
        String id = fixture(ACTOR, TARGET + 4, "PLATFORM", 0);
        jdbc.update(
                "UPDATE person_reports SET"
                    + " reporter_user_id=NULL,target_user_id=NULL,reason=NULL,description=NULL,status='WITHDRAWN'"
                    + " WHERE id=UNHEX(REPLACE(?,'-',''))",
                id);
        created(ACTOR, TARGET + 5);
    }

    @Test
    @DisplayName("AC5 未認証の運営一覧・詳細・更新は401")
    void unauthenticatedInboxIsUnauthorized() throws Exception {
        String id = fixture(ACTOR, TARGET, "PLATFORM", 0);
        mvc.perform(get(INBOX)).andExpect(status().isUnauthorized());
        mvc.perform(get(INBOX + "/" + id)).andExpect(status().isUnauthorized());
        mvc.perform(
                        patch(INBOX + "/" + id + "/outcome")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"status\":\"RESOLVED\"}"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    @ExtendedScopeClosed
    @DisplayName("AC9 機能閉鎖時も公開プロフィールは200で運営受付・受信箱直指定はゲート403")
    void closureKeepsProfilePublicAndRejectsPlatformReportApis() throws Exception {
        String id = fixture(ACTOR, TARGET, "PLATFORM", 0);
        mvc.perform(get("/api/v1/public/users/" + TARGET)).andExpect(status().isOk());
        submit(ACTOR, TARGET + 1, null)
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("FEATURE_GATE_001"));
        mvc.perform(get(INBOX).header("Authorization", token(ADMIN)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("FEATURE_GATE_001"));
        mvc.perform(get(INBOX + "/" + id).header("Authorization", token(ADMIN)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("FEATURE_GATE_001"));
        outcome(ADMIN, id, "RESOLVED")
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("FEATURE_GATE_001"));
        assertThat(
                        jdbc.queryForObject(
                                "SELECT COUNT(*) FROM person_reports WHERE reporter_user_id=? AND"
                                        + " scope_type='PLATFORM'",
                                Integer.class,
                                ACTOR))
                .isEqualTo(1);
        assertThat(
                        jdbc.queryForObject(
                                "SELECT COUNT(*) FROM person_report_history WHERE"
                                        + " report_id=UNHEX(REPLACE(?,'-',''))",
                                Integer.class,
                                id))
                .isZero();
    }

    @ParameterizedTest
    @ValueSource(longs = {ACTOR, TARGET})
    @DisplayName("AC7 対応PATCH先行は当事者退会が案件ロックを待ち結果を保持して匿名化")
    void platformOutcomeBeforeParticipantWithdrawal(long withdrawingUser) throws Exception {
        String id = fixture(ACTOR, TARGET, "PLATFORM", 0);
        // PATCHが案件・履歴を書いた後、commit直前に専用利用者の行で待機させる。
        jdbc.execute(
                "CREATE TRIGGER cmp2235_platform_outcome_gate AFTER UPDATE ON person_reports "
                        + "FOR EACH ROW BEGIN DECLARE gate_id BIGINT; IF NEW.id=UNHEX('"
                        + id.replace("-", "")
                        + "') AND NEW.status='RESOLVED' THEN "
                        + "SELECT id INTO gate_id FROM users WHERE id="
                        + OTHER
                        + " FOR UPDATE; END IF; END");
        try (var pool = Executors.newFixedThreadPool(2)) {
            try (var gate = dataSource.getConnection()) {
                gate.setAutoCommit(false);
                try {
                    long gateConnection;
                    try (var statement = gate.createStatement()) {
                        try (var rows = statement.executeQuery("SELECT CONNECTION_ID()")) {
                            rows.next();
                            gateConnection = rows.getLong(1);
                        }
                        try (var rows =
                                statement.executeQuery(
                                        "SELECT id FROM users WHERE id=" + OTHER + " FOR UPDATE")) {
                            assertThat(rows.next()).isTrue();
                        }
                    }
                    var patch =
                            pool.submit(
                                    () ->
                                            outcome(ADMIN, id, "RESOLVED")
                                                    .andExpect(status().isOk())
                                                    .andReturn()
                                                    .getResponse()
                                                    .getStatus());
                    long patchConnection = awaitWaitingConnection(gateConnection, "users");
                    var withdrawal =
                            pool.submit(
                                    () ->
                                            users.requestWithdrawal(
                                                    withdrawingUser,
                                                    new RequestWithdrawalRequest(null)));
                    awaitWaitingConnection(
                            patchConnection, "person_reports", "person_report_history");
                    gate.commit();
                    assertThat(patch.get(30, TimeUnit.SECONDS)).isEqualTo(200);
                    withdrawal.get(30, TimeUnit.SECONDS);
                } finally {
                    gate.rollback();
                }
            }
        } finally {
            jdbc.execute("DROP TRIGGER cmp2235_platform_outcome_gate");
        }
        assertAnonymousOutcomeHistory(id, "RESOLVED");
    }

    @ParameterizedTest
    @ValueSource(longs = {ACTOR, TARGET})
    @DisplayName("AC7 当事者退会先行は対応PATCHが案件ロックを待ち409で消去情報を復元しない")
    void participantWithdrawalBeforePlatformOutcome(long withdrawingUser) throws Exception {
        String id = fixture(ACTOR, TARGET, "PLATFORM", 0);
        var holding = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var connection = new AtomicLong();
        try (var pool = Executors.newFixedThreadPool(2)) {
            var withdrawal =
                    pool.submit(
                            () ->
                                    new TransactionTemplate(tm)
                                            .executeWithoutResult(
                                                    tx -> {
                                                        users.requestWithdrawal(
                                                                withdrawingUser,
                                                                new RequestWithdrawalRequest(null));
                                                        connection.set(
                                                                jdbc.queryForObject(
                                                                        "SELECT CONNECTION_ID()",
                                                                        Long.class));
                                                        holding.countDown();
                                                        awaitRelease(release);
                                                    }));
            try {
                assertThat(holding.await(30, TimeUnit.SECONDS)).isTrue();
                var patch =
                        pool.submit(
                                () ->
                                        outcome(ADMIN, id, "RESOLVED")
                                                .andExpect(status().isConflict())
                                                .andReturn()
                                                .getResponse()
                                                .getStatus());
                awaitWaitingConnection(connection.get(), "person_reports");
                release.countDown();
                withdrawal.get(30, TimeUnit.SECONDS);
                assertThat(patch.get(30, TimeUnit.SECONDS)).isEqualTo(409);
            } finally {
                release.countDown();
            }
        }
        assertAnonymousOutcomeHistory(id, "WITHDRAWN");
    }

    private static void awaitRelease(CountDownLatch release) {
        try {
            if (!release.await(60, TimeUnit.SECONDS)) throw new AssertionError("release timeout");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    /** 保持側接続の専用gate行、共有案件、同案件の履歴への待機辺を照合する。 退会のactor検索・OR条件検索は二次索引でも待機するため、物理索引名では絞らない。 */
    // THREAD_ID経由ではトリガーを含む履歴待機が自己辺に見えたため、既存の
    // ConcurrentOnEventと同様にENGINE_TRANSACTION_IDから実TX所有接続へ結ぶ。
    private long awaitWaitingConnection(long blockingConnection, String... tables) {
        var parameters = new ArrayList<Object>();
        parameters.add(blockingConnection);
        parameters.addAll(List.of(tables));
        String tableSlots = String.join(",", java.util.Collections.nCopies(tables.length, "?"));
        var waitingConnection = new AtomicLong();
        try {
            await().atMost(Duration.ofSeconds(30))
                    .until(
                            () -> {
                                var connections =
                                        jdbc.queryForList(
                                                """
SELECT requesting.trx_mysql_thread_id
FROM performance_schema.data_lock_waits w
JOIN information_schema.INNODB_TRX blocking ON blocking.trx_id=w.BLOCKING_ENGINE_TRANSACTION_ID
JOIN information_schema.INNODB_TRX requesting ON requesting.trx_id=w.REQUESTING_ENGINE_TRANSACTION_ID
JOIN performance_schema.data_locks b
  ON b.ENGINE=w.ENGINE AND b.ENGINE_LOCK_ID=w.BLOCKING_ENGINE_LOCK_ID
WHERE blocking.trx_mysql_thread_id=? AND b.OBJECT_SCHEMA=DATABASE()
  AND b.OBJECT_NAME IN (%s) AND b.LOCK_TYPE='RECORD'
  AND requesting.trx_state='LOCK WAIT'
  AND blocking.trx_id<>requesting.trx_id
"""
                                                        .formatted(tableSlots),
                                                Long.class,
                                                parameters.toArray());
                                if (connections.isEmpty()) return false;
                                waitingConnection.set(connections.get(0));
                                return true;
                            });
        } catch (org.awaitility.core.ConditionTimeoutException failure) {
            // SQL本文・行値を採らず、未成立時の実際の待機先だけを記録する。
            var waits =
                    jdbc.queryForList(
                            """
SELECT blocking.trx_mysql_thread_id AS blocking_connection,
       requesting.trx_mysql_thread_id AS waiting_connection,
       w.BLOCKING_ENGINE_TRANSACTION_ID AS blocking_tx,
       w.REQUESTING_ENGINE_TRANSACTION_ID AS waiting_tx,
       w.BLOCKING_THREAD_ID AS blocking_event_thread,
       w.REQUESTING_THREAD_ID AS waiting_event_thread,
       b.OBJECT_NAME AS table_name, b.INDEX_NAME AS index_name,
       b.LOCK_TYPE AS lock_type, b.LOCK_MODE AS lock_mode
FROM performance_schema.data_lock_waits w
JOIN information_schema.INNODB_TRX blocking ON blocking.trx_id=w.BLOCKING_ENGINE_TRANSACTION_ID
JOIN information_schema.INNODB_TRX requesting ON requesting.trx_id=w.REQUESTING_ENGINE_TRANSACTION_ID
JOIN performance_schema.data_locks b
  ON b.ENGINE=w.ENGINE AND b.ENGINE_LOCK_ID=w.BLOCKING_ENGINE_LOCK_ID
WHERE b.OBJECT_SCHEMA=DATABASE()
""");
            throw new AssertionError(
                    "Expected record wait on connection "
                            + blockingConnection
                            + " in "
                            + List.of(tables)
                            + "; observed wait edges="
                            + waits,
                    failure);
        }
        return waitingConnection.get();
    }

    private void assertAnonymousOutcomeHistory(String id, String state) {
        assertAnonymous(id, state);
        var history =
                jdbc.queryForList(
                        "SELECT action,actor_user_id FROM person_report_history "
                                + "WHERE report_id=UNHEX(REPLACE(?,'-',''))",
                        id);
        assertThat(history).hasSize(1);
        assertThat(history.get(0).get("action")).isEqualTo(state);
        assertThat(history.get(0).get("actor_user_id"))
                .isEqualTo("RESOLVED".equals(state) ? ADMIN : null);
        var reviewedAt =
                jdbc.queryForMap(
                                "SELECT reviewed_at FROM person_reports WHERE"
                                        + " id=UNHEX(REPLACE(?,'-',''))",
                                id)
                        .get("reviewed_at");
        if ("RESOLVED".equals(state)) assertThat(reviewedAt).isNotNull();
        else assertThat(reviewedAt).isNull();
    }

    private void assertAnonymous(String id, String state) {
        var row =
                jdbc.queryForMap(
                        "SELECT reporter_user_id,target_user_id,reason,description,status FROM"
                                + " person_reports WHERE id=UNHEX(REPLACE(?,'-',''))",
                        id);
        for (String field : List.of("reporter_user_id", "target_user_id", "reason", "description"))
            assertThat(row.get(field)).isNull();
        assertThat(row.get("status")).isEqualTo(state);
    }
}
