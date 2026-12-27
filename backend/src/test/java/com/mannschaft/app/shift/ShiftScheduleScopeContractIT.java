package com.mannschaft.app.shift;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.admin.repository.FeatureFlagRepository;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.shift.entity.ShiftScheduleEntity;
import com.mannschaft.app.shift.repository.ShiftScheduleRepository;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.FeatureFlagTestSupport;
import com.mannschaft.app.support.test.MembershipTestHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.cache.CacheManager;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.test.context.transaction.AfterTransaction;
import org.springframework.test.context.transaction.BeforeTransaction;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 認可根治戦役 Wave3-B6 — shift ドメイン（{@code ShiftScheduleController}/{@code ShiftScheduleService}）
 * 書込API契約テスト（試練 / red 先行）。
 *
 * <p>正本: {@code .claude/campaigns/2026-07-10-authz-idor-audit.md} Wave3-B6 節。
 * createSchedule / updateSchedule / deleteSchedule / transitionStatus(PUBLISH等) / duplicateSchedule
 * が全て認可ゼロだった欠陥を是正する（{@code ShiftScheduleService} 実装参照）。</p>
 *
 * <p>金型: {@code TimetableScopeContractIT}（{@code @AutoConfigureMockMvc(addFilters=false)} +
 * 実 MySQL + 手動 SecurityContext + {@code MembershipTestHelper}）。
 * {@code ShiftScheduleController} は path に teamId を持たず、create は
 * {@code @RequestParam Long teamId}、update/delete/transition/duplicate は scheduleId のみで
 * 操作するため、「別 scope ADMIN が scheduleId を直接指定して越境する」BOLA を重点的に検証する。</p>
 *
 * <p><b>象限</b>: 非ADMINメンバー（teamAの一般メンバー）/ 別scope ADMIN（BOLA: teamBのADMINが
 * teamAのシフトへアクセス）/ 正当ADMIN（teamAのADMIN）。</p>
 *
 * <p><b>参照系（一覧 / 詳細）の認可契約:</b> 粒度は「当該チームのメンバー、ただし SUPPORTER は不可」で、
 * {@code ShiftSlotService#checkScheduleReadAccess}（#2384）・{@code ShiftPdfService} と同一方針。
 * <b>一般メンバーが自チームのシフト表を読めること</b>（日常利用の正常系）を明示的に固定しており、
 * 認可を締めすぎる回帰を検知できるようにしてある。</p>
 */
@AutoConfigureMockMvc(addFilters = false)
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("shift ドメイン（シフトスケジュール）認可契約テスト（試練）")
class ShiftScheduleScopeContractIT extends AbstractMySqlIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private ShiftScheduleRepository scheduleRepository;

    @Autowired
    private FeatureFlagRepository featureFlagRepository;

    @Autowired
    private CacheManager cacheManager;

    @Autowired
    private PlatformTransactionManager lifecycleTransactionManager;
    private final java.util.Map<Long, String> committedLifecycleTeams = new java.util.LinkedHashMap<>();

    @PersistenceContext
    private EntityManager em;

    private Long teamAId;
    private Long teamBId;

    private Long adminTeamAId;      // TEAM A の ADMIN（正当）
    private Long adminTeamBId;      // TEAM B の ADMIN（別 scope の越境攻撃者）
    private Long memberTeamAId;     // TEAM A の非 ADMIN メンバー
    private Long supporterTeamAId;  // TEAM A の SUPPORTER（参照系の下限境界）
    private Long outsiderId;        // どのチームにも属さない認証済みユーザー
    // CMP-260923-1641 差し戻し対応（Codex 検分指摘）: user_roles に ADMIN ロールを持つが
    // memberships の在籍行を持たない利用者（開発DB実測: チーム管理者ロール609件中2件が該当）。
    // isMember を isAdminOrAbove より先に判定すると、この利用者を越境と誤判定して404を返す回帰が生じる。
    private Long userRolesOnlyAdminTeamAId;

    private Long scheduleAId;    // TEAM A のシフトスケジュール（PUBLISHED）

    @BeforeTransaction
    void createCommittedLifecycleParents() {
        teamAId = insertTeam("WAVE3B6 チームA");
        teamBId = insertTeam("WAVE3B6 チームB");
    }

    @BeforeEach
    void setUp() {
        FeatureFlagTestSupport.enable(featureFlagRepository, cacheManager, "FEATURE_SHIFT_ENABLED");

        adminTeamAId = insertUser("wave3b6-shift-admin-team-a@example.com");
        adminTeamBId = insertUser("wave3b6-shift-admin-team-b@example.com");
        memberTeamAId = insertUser("wave3b6-shift-member-team-a@example.com");
        supporterTeamAId = insertUser("wave6-shift-supporter-team-a@example.com");
        outsiderId = insertUser("wave6-shift-outsider@example.com");
        userRolesOnlyAdminTeamAId = insertUser("wave6-shift-userroles-only-admin-team-a@example.com");

        // checkAdminOrAbove（user_roles）と checkMembership（memberships）は別系統のため
        // ADMIN ユーザーにも memberships 行を張る（RepairPlanAuthorizationMatrixTest 踏襲）。
        MembershipTestHelper.insertMembership(em, adminTeamAId, ScopeType.TEAM, teamAId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, adminTeamAId, "ADMIN", teamAId, null);
        MembershipTestHelper.insertMembership(em, adminTeamBId, ScopeType.TEAM, teamBId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, adminTeamBId, "ADMIN", teamBId, null);
        MembershipTestHelper.insertMembership(em, memberTeamAId, ScopeType.TEAM, teamAId, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, supporterTeamAId, ScopeType.TEAM, teamAId, RoleKind.SUPPORTER);
        // outsiderId は意図的にどの memberships / user_roles にも紐付けない
        // memberships は張らず、user_roles の ADMIN 行のみを持つ利用者（CMP-260923-1641 差し戻し対応）。
        MembershipTestHelper.insertUserRole(em, userRolesOnlyAdminTeamAId, "ADMIN", teamAId, null);

        ShiftScheduleEntity scheduleA = scheduleRepository.save(ShiftScheduleEntity.builder()
                .teamId(teamAId)
                .title("WAVE3B6 3月第1週シフト")
                .periodType(ShiftPeriodType.WEEKLY)
                .startDate(LocalDate.of(2026, 3, 1))
                .endDate(LocalDate.of(2026, 3, 7))
                // CMP-260826-2127（AC-13）: 本 IT が固定するのは<b>認可契約</b>（誰が触れるか）であり
                // 可視性ではない。未公開シフト表の遮断が入ると DRAFT では一般メンバーの正常系が 404 になり、
                // 「自チームの公開シフトを読める」という日常正常系の番人が消えてしまう。
                // よって期待値でなくフィクスチャを公開済みへ直す（DRAFT に対する 404 は
                // ShiftUnpublishedScheduleVisibilityContractIT が別途固定している）。
                .status(ShiftScheduleStatus.PUBLISHED)
                .publishedAt(java.time.LocalDateTime.of(2026, 2, 20, 10, 0))
                .createdBy(adminTeamAId)
                .build());
        scheduleAId = scheduleA.getId();

        em.flush();
        em.clear();
    }

    // ═════════════════════════════════════════════════════════════════════
    // 1. POST /shifts/schedules?teamId=（作成）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("1. POST /shifts/schedules?teamId=（作成）")
    class CreateSchedule extends CommittedParentCleanup {

        @Test
        @DisplayName("非ADMINメンバーは403")
        void 非ADMINメンバーは403() throws Exception {
            setAuth(memberTeamAId);
            mockMvc.perform(post("/api/v1/shifts/schedules").param("teamId", teamAId.toString())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(createBody())))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("別scope ADMIN（teamBのADMIN）は403")
        void 別scopeADMINは403() throws Exception {
            setAuth(adminTeamBId);
            mockMvc.perform(post("/api/v1/shifts/schedules").param("teamId", teamAId.toString())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(createBody())))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("正当ADMINは201")
        void 正当ADMINは201() throws Exception {
            setAuth(adminTeamAId);
            mockMvc.perform(post("/api/v1/shifts/schedules").param("teamId", teamAId.toString())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(createBody())))
                    .andExpect(status().isCreated());
        }

        private Map<String, Object> createBody() {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("title", "新規シフトスケジュール");
            body.put("startDate", LocalDate.of(2026, 4, 1).toString());
            body.put("endDate", LocalDate.of(2026, 4, 7).toString());
            return body;
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 2. PATCH /shifts/schedules/{id}（更新・entity由来: teamIdがpathに無い★BOLA要警戒★）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("2. PATCH /shifts/schedules/{id}（更新）")
    class UpdateSchedule extends CommittedParentCleanup {

        @Test
        @DisplayName("非ADMINメンバーは403")
        void 非ADMINメンバーは403() throws Exception {
            setAuth(memberTeamAId);
            mockMvc.perform(patch("/api/v1/shifts/schedules/{id}", scheduleAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(Map.of("title", "更新後"))))
                    .andExpect(status().isForbidden());
        }

        @Test
        // CMP-260917-1137: 存在オラクル解消のため 403(BOLA) → 404 へ変更。
        // teamB の ADMIN は teamA に所属していない（isMember=false）ため「存在自体を隠すべき」側と
        // 判定し、不在時と同一の SHIFT_001/404 を返す（村の前例 VillageAccessGate に倣う）。
        @DisplayName("別scope ADMIN（teamBのADMINがscheduleIdを直接指定）は404（存在オラクル解消）")
        void 別scopeADMINは404() throws Exception {
            setAuth(adminTeamBId);
            mockMvc.perform(patch("/api/v1/shifts/schedules/{id}", scheduleAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(Map.of("title", "更新後"))))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code").value("SHIFT_001"));
        }

        @Test
        @DisplayName("正当ADMINは200")
        void 正当ADMINは200() throws Exception {
            setAuth(adminTeamAId);
            mockMvc.perform(patch("/api/v1/shifts/schedules/{id}", scheduleAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(Map.of("title", "更新後"))))
                    .andExpect(status().isOk());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 3. DELETE /shifts/schedules/{id}（削除・entity由来★BOLA要警戒★）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("3. DELETE /shifts/schedules/{id}（削除）")
    class DeleteSchedule extends CommittedParentCleanup {

        @Test
        @DisplayName("非ADMINメンバーは403")
        void 非ADMINメンバーは403() throws Exception {
            setAuth(memberTeamAId);
            mockMvc.perform(delete("/api/v1/shifts/schedules/{id}", scheduleAId))
                    .andExpect(status().isForbidden());
        }

        @Test
        // CMP-260917-1137: 存在オラクル解消のため 403(BOLA) → 404 へ変更（理由は UpdateSchedule 節参照）。
        @DisplayName("別scope ADMINは404（存在オラクル解消）")
        void 別scopeADMINは404() throws Exception {
            setAuth(adminTeamBId);
            mockMvc.perform(delete("/api/v1/shifts/schedules/{id}", scheduleAId))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code").value("SHIFT_001"));
        }

        @Test
        @DisplayName("正当ADMINは204")
        void 正当ADMINは204() throws Exception {
            setAuth(adminTeamAId);
            mockMvc.perform(delete("/api/v1/shifts/schedules/{id}", scheduleAId))
                    .andExpect(status().isNoContent());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 4. POST /shifts/schedules/{id}/transition（ステータス遷移・PUBLISH含む★BOLA要警戒★）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("4. POST /shifts/schedules/{id}/transition（ステータス遷移）")
    class TransitionStatus extends CommittedParentCleanup {

        @Test
        @DisplayName("非ADMINメンバーはPUBLISH遷移403")
        void 非ADMINメンバーは403() throws Exception {
            setAuth(memberTeamAId);
            mockMvc.perform(post("/api/v1/shifts/schedules/{id}/transition", scheduleAId)
                            .param("status", "PUBLISHED"))
                    .andExpect(status().isForbidden());
        }

        @Test
        // CMP-260917-1137: 存在オラクル解消のため 403(BOLA) → 404 へ変更（理由は UpdateSchedule 節参照）。
        @DisplayName("別scope ADMINはPUBLISH遷移404（存在オラクル解消）")
        void 別scopeADMINは404() throws Exception {
            setAuth(adminTeamBId);
            mockMvc.perform(post("/api/v1/shifts/schedules/{id}/transition", scheduleAId)
                            .param("status", "PUBLISHED"))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code").value("SHIFT_001"));
        }

        @Test
        @DisplayName("正当ADMINはPUBLISH遷移200")
        void 正当ADMINは200() throws Exception {
            // CMP-260903-0658: 公開の認可を調べる前提は許可された ADJUSTING → PUBLISHED。
            // 参照系の公開済み共通fixtureは変更しない。
            em.createNativeQuery("UPDATE shift_schedules SET status = 'ADJUSTING', published_at = NULL, published_by = NULL WHERE id = :id")
                    .setParameter("id", scheduleAId).executeUpdate();
            em.clear();
            setAuth(adminTeamAId);
            mockMvc.perform(post("/api/v1/shifts/schedules/{id}/transition", scheduleAId)
                            .param("status", "PUBLISHED"))
                    .andExpect(status().isOk());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 5. POST /shifts/schedules/{id}/duplicate（複製・BOLA: 複製元(source) scope由来）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("5. POST /shifts/schedules/{id}/duplicate（複製）")
    class DuplicateSchedule extends CommittedParentCleanup {

        @Test
        @DisplayName("非ADMINメンバーは403")
        void 非ADMINメンバーは403() throws Exception {
            setAuth(memberTeamAId);
            mockMvc.perform(post("/api/v1/shifts/schedules/{id}/duplicate", scheduleAId))
                    .andExpect(status().isForbidden());
        }

        @Test
        // CMP-260917-1137: 存在オラクル解消のため 403(BOLA) → 404 へ変更（理由は UpdateSchedule 節参照）。
        @DisplayName("別scope ADMIN（teamBのADMINが複製元(source)のscheduleIdを直接指定）は404（存在オラクル解消）")
        void 別scopeADMINは404() throws Exception {
            setAuth(adminTeamBId);
            mockMvc.perform(post("/api/v1/shifts/schedules/{id}/duplicate", scheduleAId))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code").value("SHIFT_001"));
        }

        @Test
        @DisplayName("正当ADMINは201")
        void 正当ADMINは201() throws Exception {
            setAuth(adminTeamAId);
            mockMvc.perform(post("/api/v1/shifts/schedules/{id}/duplicate", scheduleAId))
                    .andExpect(status().isCreated());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 6. GET /shifts/schedules?teamId=（一覧・参照系）
    //    粒度は「当該チームのメンバー、ただし SUPPORTER は不可」
    //    （ShiftSlotService#checkScheduleReadAccess / ShiftPdfService と同一方針）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("6. GET /shifts/schedules?teamId=（一覧）")
    class ListSchedules extends CommittedParentCleanup {

        @Test
        @DisplayName("★正常系★ 当該チームの一般メンバーは200（日常利用を壊さないこと）")
        void 一般メンバーは200() throws Exception {
            setAuth(memberTeamAId);
            mockMvc.perform(get("/api/v1/shifts/schedules").param("teamId", teamAId.toString()))
                    .andExpect(status().isOk());
        }

        @Test
        @DisplayName("★正常系★ 当該チームのADMINは200")
        void 正当ADMINは200() throws Exception {
            setAuth(adminTeamAId);
            mockMvc.perform(get("/api/v1/shifts/schedules").param("teamId", teamAId.toString()))
                    .andExpect(status().isOk());
        }

        @Test
        @DisplayName("★正常系★ 期間指定（from/to）でも当該チームの一般メンバーは200")
        void 期間指定でも一般メンバーは200() throws Exception {
            setAuth(memberTeamAId);
            mockMvc.perform(get("/api/v1/shifts/schedules")
                            .param("teamId", teamAId.toString())
                            .param("from", "2026-03-01")
                            .param("to", "2026-03-31"))
                    .andExpect(status().isOk());
        }

        @Test
        @DisplayName("別scope ADMIN（teamBのADMIN）は403")
        void 別scopeADMINは403() throws Exception {
            setAuth(adminTeamBId);
            mockMvc.perform(get("/api/v1/shifts/schedules").param("teamId", teamAId.toString()))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("別scope ADMINは期間指定でも403（迂回経路を塞ぐ）")
        void 別scopeADMINは期間指定でも403() throws Exception {
            setAuth(adminTeamBId);
            mockMvc.perform(get("/api/v1/shifts/schedules")
                            .param("teamId", teamAId.toString())
                            .param("from", "2026-03-01")
                            .param("to", "2026-03-31"))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("SUPPORTERは403")
        void サポーターは403() throws Exception {
            setAuth(supporterTeamAId);
            mockMvc.perform(get("/api/v1/shifts/schedules").param("teamId", teamAId.toString()))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("無所属の認証ユーザーは403")
        void 無所属ユーザーは403() throws Exception {
            setAuth(outsiderId);
            mockMvc.perform(get("/api/v1/shifts/schedules").param("teamId", teamAId.toString()))
                    .andExpect(status().isForbidden());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 7. GET /shifts/schedules/{id}（詳細・参照系）
    //    scope は path 変数でなく schedule 実体の teamId で解決する（BOLA封鎖）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("7. GET /shifts/schedules/{id}（詳細）")
    class GetSchedule extends CommittedParentCleanup {

        @Test
        @DisplayName("★正常系★ 当該チームの一般メンバーは200（日常利用を壊さないこと）")
        void 一般メンバーは200() throws Exception {
            setAuth(memberTeamAId);
            mockMvc.perform(get("/api/v1/shifts/schedules/{id}", scheduleAId))
                    .andExpect(status().isOk());
        }

        @Test
        @DisplayName("★正常系★ 当該チームのADMINは200")
        void 正当ADMINは200() throws Exception {
            setAuth(adminTeamAId);
            mockMvc.perform(get("/api/v1/shifts/schedules/{id}", scheduleAId))
                    .andExpect(status().isOk());
        }

        @Test
        // CMP-260917-1137: GET /shifts/schedules/{id} は実機確認済みの存在オラクルだった。
        // 他テナント（teamBのADMIN）が存在するIDを叩くと403、存在しないIDだと404で応答が割れ、
        // scheduleId（連番）の総当りでシフトスケジュールの実在を判別できていた。
        // 村ドメインの VillageAccessGate と同じ作法（不在側のコードそのものを返す）で
        // 越境を不在時と同一の SHIFT_001/404 に寄せる。
        @DisplayName("別scope ADMIN（teamBのADMINがscheduleIdを直接指定）は404（存在オラクル解消）")
        void 別scopeADMINは404() throws Exception {
            setAuth(adminTeamBId);
            mockMvc.perform(get("/api/v1/shifts/schedules/{id}", scheduleAId))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code").value("SHIFT_001"));
        }

        @Test
        // SUPPORTER は teamA に籍を置くメンバー（同一チーム内の権限不足）であり、
        // 「存在自体を隠すべきか」の基準では隠す必要が無い側 = 403 のまま残す。
        @DisplayName("SUPPORTERは403（同一チーム内の権限不足のため退行させない）")
        void サポーターは403() throws Exception {
            setAuth(supporterTeamAId);
            mockMvc.perform(get("/api/v1/shifts/schedules/{id}", scheduleAId))
                    .andExpect(status().isForbidden());
        }

        @Test
        // CMP-260917-1137: 無所属ユーザーもテナントに属さない越境と同じ扱いとし、404 へ寄せる。
        @DisplayName("無所属の認証ユーザーは404（存在オラクル解消）")
        void 無所属ユーザーは404() throws Exception {
            setAuth(outsiderId);
            mockMvc.perform(get("/api/v1/shifts/schedules/{id}", scheduleAId))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code").value("SHIFT_001"));
        }

        @Test
        // CMP-260917-1137 の核心: 「存在するが越境」と「存在しない」の応答が
        // ステータス・エラーコード・本文まで完全に一致し、総当りで存在を判別できないことを固定する。
        @DisplayName("存在オラクル解消: 越境(存在するID)と不在(存在しないID)の応答が区別できない")
        void 存在オラクルは解消されている() throws Exception {
            setAuth(adminTeamBId);

            String crossTenantBody = mockMvc.perform(get("/api/v1/shifts/schedules/{id}", scheduleAId))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code").value("SHIFT_001"))
                    .andReturn().getResponse().getContentAsString();

            long nonExistentId = scheduleAId + 999_999L;
            String notFoundBody = mockMvc.perform(get("/api/v1/shifts/schedules/{id}", nonExistentId))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code").value("SHIFT_001"))
                    .andReturn().getResponse().getContentAsString();

            org.assertj.core.api.Assertions.assertThat(crossTenantBody).isEqualTo(notFoundBody);
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 8. user_roles のみに ADMIN ロールを持つ利用者（memberships 在籍行なし＝退会済みでロールだけ残った ADMIN）は
    //    読取系・管理系ともに通れない（CMP-261125-2114 で改訂。旧: CMP-260923-1641 は通る仕様だった）
    //    ADMIN の判定（isAdmin）は user_roles だけを見て在籍を問わないため、シフトでは在籍を追加で要求する。
    //    所属者として 403（越境の 404 に化けない）。
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("8. user_rolesのみのADMIN（membershipsの在籍行なし）は読取系・管理系とも在籍が無いので通れず、所属者向けの403")
    class UserRolesOnlyAdmin extends CommittedParentCleanup {

        @Test
        @DisplayName("GET /schedules/{id}（詳細）は403")
        void 詳細は403() throws Exception {
            setAuth(userRolesOnlyAdminTeamAId);
            mockMvc.perform(get("/api/v1/shifts/schedules/{id}", scheduleAId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("PATCH /schedules/{id}（更新）は403")
        void 更新は403() throws Exception {
            setAuth(userRolesOnlyAdminTeamAId);
            mockMvc.perform(patch("/api/v1/shifts/schedules/{id}", scheduleAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(Map.of("title", "更新後"))))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("POST /schedules/{id}/transition（遷移）は403")
        void 遷移は403() throws Exception {
            setAuth(userRolesOnlyAdminTeamAId);
            mockMvc.perform(post("/api/v1/shifts/schedules/{id}/transition", scheduleAId)
                            .param("status", "PUBLISHED"))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("POST /schedules/{id}/duplicate（複製）は403")
        void 複製は403() throws Exception {
            setAuth(userRolesOnlyAdminTeamAId);
            mockMvc.perform(post("/api/v1/shifts/schedules/{id}/duplicate", scheduleAId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("DELETE /schedules/{id}（削除）は403")
        void 削除は403() throws Exception {
            setAuth(userRolesOnlyAdminTeamAId);
            mockMvc.perform(delete("/api/v1/shifts/schedules/{id}", scheduleAId))
                    .andExpect(status().isForbidden());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 9. GET /shifts/schedules?teamId=（一覧・非メンバー応答の不変条件／CMP-260923-1642）
    //
    //    経緯: 個別 GET /{id} は CMP-260917-1137 で越境(403)と不在(404)の応答を
    //    完全一致の 404 へ畳んで存在オラクルを解消した。一覧 GET ?teamId= は
    //    従来どおり一律 403 のままで、個別と異なるステータスを返す。
    //
    //    当初「チームの存在は公開情報だから403のままでよい」としていたが、この前提は誤りだった
    //    （PublicTeamController は PUBLIC 以外の visibility を一律404で隠しており、
    //    「チームの存在」自体は非公開の情報になり得る）。
    //
    //    それでも一覧が存在オラクルにならないのは、非メンバーへの応答が
    //    「teamId の実在・visibility に関わらず常に同一の 403」だから。
    //    本節はその不変条件をステータス・エラーコード・本文（timestamp除く）まで固定する。
    //    方針の整合は docs/security/01_authorization_baseline.md
    //    「一覧APIの403が存在オラクルにならない理由」節を参照。
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("9. GET /shifts/schedules?teamId=（非メンバー応答の不変条件／CMP-260923-1642）")
    class ListNonMemberResponseInvariant extends CommittedParentCleanup {

        private Long nonPublicTeamId;

        @BeforeTransaction
        void createCommittedNonPublicTeam() {
            nonPublicTeamId = insertTeam("WAVE8 非公開チーム", "MEMBERS_AND_ABOVE");
        }

        @Test
        @DisplayName("非公開チーム(実在)・公開チーム(実在)・存在しないteamIdのいずれも、"
                + "非メンバーへの応答は同一の403（COMMON_002）になる")
        void 非メンバーへの応答は実在visibilityに関わらず同一() throws Exception {
            Long nonExistentTeamId = teamAId + 999_999L;

            // outsiderId はどのチームにも所属しない（teamA/nonPublicTeam いずれにも非メンバー）。
            setAuth(outsiderId);

            String publicTeamBody = mockMvc.perform(get("/api/v1/shifts/schedules")
                            .param("teamId", teamAId.toString()))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.error.code").value("COMMON_002"))
                    .andReturn().getResponse().getContentAsString();

            String nonPublicTeamBody = mockMvc.perform(get("/api/v1/shifts/schedules")
                            .param("teamId", nonPublicTeamId.toString()))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.error.code").value("COMMON_002"))
                    .andReturn().getResponse().getContentAsString();

            String nonExistentTeamBody = mockMvc.perform(get("/api/v1/shifts/schedules")
                            .param("teamId", nonExistentTeamId.toString()))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.error.code").value("COMMON_002"))
                    .andReturn().getResponse().getContentAsString();

            String publicTeamBodyNormalized = stripTimestamp(publicTeamBody);
            String nonPublicTeamBodyNormalized = stripTimestamp(nonPublicTeamBody);
            String nonExistentTeamBodyNormalized = stripTimestamp(nonExistentTeamBody);

            org.assertj.core.api.Assertions.assertThat(nonPublicTeamBodyNormalized)
                    .isEqualTo(publicTeamBodyNormalized);
            org.assertj.core.api.Assertions.assertThat(nonExistentTeamBodyNormalized)
                    .isEqualTo(publicTeamBodyNormalized);
        }

        /** 応答本文から timestamp フィールド（リクエストごとに変化する）を取り除く。 */
        private String stripTimestamp(String body) throws Exception {
            @SuppressWarnings("unchecked")
            Map<String, Object> parsed = objectMapper.readValue(body, Map.class);
            parsed.remove("timestamp");
            if (parsed.get("error") instanceof Map) {
                ((Map<?, ?>) parsed.get("error")).remove("timestamp");
            }
            return objectMapper.writeValueAsString(parsed);
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // ヘルパー
    // ═════════════════════════════════════════════════════════════════════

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
                                + "VALUES (:email, :emailLookup, 'WAVE3B6', 'テスト', 'WAVE3B6 テスト', 'ACTIVE', "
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

    private Long insertTeam(String name) {
        return insertTeam(name, "PUBLIC");
    }

    /** CMP-260923-1642: 非公開 visibility のチームを作るための拡張版。 */
    private Long insertTeam(String name, String visibility) {
        String slug = "c1821-t-" + java.util.UUID.randomUUID().toString().substring(0, 22);
        Long id = committedLifecycleFixture().execute(status -> {
            em.createNativeQuery("""
                    INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, created_at, updated_at)
                    VALUES (:name, :visibility, 1, 0, 0, :slug, NOW(), NOW())
                    """).setParameter("name", name).setParameter("visibility", visibility).setParameter("slug", slug).executeUpdate();
            return ((Number) em.createNativeQuery("SELECT id FROM teams WHERE slug = :slug")
                    .setParameter("slug", slug).getSingleResult()).longValue();
        });
        committedLifecycleTeams.put(id, slug);
        return id;
    }
    /** Springのトランザクション前後のコールバックをNestedに継承させる。 */
    abstract class CommittedParentCleanup {
        @BeforeTransaction
        void createCommittedParentsBeforeNestedTransaction() {
            ShiftScheduleScopeContractIT.this.createCommittedLifecycleParents();
        }

        @AfterTransaction
        void cleanupCommittedParentsAfterNestedRollback() {
            ShiftScheduleScopeContractIT.this.cleanCommittedLifecycleParents();
        }
    }

    /** PRIMARYの独立照会から見える親だけをcommitする。ユーザー・業務行は従来どおりテストTXでrollbackする。 */
    private TransactionTemplate committedLifecycleFixture() {
        TransactionTemplate template = new TransactionTemplate(lifecycleTransactionManager);
        template.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        return template;
    }

    @AfterTransaction
    void cleanCommittedLifecycleParents() {
        committedLifecycleFixture().executeWithoutResult(status -> {
            for (var entry : committedLifecycleTeams.entrySet()) {
                long owned = ((Number) em.createNativeQuery("SELECT COUNT(*) FROM teams WHERE id = :id AND slug = :slug")
                        .setParameter("id", entry.getKey()).setParameter("slug", entry.getValue()).getSingleResult()).longValue();
                assertThat(owned).as("この試験がcommitしたチームのIDとslugが一致する").isEqualTo(1L);
                em.createNativeQuery("DELETE FROM teams WHERE id = :id AND slug = :slug")
                        .setParameter("id", entry.getKey()).setParameter("slug", entry.getValue()).executeUpdate();
            }
        });
        committedLifecycleTeams.clear();
    }

}
