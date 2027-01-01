package com.mannschaft.app.skill;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.common.ScopeConcealingAccessGate;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.skill.entity.MemberSkillEntity;
import com.mannschaft.app.skill.repository.MemberSkillRepository;
import com.mannschaft.app.skill.service.MemberSkillFacade;
import com.mannschaft.app.team.service.TeamService;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.ScopeLifecycleRaceTestSupport;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.aopalliance.intercept.MethodInterceptor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.context.transaction.TestTransaction;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.test.context.transaction.AfterTransaction;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 認可根治戦役 Wave 3 バッチB11 — skill（メンバースキル・資格管理）ドメイン
 * scope 突合 API 契約テスト（試練 / red 先行）。
 *
 * <p>正本: {@code MemberSkillService} の getSkill/updateSkill/deleteSkill/verifySkill が
 * 「本人 or ADMIN」しか見ておらず、資格（{@code member_skills}）の所属スコープ
 * （scopeType/scopeId）が path の teamId と一致するかを突合していなかった。そのため
 * teamB の ADMIN が {@code teams/{teamB}/skills/{teamAのskillId}} を叩くと、
 * {@code isAdmin(userRole)} が teamB 内では true になり、他チームの資格を
 * 閲覧・更新・削除・承認できてしまう BOLA（Broken Object Level Authorization）が成立していた。</p>
 *
 * <p>金型: {@code PaymentScopeContractIT}（{@code @AutoConfigureMockMvc(addFilters=false)} +
 * 実 MySQL + 手動 SecurityContext + {@code MembershipTestHelper}）。</p>
 *
 * <p><b>象限</b>: 非権限（同一チーム内で本人でも ADMIN でもない）/ 越境 BOLA（別チーム ADMIN が
 * 他チームの skillId を path teamId 配下と偽って叩く）/ 正当（本人 or 同チーム ADMIN）。</p>
 *
 * <p>CMP-261010-2226 で「非権限」の期待を 404（SKILL_003）から 403（COMMON_002）へ改めた。
 * 同一チームの所属者には資格の存在が既知のため秘匿の対象外であり、越境（非メンバー）だけを
 * 不在と完全一致させる（{@code docs/security/01_authorization_baseline.md} §3.3.2）。
 * 非メンバー・SYSTEM_ADMIN・親チーム削除・証明書・登録カテゴリの契約は
 * {@code MemberSkillAccessConcealmentContractIT} が受け持つ。</p>
 */
@AutoConfigureMockMvc(addFilters = false)
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("skill（メンバースキル）ドメイン scope突合 認可契約テスト（試練・Wave3-B11）")
class MemberSkillScopeContractIT extends AbstractMySqlIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private MemberSkillRepository memberSkillRepository;

    @Autowired
    private MemberSkillFacade memberSkillFacade;

    @Autowired
    private TeamService teamService;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @PersistenceContext
    private EntityManager em;

    private Long teamAId;
    private Long teamBId;

    private Long adminTeamAId;  // TEAM A の ADMIN（正当）
    private Long adminTeamBId;  // TEAM B の ADMIN（別 scope の越境攻撃者）
    private Long memberTeamAId; // TEAM A の非 ADMIN メンバー（資格の所有者本人）
    private Long otherMemberTeamAId; // TEAM A の非 ADMIN メンバー（本人でも ADMIN でもない第三者）

    private Long skillTeamAId; // TEAM A 配下・memberTeamAId 所有の資格（PENDING_REVIEW）
    private Long skillVersion;

    @BeforeEach
    void setUp() {
        teamAId = insertTeam("SKILLAUTHZ チームA");
        teamBId = insertTeam("SKILLAUTHZ チームB");

        adminTeamAId = insertUser("skillauthz-admin-team-a@example.com");
        adminTeamBId = insertUser("skillauthz-admin-team-b@example.com");
        memberTeamAId = insertUser("skillauthz-member-team-a@example.com");
        otherMemberTeamAId = insertUser("skillauthz-other-member-team-a@example.com");

        // checkAdminOrAbove（user_roles）と checkMembership/getRoleName（memberships）は別系統のため
        // ADMIN ユーザーにも memberships 行を張る（EquipmentScopeContractIT 踏襲）。
        MembershipTestHelper.insertMembership(em, adminTeamAId, ScopeType.TEAM, teamAId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, adminTeamAId, "ADMIN", teamAId, null);
        MembershipTestHelper.insertMembership(em, adminTeamBId, ScopeType.TEAM, teamBId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, adminTeamBId, "ADMIN", teamBId, null);
        MembershipTestHelper.insertMembership(em, memberTeamAId, ScopeType.TEAM, teamAId, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, otherMemberTeamAId, ScopeType.TEAM, teamAId, RoleKind.MEMBER);

        MemberSkillEntity skillTeamA = memberSkillRepository.save(MemberSkillEntity.builder()
                .userId(memberTeamAId)
                .scopeType("TEAM")
                .scopeId(teamAId)
                .name("SKILLAUTHZ 普通救命講習")
                .status(SkillStatus.PENDING_REVIEW)
                .build());
        skillTeamAId = skillTeamA.getId();
        skillVersion = skillTeamA.getVersion();

        em.flush();
        em.clear();
    }

    // ═════════════════════════════════════════════════════════════════════
    // 1. GET /teams/{teamId}/skills/{id}（詳細取得）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("1. GET /teams/{teamId}/skills/{id}（詳細取得）")
    class GetSkill extends CommittedParentCleanup {

        @Test
        @DisplayName("非権限: 同一チームの本人でもADMINでもない第三者は403（COMMON_002・所属者には存在が既知のため秘匿しない）")
        void 非権限は403() throws Exception {
            setAuth(otherMemberTeamAId);
            mockMvc.perform(get("/api/v1/teams/{teamId}/skills/{id}", teamAId, skillTeamAId))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.error.code").value("COMMON_002"));
        }

        @Test
        @DisplayName("越境BOLA: teamBのADMINがteamAの資格IDをteamB配下と偽って叩くと404（scope不一致で存在秘匿）")
        void 越境BOLAは404() throws Exception {
            setAuth(adminTeamBId);
            mockMvc.perform(get("/api/v1/teams/{teamId}/skills/{id}", teamBId, skillTeamAId))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code").value("SKILL_002"));
        }

        @Test
        @DisplayName("正当: 本人は200")
        void 本人は200() throws Exception {
            setAuth(memberTeamAId);
            mockMvc.perform(get("/api/v1/teams/{teamId}/skills/{id}", teamAId, skillTeamAId))
                    .andExpect(status().isOk());
        }

        @Test
        @DisplayName("正当: 同チームADMINは200")
        void 同チームADMINは200() throws Exception {
            setAuth(adminTeamAId);
            mockMvc.perform(get("/api/v1/teams/{teamId}/skills/{id}", teamAId, skillTeamAId))
                    .andExpect(status().isOk());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 2. PUT /teams/{teamId}/skills/{id}（更新）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("2. PUT /teams/{teamId}/skills/{id}（更新）")
    class UpdateSkill extends CommittedParentCleanup {

        @Test
        @DisplayName("非権限: 同一チームの第三者は403（COMMON_002）")
        void 非権限は403() throws Exception {
            setAuth(otherMemberTeamAId);
            mockMvc.perform(put("/api/v1/teams/{teamId}/skills/{id}", teamAId, skillTeamAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(updateBody())))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.error.code").value("COMMON_002"));
        }

        @Test
        @DisplayName("越境BOLA: teamBのADMINは404（scope不一致で存在秘匿・他チーム資格の改変を阻止）")
        void 越境BOLAは404() throws Exception {
            setAuth(adminTeamBId);
            mockMvc.perform(put("/api/v1/teams/{teamId}/skills/{id}", teamBId, skillTeamAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(updateBody())))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code").value("SKILL_002"));
        }

        @Test
        @DisplayName("正当: 本人は200")
        void 本人は200() throws Exception {
            setAuth(memberTeamAId);
            mockMvc.perform(put("/api/v1/teams/{teamId}/skills/{id}", teamAId, skillTeamAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(updateBody())))
                    .andExpect(status().isOk());
        }

        private Map<String, Object> updateBody() {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("name", "SKILLAUTHZ 更新後資格名");
            body.put("version", skillVersion);
            return body;
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 3. DELETE /teams/{teamId}/skills/{id}（論理削除）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("3. DELETE /teams/{teamId}/skills/{id}（論理削除）")
    class DeleteSkill extends CommittedParentCleanup {

        @Test
        @DisplayName("非権限: 同一チームの第三者は403（COMMON_002）")
        void 非権限は403() throws Exception {
            setAuth(otherMemberTeamAId);
            mockMvc.perform(delete("/api/v1/teams/{teamId}/skills/{id}", teamAId, skillTeamAId))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.error.code").value("COMMON_002"));
        }

        @Test
        @DisplayName("越境BOLA: teamBのADMINは404（scope不一致で存在秘匿・他チーム資格の削除を阻止）")
        void 越境BOLAは404() throws Exception {
            setAuth(adminTeamBId);
            mockMvc.perform(delete("/api/v1/teams/{teamId}/skills/{id}", teamBId, skillTeamAId))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code").value("SKILL_002"));
        }

        @Test
        @DisplayName("正当: 同チームADMINは204")
        void 同チームADMINは204() throws Exception {
            setAuth(adminTeamAId);
            mockMvc.perform(delete("/api/v1/teams/{teamId}/skills/{id}", teamAId, skillTeamAId))
                    .andExpect(status().isNoContent());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 4. PATCH /teams/{teamId}/skills/{id}/verify（承認・ADMINのみ）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("4. PATCH /teams/{teamId}/skills/{id}/verify（承認）")
    class VerifySkill extends CommittedParentCleanup {

        @Test
        @DisplayName("非ADMIN: 本人であってもADMINでなければ403（COMMON_002・Controller入口ガード）")
        void 非ADMINは403() throws Exception {
            setAuth(memberTeamAId);
            mockMvc.perform(patch("/api/v1/teams/{teamId}/skills/{id}/verify", teamAId, skillTeamAId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("越境BOLA: teamBのADMINは自チームADMINチェックは通るがscope不一致で404（他チーム資格の承認を阻止・存在秘匿）")
        void 越境BOLAは404() throws Exception {
            setAuth(adminTeamBId);
            mockMvc.perform(patch("/api/v1/teams/{teamId}/skills/{id}/verify", teamBId, skillTeamAId))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code").value("SKILL_002"));
        }

        @Test
        @DisplayName("正当: 同チームADMINは200")
        void 同チームADMINは200() throws Exception {
            setAuth(adminTeamAId);
            mockMvc.perform(patch("/api/v1/teams/{teamId}/skills/{id}/verify", teamAId, skillTeamAId))
                    .andExpect(status().isOk());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 5. 不在と越境が同一応答であることの検証（存在オラクル是正の本丸）
    // ═════════════════════════════════════════════════════════════════════
    //
    // 個別に「どちらも404」と決め打ちで書くのではなく、実在しないIDへのアクセスと
    // 他スコープに実在するIDへのアクセスの2つの応答ステータスを両方取得し、その場で
    // 一致することを検証する。片方だけ実装変更が漏れて割れた場合、この一致検証が壊れる。

    @Nested
    @DisplayName("5. 不在と越境が同一応答であること（存在オラクル是正の検証）")
    class NotFoundAndCrossScopeRespondIdentically extends CommittedParentCleanup {

        private static final Long NON_EXISTENT_SKILL_ID = 999_999_999L;

        /**
         * 不在応答の絶対値（status|error.code）。CMP-261010-2226 で比較を code・message まで拡張した。
         * message の絶対値（ロケール依存）は Accept-Language を固定する
         * {@code MemberSkillAccessConcealmentContractIT} が受け持ち、ここでは不在との完全一致で担保する。
         */
        private static final String CONCEALED_PREFIX = "404|SKILL_002|";

        @Test
        @DisplayName("GetSkill: 不在IDと越境IDの応答（status・error.code・error.message）が一致する")
        void getSkillは不在と越境で同一ステータス() throws Exception {
            setAuth(adminTeamAId);
            String notFoundStatus = statusCodeMessage(mockMvc.perform(
                            get("/api/v1/teams/{teamId}/skills/{id}", teamAId, NON_EXISTENT_SKILL_ID))
                    .andReturn().getResponse());

            setAuth(adminTeamBId);
            String crossScopeStatus = statusCodeMessage(mockMvc.perform(
                            get("/api/v1/teams/{teamId}/skills/{id}", teamBId, skillTeamAId))
                    .andReturn().getResponse());

            org.assertj.core.api.Assertions.assertThat(notFoundStatus).startsWith(CONCEALED_PREFIX);
            org.assertj.core.api.Assertions.assertThat(crossScopeStatus).isEqualTo(notFoundStatus);
        }

        @Test
        @DisplayName("UpdateSkill: 不在IDと越境IDの応答（status・error.code・error.message）が一致する")
        void updateSkillは不在と越境で同一ステータス() throws Exception {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("name", "SKILLAUTHZ 更新後資格名");
            body.put("version", skillVersion);

            setAuth(adminTeamAId);
            String notFoundStatus = statusCodeMessage(mockMvc.perform(put("/api/v1/teams/{teamId}/skills/{id}", teamAId, NON_EXISTENT_SKILL_ID)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(body)))
                    .andReturn().getResponse());

            setAuth(adminTeamBId);
            String crossScopeStatus = statusCodeMessage(mockMvc.perform(put("/api/v1/teams/{teamId}/skills/{id}", teamBId, skillTeamAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(body)))
                    .andReturn().getResponse());

            org.assertj.core.api.Assertions.assertThat(notFoundStatus).startsWith(CONCEALED_PREFIX);
            org.assertj.core.api.Assertions.assertThat(crossScopeStatus).isEqualTo(notFoundStatus);
        }

        @Test
        @DisplayName("DeleteSkill: 不在IDと越境IDの応答（status・error.code・error.message）が一致する")
        void deleteSkillは不在と越境で同一ステータス() throws Exception {
            setAuth(adminTeamAId);
            String notFoundStatus = statusCodeMessage(mockMvc.perform(
                            delete("/api/v1/teams/{teamId}/skills/{id}", teamAId, NON_EXISTENT_SKILL_ID))
                    .andReturn().getResponse());

            setAuth(adminTeamBId);
            String crossScopeStatus = statusCodeMessage(mockMvc.perform(
                            delete("/api/v1/teams/{teamId}/skills/{id}", teamBId, skillTeamAId))
                    .andReturn().getResponse());

            org.assertj.core.api.Assertions.assertThat(notFoundStatus).startsWith(CONCEALED_PREFIX);
            org.assertj.core.api.Assertions.assertThat(crossScopeStatus).isEqualTo(notFoundStatus);
        }

        @Test
        @DisplayName("VerifySkill: 不在IDと越境IDの応答（status・error.code・error.message）が一致する")
        void verifySkillは不在と越境で同一ステータス() throws Exception {
            setAuth(adminTeamAId);
            String notFoundStatus = statusCodeMessage(mockMvc.perform(
                            patch("/api/v1/teams/{teamId}/skills/{id}/verify", teamAId, NON_EXISTENT_SKILL_ID))
                    .andReturn().getResponse());

            setAuth(adminTeamBId);
            String crossScopeStatus = statusCodeMessage(mockMvc.perform(
                            patch("/api/v1/teams/{teamId}/skills/{id}/verify", teamBId, skillTeamAId))
                    .andReturn().getResponse());

            org.assertj.core.api.Assertions.assertThat(notFoundStatus).startsWith(CONCEALED_PREFIX);
            org.assertj.core.api.Assertions.assertThat(crossScopeStatus).isEqualTo(notFoundStatus);
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // ヘルパー
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("CMP-261004-1821: 実認可後に親チーム削除がcommitした資格更新は404でDB不変")
    void 認可後に親削除が確定した更新は保存しない() throws Exception {
        Object[] before = (Object[]) em.createNativeQuery(
                        "SELECT name, version, updated_at FROM member_skills WHERE id = :id")
                .setParameter("id", skillTeamAId).getSingleResult();
        TestTransaction.flagForCommit();
        TestTransaction.end();

        // contextを増やすSpyBeanは使わず、このFacadeの実認可呼出しだけに割込みを設ける。
        MemberSkillFacade target = AopTestUtils.getUltimateTargetObject(memberSkillFacade);
        ScopeConcealingAccessGate originalGate = (ScopeConcealingAccessGate)
                ReflectionTestUtils.getField(target, "accessGate");
        AtomicBoolean intercepted = new AtomicBoolean();
        AtomicBoolean deletionCommitted = new AtomicBoolean();
        ProxyFactory interception = new ProxyFactory(originalGate);
        interception.setProxyTargetClass(true);
        interception.addAdvice((MethodInterceptor) invocation -> {
            Object result = invocation.proceed();
            Object[] args = invocation.getArguments();
            if (invocation.getMethod().getName().equals("requireOwnerOrAdminOrConceal")
                    && memberTeamAId.equals(args[0]) && teamAId.equals(args[1])
                    && intercepted.compareAndSet(false, true)) {
                assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
                // 戻り値や認可結果は差し替えず、実サービスの独立TXで削除を確定させる。
                teamService.deleteTeam(teamAId, adminTeamAId);
                deletionCommitted.set(true);
            }
            return result;
        });
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        try {
            ReflectionTestUtils.setField(target, "accessGate", interception.getProxy());
            setAuth(memberTeamAId);
            var response = mockMvc.perform(put("/api/v1/teams/{teamId}/skills/{id}", teamAId, skillTeamAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(Map.of(
                                    "name", "削除後には保存しない資格名", "version", skillVersion))))
                    .andReturn().getResponse();
            Object[] after = tx.execute(status -> (Object[]) em.createNativeQuery(
                            "SELECT name, version, updated_at FROM member_skills WHERE id = :id")
                    .setParameter("id", skillTeamAId).getSingleResult());
            Number deleted = tx.execute(status -> (Number) em.createNativeQuery(
                            "SELECT COUNT(*) FROM teams WHERE id = :id AND deleted_at IS NOT NULL")
                    .setParameter("id", teamAId).getSingleResult());
            Number generation = tx.execute(status -> (Number) em.createNativeQuery(
                            "SELECT generation FROM scope_lifecycle_locks WHERE scope_kind = 'TEAM' AND scope_id = :id")
                    .setParameter("id", teamAId).getSingleResult());
            assertAll(
                    () -> assertThat(intercepted).isTrue(),
                    () -> assertThat(deletionCommitted).isTrue(),
                    () -> assertThat(deleted.longValue()).isEqualTo(1L),
                    () -> assertThat(generation.longValue()).isEqualTo(1L),
                    () -> assertThat(response.getStatus()).isEqualTo(404),
                    () -> assertThat(objectMapper.readTree(response.getContentAsString(
                                    java.nio.charset.StandardCharsets.UTF_8)).path("error").path("code").asText())
                            .isEqualTo("SKILL_002"),
                    () -> assertThat(after).containsExactly(before));
        } finally {
            ReflectionTestUtils.setField(target, "accessGate", originalGate);
            SecurityContextHolder.clearContext();
            cleanupCommittedRaceFixtures(deletionCommitted.get());
        }
    }

    @Test
    @DisplayName("CMP-261004-1821: 資格更新の保存先行では実親削除が業務commitまで共通行で待つ")
    void scopeLifecycle_資格更新先行は親削除を待たせる() throws Exception {
        TestTransaction.flagForCommit();
        TestTransaction.end();
        AtomicBoolean deletionCommitted = new AtomicBoolean();
        var executor = Executors.newFixedThreadPool(2);
        try {
            ScopeLifecycleRaceTestSupport.businessBeforeDeletion(executor, transactionManager, em,
                    sql -> sql.startsWith("update member_skills "), () -> {
                        try {
                            setAuth(memberTeamAId);
                            return mockMvc.perform(put("/api/v1/teams/{teamId}/skills/{id}", teamAId, skillTeamAId)
                                            .contentType(MediaType.APPLICATION_JSON)
                                            .content(objectMapper.writeValueAsString(Map.of(
                                                    "name", "保存先行の資格更新", "version", skillVersion))))
                                    .andExpect(status().isOk()).andReturn();
                        } catch (Exception failure) {
                            throw new IllegalStateException(failure);
                        } finally {
                            SecurityContextHolder.clearContext();
                        }
                    }, () -> {
                        teamService.deleteTeam(teamAId, adminTeamAId);
                        deletionCommitted.set(true);
                    });
            TransactionTemplate tx = new TransactionTemplate(transactionManager);
            Object[] row = tx.execute(status -> (Object[]) em.createNativeQuery(
                            "SELECT name, version FROM member_skills WHERE id = :id")
                    .setParameter("id", skillTeamAId).getSingleResult());
            assertThat(row[0]).isEqualTo("保存先行の資格更新");
            assertThat(((Number) row[1]).longValue()).isEqualTo(skillVersion + 1);
            assertThat(deletionCommitted).isTrue();
        } finally {
            executor.shutdownNow();
            try {
                assertThat(executor.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
            } finally {
                cleanupCommittedRaceFixtures(deletionCommitted.get());
            }
        }
    }

    private void cleanupCommittedRaceFixtures(boolean deletionCommitted) {
        SecurityContextHolder.clearContext();
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        try {
            if (deletionCommitted) {
                // 実削除の非同期監査が所有fixtureのcleanup後に書き戻されないよう、確定を待つ。
                await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> {
                    Long audits = tx.execute(status -> ((Number) em.createNativeQuery(
                                    "SELECT COUNT(*) FROM audit_logs "
                                            + "WHERE team_id = :team AND event_type = 'TEAM_DELETED'")
                            .setParameter("team", teamAId).getSingleResult()).longValue());
                    assertThat(audits).isPositive();
                });
            }
        } finally {
            // この試験でcommitした親2件・利用者4件とその従属行だけを消す。
            tx.executeWithoutResult(status -> {
                List<Long> teams = List.of(teamAId, teamBId);
                em.createNativeQuery("DELETE FROM member_skills WHERE id = :id")
                        .setParameter("id", skillTeamAId).executeUpdate();
                em.createNativeQuery("DELETE FROM audit_logs WHERE team_id IN (:ids)")
                        .setParameter("ids", teams).executeUpdate();
                em.createNativeQuery("DELETE FROM user_roles WHERE team_id IN (:ids)")
                        .setParameter("ids", teams).executeUpdate();
                em.createNativeQuery("DELETE FROM memberships WHERE scope_type = 'TEAM' AND scope_id IN (:ids)")
                        .setParameter("ids", teams).executeUpdate();
                em.createNativeQuery("DELETE FROM users WHERE id IN (:ids)")
                        .setParameter("ids", List.of(adminTeamAId, adminTeamBId,
                                memberTeamAId, otherMemberTeamAId)).executeUpdate();
            });
        }
    }

    /** 応答を「status|error.code|error.message」へ畳む（存在オラクルは status だけでなく本文でも割れるため）。 */
    private String statusCodeMessage(org.springframework.mock.web.MockHttpServletResponse response) throws Exception {
        com.fasterxml.jackson.databind.JsonNode error = objectMapper
                .readTree(response.getContentAsString(java.nio.charset.StandardCharsets.UTF_8)).path("error");
        return response.getStatus() + "|" + error.path("code").asText() + "|" + error.path("message").asText();
    }

    private void setAuth(Long userId) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(userId.toString(), null, List.of()));
    }

    private Long insertUser(String email) {
        var emailColumns = MembershipTestHelper.userEmailColumns(em, email);
        em.createNativeQuery(
                        "INSERT INTO users ("
                                + "email_ciphertext, email_lookup, last_name, first_name, display_name, status, "
                                + "is_searchable, handle_searchable, contact_approval_required, "
                                + "online_visibility, dm_receive_from, encryption_key_version, "
                                + "locale, timezone, reporting_restricted, follow_list_visibility, "
                                + "care_notification_enabled, offline_only, "
                                + "created_at, updated_at) "
                                + "VALUES (:email, :emailLookup, 'SKILLAUTHZ', 'テスト', 'SKILLAUTHZ テスト', 'ACTIVE', "
                                + "1, 1, 1, "
                                + "'NOBODY', 'ANYONE', 1, "
                                + "'ja', 'Asia/Tokyo', 0, 'PUBLIC', "
                                + "1, 0, "
                                + "NOW(), NOW())")
                .setParameter("email", emailColumns.ciphertext())
                .setParameter("emailLookup", emailColumns.lookup())
                .executeUpdate();
        return MembershipTestHelper.findUserIdByEmail(em, email);
    }

    /** 所有側のPRIMARY独立照会から見える親だけをcommitし、資格・利用者は従来どおりrollbackする。 */
    private Long insertTeam(String name) {
        return fixtureTransaction().execute(status -> insertCommittedTeam(name));
    }

    private TransactionTemplate fixtureTransaction() {
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        return tx;
    }

    // Spring は @Nested の判定で、外側の @AfterTransaction を自動継承しない。
    abstract class CommittedParentCleanup {
        @AfterTransaction
        void cleanupAfterNestedTest() {
            cleanupCommittedParents();
        }
    }

    @AfterTransaction
    void cleanupCommittedParents() {
        SecurityContextHolder.clearContext();
        List<Long> teams = java.util.stream.Stream.of(teamAId, teamBId)
                .filter(java.util.Objects::nonNull).toList();
        if (!teams.isEmpty()) {
            fixtureTransaction().executeWithoutResult(status -> {
                em.createNativeQuery("DELETE FROM scope_lifecycle_locks WHERE scope_kind = 'TEAM' AND scope_id IN (:ids)")
                        .setParameter("ids", teams).executeUpdate();
                em.createNativeQuery("DELETE FROM teams WHERE id IN (:ids)")
                        .setParameter("ids", teams).executeUpdate();
            });
        }
    }

    private Long insertCommittedTeam(String label) {
        String name = label + "-" + java.util.UUID.randomUUID();
        em.createNativeQuery(
                        "INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, "
                                + "created_at, updated_at) "
                                + "VALUES (:name, 'PUBLIC', 1, 0, 0, "
                                + "CONCAT('s-', LEFT(REPLACE(UUID(),'-',''),8)), NOW(), NOW())")
                .setParameter("name", name)
                .executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM teams WHERE name = :name")
                .setParameter("name", name)
                .getSingleResult()).longValue();
    }
}
