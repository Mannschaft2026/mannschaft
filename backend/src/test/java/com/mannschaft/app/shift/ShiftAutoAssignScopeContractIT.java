package com.mannschaft.app.shift;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.admin.repository.FeatureFlagRepository;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.shift.entity.ShiftAssignmentEntity;
import com.mannschaft.app.shift.entity.ShiftAssignmentRunEntity;
import com.mannschaft.app.shift.entity.ShiftScheduleEntity;
import com.mannschaft.app.shift.entity.ShiftSlotEntity;
import com.mannschaft.app.shift.repository.ShiftAssignmentRepository;
import com.mannschaft.app.shift.repository.ShiftAssignmentRunRepository;
import com.mannschaft.app.shift.repository.ShiftScheduleRepository;
import com.mannschaft.app.shift.repository.ShiftSlotRepository;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.FeatureFlagTestSupport;
import com.mannschaft.app.support.test.MembershipTestHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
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

import com.jayway.jsonpath.JsonPath;
import org.springframework.test.web.servlet.MvcResult;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 認可根治戦役 Wave7 — shift ドメイン（自動割当 {@code ShiftAutoAssignController}）認可契約テスト。
 *
 * <p><b>検証範囲:</b> {@code ShiftAutoAssignService} が {@code AccessControlService} を用いて
 * 全 public メソッド（実行・確定・破棄・履歴閲覧）に per-scope 管理者認可を強制していることを、
 * {@code scheduleId} / {@code runId} 経由の各エンドポイントで検証する。</p>
 *
 * <p><b>とりわけ重要な検証（2 段階の独立防御）:</b> 確定 API は「run が
 * {@code CONFIRMED}（＝目視確認済み）でなければ {@code VISUAL_REVIEW_REQUIRED}」という
 * 事前条件を持つ。目視確認 API と確定 API の<b>両者が独立に認可拒否されること</b>を
 * {@link TwoStepAttack} で明示検証する（一方の認可がもう一方の防御を代替しないことを保証する）。</p>
 *
 * <p>金型: {@code EquipmentScopeContractIT} / {@code ShiftChangeRequestScopeContractIT}（同ドメイン）。</p>
 *
 * <p><b>応答コードの方針:</b></p>
 * <ul>
 *   <li>パスにスコープを持つ {@code /schedules/&#123;scheduleId&#125;/...} 系 … 非 ADMIN は実行・一覧が 403、run を指す確定・破棄は 404（run の実在を隠す。CMP-261125-2114）、
 *       body の runId がパスのスケジュールに属さない場合は 404（存在秘匿）</li>
 *   <li>パスにスコープを持たない {@code /assignment-runs/&#123;runId&#125;} 系 … 越境は 404（存在秘匿。
 *       403 と撃ち分けると runId の実在が観測できるため）</li>
 * </ul>
 */
@AutoConfigureMockMvc(addFilters = false)
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("shift ドメイン（自動割当）認可契約テスト")
class ShiftAutoAssignScopeContractIT extends AbstractMySqlIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private ShiftScheduleRepository scheduleRepository;

    @Autowired
    private ShiftSlotRepository slotRepository;

    @Autowired
    private ShiftAssignmentRunRepository runRepository;

    @Autowired
    private ShiftAssignmentRepository assignmentRepository;

    @Autowired
    private FeatureFlagRepository featureFlagRepository;

    @Autowired
    private CacheManager cacheManager;

    @PersistenceContext
    private EntityManager em;

    private Long teamAId;
    private Long teamBId;

    private Long adminTeamAId;   // TEAM A の ADMIN（正当）
    private Long adminTeamBId;   // TEAM B の ADMIN（別 scope の越境攻撃者）
    private Long memberTeamAId;  // TEAM A の非 ADMIN メンバー
    private Long outsiderId;     // どこにも所属しない非メンバー
    private Long userRolesOnlyAdminAId; // TEAM A の user_roles のみ ADMIN（memberships 無し）
    private Long systemAdminId;  // SYSTEM_ADMIN（非メンバー）

    private Long scheduleAId;
    private Long scheduleBId;
    private Long slotAId;

    /** SUCCEEDED（目視確認前）の run。confirm-visual-review の対象。 */
    private Long succeededRunAId;
    /** SUCCEEDED の run（revoke 用に分離。revoke は run の状態を壊すため使い回さない）。 */
    private Long revokableRunAId;
    /** CONFIRMED（目視確認済み）の run。confirm の対象。 */
    private Long confirmedRunAId;
    /** confirmedRunA にぶら下がる PROPOSED 割当。 */
    private Long proposedAssignmentAId;
    /** TEAM B 側の run（越境検証で TEAM A の URL に混ぜる用）。 */
    private Long runBId;

    @BeforeEach
    void setUp() {
        // F03.5 §11.1（戦役B-1）で ShiftAutoAssignController はクラスレベルの
        // @RequireFeature("FEATURE_SHIFT_AUTO_ASSIGN_ENABLED") で塞がれた。本テストが検証するのは
        // 「その先の per-scope 認可」であり、ゲートで一律 403（FEATURE_GATE_001）になると
        // 認可の撃ち分けを一切測れなくなる。設計書 §11.1.2-6 の「テストは消さない・フラグ ON で実行する」
        // に従い、フィクスチャでゲートを開ける。ゲート自体の検証は
        // ShiftAutoAssignFeatureGateContractIT が担う。
        FeatureFlagTestSupport.enable(featureFlagRepository, cacheManager, "FEATURE_SHIFT_AUTO_ASSIGN_ENABLED");

        teamAId = insertTeam("WAVE7 自動割当 チームA");
        teamBId = insertTeam("WAVE7 自動割当 チームB");

        adminTeamAId = insertUser("wave7-aa-admin-team-a@example.com");
        adminTeamBId = insertUser("wave7-aa-admin-team-b@example.com");
        memberTeamAId = insertUser("wave7-aa-member-team-a@example.com");
        outsiderId = insertUser("wave7-aa-outsider@example.com");
        userRolesOnlyAdminAId = insertUser("wave7-aa-ur-admin@example.com");
        systemAdminId = insertUser("wave7-aa-sysadmin@example.com");
        MembershipTestHelper.insertUserRole(em, userRolesOnlyAdminAId, "ADMIN", teamAId, null);
        MembershipTestHelper.insertUserRole(em, systemAdminId, "SYSTEM_ADMIN", null, null);

        // checkAdminOrAbove（user_roles）と checkMembership（memberships）は別系統のため
        // ADMIN ユーザーにも memberships 行を張る。
        MembershipTestHelper.insertMembership(em, adminTeamAId, ScopeType.TEAM, teamAId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, adminTeamAId, "ADMIN", teamAId, null);
        MembershipTestHelper.insertMembership(em, adminTeamBId, ScopeType.TEAM, teamBId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, adminTeamBId, "ADMIN", teamBId, null);
        MembershipTestHelper.insertMembership(em, memberTeamAId, ScopeType.TEAM, teamAId, RoleKind.MEMBER);
        // outsiderId はどこにも所属させない。

        scheduleAId = insertSchedule(teamAId, "WAVE7 自動割当 スケジュールA", adminTeamAId);
        scheduleBId = insertSchedule(teamBId, "WAVE7 自動割当 スケジュールB", adminTeamBId);

        slotAId = slotRepository.save(ShiftSlotEntity.builder()
                .scheduleId(scheduleAId)
                .slotDate(LocalDate.of(2026, 3, 2))
                .startTime(LocalTime.of(9, 0))
                .endTime(LocalTime.of(12, 0))
                .requiredCount(1)
                .build()).getId();

        succeededRunAId = insertRun(scheduleAId, ShiftAssignmentRunStatus.SUCCEEDED, adminTeamAId);
        revokableRunAId = insertRun(scheduleAId, ShiftAssignmentRunStatus.SUCCEEDED, adminTeamAId);
        confirmedRunAId = insertRun(scheduleAId, ShiftAssignmentRunStatus.CONFIRMED, adminTeamAId);
        runBId = insertRun(scheduleBId, ShiftAssignmentRunStatus.SUCCEEDED, adminTeamBId);

        proposedAssignmentAId = assignmentRepository.save(ShiftAssignmentEntity.builder()
                .slotId(slotAId)
                .userId(memberTeamAId)
                .runId(confirmedRunAId)
                .status(ShiftAssignmentStatus.PROPOSED)
                .assignedBy(adminTeamAId)
                .build()).getId();

        em.flush();
        em.clear();
    }

    @AfterEach
    void tearDownFeatureFlagCache() {
        // フラグキャッシュはシングルトン Bean が持つため @Transactional のロールバック対象外。次テストへ漏らさない。
        FeatureFlagTestSupport.clearFlagCaches(cacheManager);
    }

    // ═════════════════════════════════════════════════════════════════════
    // 1. POST /shifts/schedules/{scheduleId}/auto-assign（実行・管理操作）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("1. POST /shifts/schedules/{scheduleId}/auto-assign（自動割当実行）")
    class RunAutoAssign {

        @Test
        @DisplayName("非メンバーは404（存在オラクル是正 CMP-260923-0954 W2・不在scheduleIdと同一応答）")
        void 非メンバーは404() throws Exception {
            setAuth(outsiderId);
            mockMvc.perform(post("/api/v1/shifts/schedules/{id}/auto-assign", scheduleAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(runBody())))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code").value("SHIFT_001"));
        }

        @Test
        @DisplayName("別scope ADMIN（teamBのADMIN）は404（BOLA・存在オラクル是正 W2）")
        void 別scopeADMINは404() throws Exception {
            setAuth(adminTeamBId);
            mockMvc.perform(post("/api/v1/shifts/schedules/{id}/auto-assign", scheduleAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(runBody())))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code").value("SHIFT_001"));
        }

        @Test
        @DisplayName("★AC-1: 別scope ADMINの他チームscheduleIdと不在scheduleIdは同一応答")
        void AC1_別scopeADMINの他チームscheduleIdと不在scheduleIdは同一応答() throws Exception {
            setAuth(adminTeamBId);
            var crossTeam = mockMvc.perform(post("/api/v1/shifts/schedules/{id}/auto-assign", scheduleAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(runBody())))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code").value("SHIFT_001"))
                    .andReturn();
            var absent = mockMvc.perform(post("/api/v1/shifts/schedules/{id}/auto-assign", 999_999_999L)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(runBody())))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code").value("SHIFT_001"))
                    .andReturn();
            org.assertj.core.api.Assertions.assertThat(crossTeam.getResponse().getStatus())
                    .isEqualTo(absent.getResponse().getStatus());
        }

        @Test
        @DisplayName("非ADMINメンバーは403（管理操作）")
        void 非ADMINメンバーは403() throws Exception {
            setAuth(memberTeamAId);
            mockMvc.perform(post("/api/v1/shifts/schedules/{id}/auto-assign", scheduleAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(runBody())))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("正当ADMINは201（機能非回帰）")
        void 正当ADMINは201() throws Exception {
            setAuth(adminTeamAId);
            mockMvc.perform(post("/api/v1/shifts/schedules/{id}/auto-assign", scheduleAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(runBody())))
                    .andExpect(status().isCreated());
        }

        private Map<String, Object> runBody() {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("strategy", AssignmentStrategyType.GREEDY_V1.name());
            return body;
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 2. POST /shifts/schedules/{scheduleId}/auto-assign/confirm（確定・書込）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("2. POST /shifts/schedules/{scheduleId}/auto-assign/confirm（提案確定）")
    class ConfirmAutoAssign {

        @Test
        @DisplayName("非メンバーは404（存在オラクル是正 W2）")
        void 非メンバーは404() throws Exception {
            setAuth(outsiderId);
            mockMvc.perform(post("/api/v1/shifts/schedules/{id}/auto-assign/confirm", scheduleAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(confirmBody(confirmedRunAId))))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code").value("SHIFT_024"));
        }

        @Test
        @DisplayName("別scope ADMINは404（BOLA・他チームの勤務表書換の封鎖・存在オラクル是正 W2）")
        void 別scopeADMINは404() throws Exception {
            setAuth(adminTeamBId);
            mockMvc.perform(post("/api/v1/shifts/schedules/{id}/auto-assign/confirm", scheduleAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(confirmBody(confirmedRunAId))))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code").value("SHIFT_024"));
        }

        @Test
        @DisplayName("★AC-1: 別scope ADMINの他チームrunIdと不在runIdは同一応答")
        void AC1_別scopeADMINの他チームrunIdと不在runIdは同一応答() throws Exception {
            setAuth(adminTeamBId);
            var crossTeam = mockMvc.perform(post("/api/v1/shifts/schedules/{id}/auto-assign/confirm", scheduleAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(confirmBody(confirmedRunAId))))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code").value("SHIFT_024"))
                    .andReturn();
            var absent = mockMvc.perform(post("/api/v1/shifts/schedules/{id}/auto-assign/confirm", scheduleAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(confirmBody(999_999_999L))))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code").value("SHIFT_024"))
                    .andReturn();
            org.assertj.core.api.Assertions.assertThat(crossTeam.getResponse().getStatus())
                    .isEqualTo(absent.getResponse().getStatus());
        }

        @Test
        @DisplayName("非ADMINメンバーは404 SHIFT_024（run の実在を隠す。CMP-261125-2114）")
        void 非ADMINメンバーは404() throws Exception {
            setAuth(memberTeamAId);
            mockMvc.perform(post("/api/v1/shifts/schedules/{id}/auto-assign/confirm", scheduleAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(confirmBody(confirmedRunAId))))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code").value("SHIFT_024"));
        }

        @Test
        @DisplayName("正当ADMINでも他スケジュールのrunIdは404（BOLA・パス↔body突合）")
        void 正当ADMINでも他スケジュールのrunIdは404() throws Exception {
            setAuth(adminTeamAId);
            mockMvc.perform(post("/api/v1/shifts/schedules/{id}/auto-assign/confirm", scheduleAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(confirmBody(runBId))))
                    .andExpect(status().isNotFound());
        }

        @Test
        @DisplayName("正当ADMINは200（機能非回帰）")
        void 正当ADMINは200() throws Exception {
            setAuth(adminTeamAId);
            mockMvc.perform(post("/api/v1/shifts/schedules/{id}/auto-assign/confirm", scheduleAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(confirmBody(confirmedRunAId))))
                    .andExpect(status().isOk());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 3. DELETE /shifts/schedules/{scheduleId}/auto-assign（破棄・業務妨害）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("3. DELETE /shifts/schedules/{scheduleId}/auto-assign（提案破棄）")
    class RevokeAutoAssign {

        @Test
        @DisplayName("非メンバーは404（存在オラクル是正 W2）")
        void 非メンバーは404() throws Exception {
            setAuth(outsiderId);
            mockMvc.perform(delete("/api/v1/shifts/schedules/{id}/auto-assign", scheduleAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(String.valueOf(revokableRunAId)))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code").value("SHIFT_024"));
        }

        @Test
        @DisplayName("別scope ADMINは404（BOLA・存在オラクル是正 W2）")
        void 別scopeADMINは404() throws Exception {
            setAuth(adminTeamBId);
            mockMvc.perform(delete("/api/v1/shifts/schedules/{id}/auto-assign", scheduleAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(String.valueOf(revokableRunAId)))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code").value("SHIFT_024"));
        }

        @Test
        @DisplayName("非ADMINメンバーは404 SHIFT_024（run の実在を隠す。CMP-261125-2114）")
        void 非ADMINメンバーは404() throws Exception {
            setAuth(memberTeamAId);
            mockMvc.perform(delete("/api/v1/shifts/schedules/{id}/auto-assign", scheduleAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(String.valueOf(revokableRunAId)))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code").value("SHIFT_024"));
        }

        @Test
        @DisplayName("正当ADMINでも他スケジュールのrunIdは404（BOLA）")
        void 正当ADMINでも他スケジュールのrunIdは404() throws Exception {
            setAuth(adminTeamAId);
            mockMvc.perform(delete("/api/v1/shifts/schedules/{id}/auto-assign", scheduleAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(String.valueOf(runBId)))
                    .andExpect(status().isNotFound());
        }

        @Test
        @DisplayName("正当ADMINは204（機能非回帰）")
        void 正当ADMINは204() throws Exception {
            setAuth(adminTeamAId);
            mockMvc.perform(delete("/api/v1/shifts/schedules/{id}/auto-assign", scheduleAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(String.valueOf(revokableRunAId)))
                    .andExpect(status().isNoContent());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 4. GET /shifts/schedules/{scheduleId}/assignment-runs（履歴一覧）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("4. GET /shifts/schedules/{scheduleId}/assignment-runs（実行履歴一覧）")
    class GetAssignmentRuns {

        @Test
        @DisplayName("非メンバーは404（存在オラクル是正 W2）")
        void 非メンバーは404() throws Exception {
            setAuth(outsiderId);
            mockMvc.perform(get("/api/v1/shifts/schedules/{id}/assignment-runs", scheduleAId))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code").value("SHIFT_001"));
        }

        @Test
        @DisplayName("別scope ADMINは404（BOLA・存在オラクル是正 W2）")
        void 別scopeADMINは404() throws Exception {
            setAuth(adminTeamBId);
            mockMvc.perform(get("/api/v1/shifts/schedules/{id}/assignment-runs", scheduleAId))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code").value("SHIFT_001"));
        }

        /**
         * CMP-260905-1630 で 403 から反転（意図した変更）。scheduleA は DRAFT（未公開）なので、閲覧権限の無い
         * 同チームの一般メンバーには不在 ID と同じ 404 SHIFT_001 で存在を隠す。公開側の 403 は
         * {@code ShiftUnpublishedReadConcealmentContractIT} が固定する。
         */
        @Test
        @DisplayName("非ADMINメンバーは未公開（DRAFT）なら不在と同じ404（CMP-260905-1630 で 403 から反転）")
        void 非ADMINメンバーは未公開なら404() throws Exception {
            setAuth(memberTeamAId);
            mockMvc.perform(get("/api/v1/shifts/schedules/{id}/assignment-runs", scheduleAId))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code").value("SHIFT_001"));
        }

        @Test
        @DisplayName("正当ADMINは200（機能非回帰）")
        void 正当ADMINは200() throws Exception {
            setAuth(adminTeamAId);
            mockMvc.perform(get("/api/v1/shifts/schedules/{id}/assignment-runs", scheduleAId))
                    .andExpect(status().isOk());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 5. GET /shifts/assignment-runs/{runId}（詳細＝メンバー userId 一覧・404秘匿）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("5. GET /shifts/assignment-runs/{runId}（実行ログ詳細）")
    class GetAssignmentRunDetail {

        @Test
        @DisplayName("非メンバーは404（存在秘匿）")
        void 非メンバーは404() throws Exception {
            setAuth(outsiderId);
            mockMvc.perform(get("/api/v1/shifts/assignment-runs/{runId}", confirmedRunAId))
                    .andExpect(status().isNotFound());
        }

        @Test
        @DisplayName("別scope ADMINは404（BOLA・存在秘匿）")
        void 別scopeADMINは404() throws Exception {
            setAuth(adminTeamBId);
            mockMvc.perform(get("/api/v1/shifts/assignment-runs/{runId}", confirmedRunAId))
                    .andExpect(status().isNotFound());
        }

        @Test
        @DisplayName("非ADMINメンバーは404（存在秘匿）")
        void 非ADMINメンバーは404() throws Exception {
            setAuth(memberTeamAId);
            mockMvc.perform(get("/api/v1/shifts/assignment-runs/{runId}", confirmedRunAId))
                    .andExpect(status().isNotFound());
        }

        @Test
        @DisplayName("正当ADMINは200（機能非回帰）")
        void 正当ADMINは200() throws Exception {
            setAuth(adminTeamAId);
            mockMvc.perform(get("/api/v1/shifts/assignment-runs/{runId}", confirmedRunAId))
                    .andExpect(status().isOk());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 6. POST /shifts/assignment-runs/{runId}/confirm-visual-review（目視確認）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("6. POST /shifts/assignment-runs/{runId}/confirm-visual-review（目視確認完了）")
    class ConfirmVisualReview {

        @Test
        @DisplayName("非メンバーは404（存在秘匿）")
        void 非メンバーは404() throws Exception {
            setAuth(outsiderId);
            mockMvc.perform(post("/api/v1/shifts/assignment-runs/{runId}/confirm-visual-review", succeededRunAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(Map.of("note", "確認"))))
                    .andExpect(status().isNotFound());
        }

        @Test
        @DisplayName("別scope ADMINは404（BOLA・存在秘匿）")
        void 別scopeADMINは404() throws Exception {
            setAuth(adminTeamBId);
            mockMvc.perform(post("/api/v1/shifts/assignment-runs/{runId}/confirm-visual-review", succeededRunAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(Map.of("note", "確認"))))
                    .andExpect(status().isNotFound());
        }

        @Test
        @DisplayName("非ADMINメンバーは404（存在秘匿）")
        void 非ADMINメンバーは404() throws Exception {
            setAuth(memberTeamAId);
            mockMvc.perform(post("/api/v1/shifts/assignment-runs/{runId}/confirm-visual-review", succeededRunAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(Map.of("note", "確認"))))
                    .andExpect(status().isNotFound());
        }

        @Test
        @DisplayName("正当ADMINは200（機能非回帰）")
        void 正当ADMINは200() throws Exception {
            setAuth(adminTeamAId);
            mockMvc.perform(post("/api/v1/shifts/assignment-runs/{runId}/confirm-visual-review", succeededRunAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(Map.of("note", "確認"))))
                    .andExpect(status().isOk());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 7. ★2段攻撃★ 目視確認 → 確定 の連鎖が成立しないこと
    // ═════════════════════════════════════════════════════════════════════

    /**
     * 本 PR の主眼。目視確認 API と確定 API は連続する 2 つの操作だが、認可は互いに独立して
     * 効いていなければならない（一方の認可が他方の前提を代替してはならない）。
     * <b>2 段の各段が独立に拒否されること</b>と、<b>一方を実行しても run の状態が
     * SUCCEEDED のまま（＝確定の前提が満たされない）こと</b>を検証する。
     */
    @Nested
    @DisplayName("7. 2段攻撃（目視確認→確定）が成立しない")
    class TwoStepAttack {

        @Test
        @DisplayName("別scope ADMIN: 第1段（目視確認）は404で弾かれ、runは SUCCEEDED のまま")
        void 第1段が弾かれrun状態が変わらない() throws Exception {
            setAuth(adminTeamBId);
            mockMvc.perform(post("/api/v1/shifts/assignment-runs/{runId}/confirm-visual-review", succeededRunAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(Map.of("note", "乗っ取り"))))
                    .andExpect(status().isNotFound());

            // 認可で弾かれた後は永続化コンテキストを捨てて DB の実状態を読み直す
            // （flush は呼ばない。拒否された tx は rollbackOnly のため書き戻さない）。
            em.clear();
            ShiftAssignmentRunEntity after = runRepository.findById(succeededRunAId).orElseThrow();
            org.assertj.core.api.Assertions.assertThat(after.getStatus())
                    .as("目視確認が弾かれたので CONFIRMED に昇格していないこと")
                    .isEqualTo(ShiftAssignmentRunStatus.SUCCEEDED);
            org.assertj.core.api.Assertions.assertThat(after.getVisualReviewConfirmedBy())
                    .as("越境ユーザーが確認者として記録されていないこと")
                    .isNull();
        }

        @Test
        @DisplayName("別scope ADMIN: 第2段（確定）も独立に404で弾かれ、割当は PROPOSED のまま（存在オラクル是正 W2）")
        void 第2段も独立に弾かれ割当が確定しない() throws Exception {
            setAuth(adminTeamBId);
            mockMvc.perform(post("/api/v1/shifts/schedules/{id}/auto-assign/confirm", scheduleAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(confirmBody(confirmedRunAId))))
                    .andExpect(status().isNotFound());

            em.clear();
            ShiftAssignmentEntity after = assignmentRepository.findById(proposedAssignmentAId).orElseThrow();
            org.assertj.core.api.Assertions.assertThat(after.getStatus())
                    .as("確定が弾かれたので PROPOSED のままであること")
                    .isEqualTo(ShiftAssignmentStatus.PROPOSED);
        }

        @Test
        @DisplayName("非ADMINメンバー: 2段とも弾かれる（403/404の撃ち分けは経路仕様どおり）")
        void 非ADMINメンバーも2段とも弾かれる() throws Exception {
            setAuth(memberTeamAId);
            mockMvc.perform(post("/api/v1/shifts/assignment-runs/{runId}/confirm-visual-review", succeededRunAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(Map.of("note", "昇格試行"))))
                    .andExpect(status().isNotFound());

            mockMvc.perform(post("/api/v1/shifts/schedules/{id}/auto-assign/confirm", scheduleAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(confirmBody(confirmedRunAId))))
                    .andExpect(status().isNotFound());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 8. 存在オラクル是正 W2 補完（AC-1 message / AC-3 / AC-9 / AC-10 / AC-11）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("8. 存在オラクル是正 W2 補完")
    class OracleCompletion {

        private static final List<String> KINDS =
                List.of("run", "confirm", "revoke", "runs", "detail", "visual");

        /** kind ごとに「対象ID」を差し替えて叩く（run/runs はスケジュールID、他は runId）。 */
        private MvcResult call(String kind, Long id) throws Exception {
            return switch (kind) {
                case "run" -> mockMvc.perform(post("/api/v1/shifts/schedules/{id}/auto-assign", id)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                Map.of("strategy", AssignmentStrategyType.GREEDY_V1.name())))).andReturn();
                case "runs" -> mockMvc.perform(
                        get("/api/v1/shifts/schedules/{id}/assignment-runs", id)).andReturn();
                case "confirm" -> mockMvc.perform(
                        post("/api/v1/shifts/schedules/{id}/auto-assign/confirm", scheduleAId)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(objectMapper.writeValueAsString(confirmBody(id)))).andReturn();
                case "revoke" -> mockMvc.perform(delete("/api/v1/shifts/schedules/{id}/auto-assign", scheduleAId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(String.valueOf(id))).andReturn();
                case "detail" -> mockMvc.perform(get("/api/v1/shifts/assignment-runs/{id}", id)).andReturn();
                default -> mockMvc.perform(
                        post("/api/v1/shifts/assignment-runs/{id}/confirm-visual-review", id)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(objectMapper.writeValueAsString(Map.of("note", "x")))).andReturn();
            };
        }

        private Long realId(String kind) {
            return switch (kind) {
                case "run", "runs" -> scheduleAId;
                case "confirm" -> confirmedRunAId;
                case "revoke", "visual" -> revokableRunAId;
                default -> confirmedRunAId;
            };
        }

        @Test
        @DisplayName("AC-1: 越境（別scope ADMIN・非メンバー）の実在IDと不在IDで status・code・message が一致（全EP）")
        void AC1_全EPでstatusとcodeとmessageが一致() throws Exception {
            for (Long actor : List.of(adminTeamBId, outsiderId)) {
                for (String kind : KINDS) {
                    setAuth(actor);
                    assertSameError(call(kind, realId(kind)), call(kind, 999_999_999L));
                }
            }
        }

        @Test
        @DisplayName("AC-2/AC-1: 同チームの非ADMINメンバーは、管理EP（実行）は403、未公開（DRAFT）の履歴一覧は不在と同じ404（CMP-260905-1630 で 403 から反転）、run を指す EP（確定・破棄・詳細・目視確認）は不在と同じ404")
        void AC2_同チーム非ADMINの応答() throws Exception {
            setAuth(memberTeamAId);
            org.assertj.core.api.Assertions.assertThat(call("run", realId("run")).getResponse().getStatus())
                    .as("run").isEqualTo(403);
            // scheduleA は DRAFT（未公開）。閲覧権限の無い一般メンバーには不在と同じ応答で存在を隠す。
            assertSameError(call("runs", realId("runs")), call("runs", 999_999_999L));
            for (String kind : List.of("confirm", "revoke", "detail", "visual")) {
                assertSameError(call(kind, realId(kind)), call(kind, 999_999_999L));
            }
        }

        @Test
        @DisplayName("AC-10: ID 境界値（0・-1・Long.MAX_VALUE）は不在IDと同じ応答（全EP）")
        void AC10_ID境界値は不在IDと同じ応答() throws Exception {
            setAuth(adminTeamBId);
            for (String kind : KINDS) {
                MvcResult absent = call(kind, 999_999_999L);
                for (Long id : List.of(0L, -1L, Long.MAX_VALUE)) {
                    assertSameError(call(kind, id), absent);
                }
            }
        }

        @Test
        @DisplayName("AC-9/AC-10: confirm の runId 省略・数値でないパスIDは400（500にならない）")
        void AC9_AC10_省略と非数値は400() throws Exception {
            setAuth(adminTeamBId);
            mockMvc.perform(post("/api/v1/shifts/schedules/{id}/auto-assign/confirm", scheduleAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(Map.of(
                                    "assignmentIds", List.of(proposedAssignmentAId), "scheduleVersion", 0))))
                    .andExpect(status().isBadRequest());
            mockMvc.perform(get("/api/v1/shifts/assignment-runs/{id}", "abc"))
                    .andExpect(status().isBadRequest());
        }

        @Test
        @DisplayName("AC-3（CMP-261125-2114 で改訂）: user_roles のみの ADMIN（在籍なし）は管理できず、在籍の無い所属者として同チーム非管理者と同じ応答（実行・一覧は403、run を指す EP は不在と同じ404）")
        void AC3_userRolesOnlyAdmin() throws Exception {
            setAuth(userRolesOnlyAdminAId);
            for (String kind : List.of("run", "runs")) {
                org.assertj.core.api.Assertions.assertThat(call(kind, realId(kind)).getResponse().getStatus())
                        .as(kind).isEqualTo(403);
            }
            for (String kind : List.of("confirm", "revoke", "detail", "visual")) {
                assertSameError(call(kind, realId(kind)), call(kind, 999_999_999L));
            }
        }

        @Test
        @DisplayName("AC-5（CMP-261125-2114 で改訂）: チームロールを持たない SYSTEM_ADMIN は通らず、部外者と同じ 404")
        void AC5_systemAdminは短絡で通らない() throws Exception {
            setAuth(systemAdminId);
            org.assertj.core.api.Assertions.assertThat(call("runs", scheduleAId).getResponse().getStatus())
                    .isEqualTo(404);
            org.assertj.core.api.Assertions.assertThat(call("detail", confirmedRunAId).getResponse().getStatus())
                    .isEqualTo(404);
        }

        @Test
        @DisplayName("AC-11: 越境で404にした書込み（run・confirm・revoke・visual）は DB を一切変えない")
        void AC11_越境書込でDB不変() throws Exception {
            long runsBefore = runRepository.count();
            long assignmentsBefore = assignmentRepository.count();
            setAuth(adminTeamBId);
            for (String kind : List.of("run", "confirm", "revoke", "visual")) {
                call(kind, realId(kind));
            }
            em.flush();
            em.clear();
            org.assertj.core.api.Assertions.assertThat(runRepository.count()).isEqualTo(runsBefore);
            org.assertj.core.api.Assertions.assertThat(assignmentRepository.count()).isEqualTo(assignmentsBefore);
            org.assertj.core.api.Assertions.assertThat(
                    runRepository.findById(revokableRunAId).orElseThrow().getStatus())
                    .isEqualTo(ShiftAssignmentRunStatus.SUCCEEDED);
            org.assertj.core.api.Assertions.assertThat(
                    assignmentRepository.findById(proposedAssignmentAId).orElseThrow().getStatus())
                    .isEqualTo(ShiftAssignmentStatus.PROPOSED);
        }
    }

    /** AC-1: status・error.code・error.message の3つすべてが一致すること。 */
    private static void assertSameError(MvcResult crossTeam, MvcResult absent) throws Exception {
        String a = crossTeam.getResponse().getContentAsString();
        String b = absent.getResponse().getContentAsString();
        org.assertj.core.api.Assertions.assertThat(crossTeam.getResponse().getStatus())
                .isEqualTo(absent.getResponse().getStatus());
        org.assertj.core.api.Assertions.assertThat((String) JsonPath.read(a, "$.error.code"))
                .isEqualTo(JsonPath.read(b, "$.error.code"));
        org.assertj.core.api.Assertions.assertThat((String) JsonPath.read(a, "$.error.message"))
                .isEqualTo(JsonPath.read(b, "$.error.message"));
    }

    // ═════════════════════════════════════════════════════════════════════
    // ヘルパー
    // ═════════════════════════════════════════════════════════════════════

    private Map<String, Object> confirmBody(Long runId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("runId", runId);
        body.put("assignmentIds", List.of(proposedAssignmentAId));
        body.put("scheduleVersion", 0);
        return body;
    }

    private void setAuth(Long userId) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(userId.toString(), null, List.of()));
    }

    private Long insertSchedule(Long teamId, String title, Long createdBy) {
        return scheduleRepository.save(ShiftScheduleEntity.builder()
                .teamId(teamId)
                .title(title)
                .periodType(ShiftPeriodType.WEEKLY)
                .startDate(LocalDate.of(2026, 3, 1))
                .endDate(LocalDate.of(2026, 3, 7))
                .status(ShiftScheduleStatus.DRAFT)
                .createdBy(createdBy)
                .build()).getId();
    }

    private Long insertRun(Long scheduleId, ShiftAssignmentRunStatus status, Long triggeredBy) {
        return runRepository.save(ShiftAssignmentRunEntity.builder()
                .scheduleId(scheduleId)
                .strategy(AssignmentStrategyType.GREEDY_V1)
                .status(status)
                .triggeredBy(triggeredBy)
                .slotsTotal(1)
                .slotsFilled(0)
                .build()).getId();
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
                                + "VALUES (:email, :emailLookup, 'WAVE7', 'テスト', 'WAVE7 テスト', 'ACTIVE', "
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
