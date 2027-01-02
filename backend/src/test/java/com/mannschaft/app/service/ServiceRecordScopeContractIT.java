package com.mannschaft.app.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.common.storage.PresignedUploadResult;
import com.mannschaft.app.common.storage.R2StorageService;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.service.entity.ServiceRecordEntity;
import com.mannschaft.app.service.entity.ServiceRecordSettingsEntity;
import com.mannschaft.app.service.repository.ServiceRecordRepository;
import com.mannschaft.app.service.repository.ServiceRecordSettingsRepository;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.hamcrest.Matchers.hasItem;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 認可根治戦役 Wave 2 トランシェ2A #6 — service ドメイン（要配慮個人情報：ケア・福祉記録）
 * API 契約テスト（試練 / red 先行）。
 *
 * <p>正本: {@code .claude/campaigns/2026-07-10-authz-idor-audit.md} トランシェ2A #6。
 * {@code ServiceRecordController}/{@code ServiceRecordService} は認可（{@code AccessControlService}）が
 * 一切敷設されておらず、teamId を跨いだ IDOR（BOLA）が成立する状態だった。</p>
 *
 * <p>金型: {@code TeamAdvertiserScopeContractIT}（{@code @AutoConfigureMockMvc(addFilters=false)} +
 * 実 MySQL + 手動 SecurityContext）・{@code MemberPaymentAuthzIntegrationTest}（{@code MembershipTestHelper}
 * 経由の user_roles/memberships seed）。Spring Security フィルタは無効化するが、越境 403 は
 * {@code AccessControlService.checkMembership}/{@code checkAdminOrAbove} のアプリケーション層例外
 * （{@code COMMON_002} → 403）として発生するためフィルタ無効でも検証できる。</p>
 *
 * <p><b>4象限</b>: 非メンバー（outsider）/ 別 scope ADMIN（teamB の ADMIN が teamA へアクセス）/
 * 非 ADMIN メンバー（memberA）/ 正当 ADMIN（adminA）。閲覧系は checkMembership、変更系は
 * checkAdminOrAbove を期待する。get/update/confirm/delete/duplicate/reactions/attachments は
 * {@code findByIdAndTeamId} で id と teamId を紐付けたうえで entity 由来 teamId を認可に使うため、
 * 「teamB ADMIN が teamA の recordId を teamA の URL で叩く」越境も 403 になることを検証する（BOLA）。</p>
 */
@AutoConfigureMockMvc(addFilters = false)
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("service ドメイン（サービス履歴）認可契約テスト（試練）")
class ServiceRecordScopeContractIT extends AbstractMySqlIntegrationTest {

    @Autowired private PlatformTransactionManager transactionManager;
    private final List<TeamOrgFixtureHelper.CommittedTeam> committedTeams = new ArrayList<>();

    @AfterEach
    void cleanCommittedTeams() {
        SecurityContextHolder.clearContext();
        committedTeams.forEach(team -> team.rollbackAndDelete(transactionManager, em));
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private ServiceRecordRepository serviceRecordRepository;

    @Autowired
    private ServiceRecordSettingsRepository serviceRecordSettingsRepository;

    @MockitoBean
    private R2StorageService r2StorageService;

    @PersistenceContext
    private EntityManager em;

    private Long teamAId;
    private Long teamBId;
    private Long adminAId;   // TEAM A の ADMIN（正当）
    private Long adminBId;   // TEAM B の ADMIN（別 scope の越境攻撃者）
    private Long memberAId;  // TEAM A の非 ADMIN メンバー
    private Long outsiderId; // どこにも所属しない非メンバー

    private Long recordAId;      // TEAM A のサービス記録（DRAFT）
    private Long confirmedRecordAId; // TEAM A のサービス記録（CONFIRMED・履歴/CSV/サマリー用）
    private Long recordBId;      // TEAM B のサービス記録（DRAFT・設定行未作成）

    @BeforeEach
    void setUp() {
        teamAId = insertTeam("SVCAUTHZ チームA");
        teamBId = insertTeam("SVCAUTHZ チームB");

        adminAId = insertUser("svcauthz-admin-a@example.com");
        adminBId = insertUser("svcauthz-admin-b@example.com");
        memberAId = insertUser("svcauthz-member-a@example.com");
        outsiderId = insertUser("svcauthz-outsider@example.com");

        // ADMIN 判定（checkAdminOrAbove → resolveEffectiveRoleName）は user_roles を見るが、
        // 所属判定（checkMembership → isMember）は memberships テーブルのみを見る（別系統）。
        // 実運用の ADMIN は「先にメンバーとして加入 → 後で ADMIN に昇格」が通常経路のため、
        // ADMIN ユーザーにも memberships 行を張る（RepairPlanAuthorizationMatrixTest 踏襲）。
        MembershipTestHelper.insertMembership(em, adminAId, ScopeType.TEAM, teamAId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, adminAId, "ADMIN", teamAId, null);
        MembershipTestHelper.insertMembership(em, adminBId, ScopeType.TEAM, teamBId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, adminBId, "ADMIN", teamBId, null);
        MembershipTestHelper.insertMembership(em, memberAId, ScopeType.TEAM, teamAId, RoleKind.MEMBER);
        // outsiderId はどのチームにも所属させない。

        ServiceRecordEntity draft = serviceRecordRepository.save(ServiceRecordEntity.builder()
                .teamId(teamAId)
                .memberUserId(memberAId)
                .staffUserId(adminAId)
                .serviceDate(LocalDate.now())
                .title("SVCAUTHZ 記録（下書き）")
                .durationMinutes(30)
                .status(ServiceRecordStatus.DRAFT)
                .build());
        recordAId = draft.getId();

        ServiceRecordEntity confirmed = serviceRecordRepository.save(ServiceRecordEntity.builder()
                .teamId(teamAId)
                .memberUserId(memberAId)
                .staffUserId(adminAId)
                .serviceDate(LocalDate.now())
                .title("SVCAUTHZ 記録（確定済み）")
                .durationMinutes(45)
                .status(ServiceRecordStatus.CONFIRMED)
                .build());
        confirmedRecordAId = confirmed.getId();

        // teamB は SERVICE_RECORD_021（SETTINGS_NOT_FOUND）検証用に設定行をあえて作らない。
        ServiceRecordEntity draftB = serviceRecordRepository.save(ServiceRecordEntity.builder()
                .teamId(teamBId)
                .memberUserId(adminBId)
                .staffUserId(adminBId)
                .serviceDate(LocalDate.now())
                .title("SVCAUTHZ 記録（teamB・設定未作成）")
                .durationMinutes(30)
                .status(ServiceRecordStatus.DRAFT)
                .build());
        recordBId = draftB.getId();

        serviceRecordSettingsRepository.save(ServiceRecordSettingsEntity.builder()
                .teamId(teamAId)
                .isDashboardEnabled(true)
                .isReactionEnabled(true)
                .build());

        em.flush();
        em.clear();

        given(r2StorageService.generateUploadUrl(anyString(), anyString(), any(Duration.class)))
                .willReturn(new PresignedUploadResult(
                        "https://r2.example.com/upload-dummy", "service-records/dummy-key", 600L));
    }

    // ═════════════════════════════════════════════════════════════════════
    // 1. 一覧（閲覧系: checkMembership）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("1. GET /teams/{teamId}/service-records（一覧）")
    class ListRecords {

        @Test
        @DisplayName("非メンバーは403")
        void 非メンバーは403() throws Exception {
            setAuth(outsiderId);
            mockMvc.perform(get("/api/v1/teams/{teamId}/service-records", teamAId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("別scope ADMIN（teamBのADMIN）は403")
        void 別scopeADMINは403() throws Exception {
            setAuth(adminBId);
            mockMvc.perform(get("/api/v1/teams/{teamId}/service-records", teamAId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("非ADMINメンバーは200")
        void 非ADMINメンバーは200() throws Exception {
            setAuth(memberAId);
            mockMvc.perform(get("/api/v1/teams/{teamId}/service-records", teamAId))
                    .andExpect(status().isOk());
        }

        @Test
        @DisplayName("正当ADMINは200")
        void 正当ADMINは200() throws Exception {
            setAuth(adminAId);
            mockMvc.perform(get("/api/v1/teams/{teamId}/service-records", teamAId))
                    .andExpect(status().isOk());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 2. 作成（変更系: checkAdminOrAbove）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("2. POST /teams/{teamId}/service-records（作成）")
    class CreateRecord {

        @Test
        @DisplayName("非メンバーは403")
        void 非メンバーは403() throws Exception {
            setAuth(outsiderId);
            mockMvc.perform(post("/api/v1/teams/{teamId}/service-records", teamAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(createBody())))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("別scope ADMINは403")
        void 別scopeADMINは403() throws Exception {
            setAuth(adminBId);
            mockMvc.perform(post("/api/v1/teams/{teamId}/service-records", teamAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(createBody())))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("非ADMINメンバーは403")
        void 非ADMINメンバーは403() throws Exception {
            setAuth(memberAId);
            mockMvc.perform(post("/api/v1/teams/{teamId}/service-records", teamAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(createBody())))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("正当ADMINは201")
        void 正当ADMINは201() throws Exception {
            setAuth(adminAId);
            mockMvc.perform(post("/api/v1/teams/{teamId}/service-records", teamAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(createBody())))
                    .andExpect(status().isCreated());
        }

        private Map<String, Object> createBody() {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("memberUserId", memberAId);
            body.put("serviceDate", LocalDate.now().toString());
            body.put("title", "新規記録");
            return body;
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 3. 詳細取得（閲覧系・entity由来: checkMembership）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("3. GET /teams/{teamId}/service-records/{id}（詳細）")
    class GetRecord {

        @Test
        @DisplayName("非メンバーは403")
        void 非メンバーは403() throws Exception {
            setAuth(outsiderId);
            mockMvc.perform(get("/api/v1/teams/{teamId}/service-records/{id}", teamAId, recordAId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("別scope ADMIN（teamBのADMINがteamAのURLを叩く越境）は403")
        void 別scopeADMINは403() throws Exception {
            setAuth(adminBId);
            mockMvc.perform(get("/api/v1/teams/{teamId}/service-records/{id}", teamAId, recordAId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("非ADMINメンバーは、共有が有効なチームの本人の確定済みの記録なら200・下書きは404（F07.1 §5 メンバー閲覧制限）")
        void 非ADMINメンバーは本人の確定済みだけ200() throws Exception {
            setAuth(memberAId);
            mockMvc.perform(get("/api/v1/teams/{teamId}/service-records/{id}", teamAId, confirmedRecordAId))
                    .andExpect(status().isOk());
            mockMvc.perform(get("/api/v1/teams/{teamId}/service-records/{id}", teamAId, recordAId))
                    .andExpect(status().isNotFound());
        }

        @Test
        @DisplayName("正当ADMINは200")
        void 正当ADMINは200() throws Exception {
            setAuth(adminAId);
            mockMvc.perform(get("/api/v1/teams/{teamId}/service-records/{id}", teamAId, recordAId))
                    .andExpect(status().isOk());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 4. 更新（変更系・entity由来: checkAdminOrAbove）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("4. PUT /teams/{teamId}/service-records/{id}（更新）")
    class UpdateRecord {

        @Test
        @DisplayName("非ADMINメンバーは403")
        void 非ADMINメンバーは403() throws Exception {
            setAuth(memberAId);
            mockMvc.perform(put("/api/v1/teams/{teamId}/service-records/{id}", teamAId, recordAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(updateBody())))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("別scope ADMIN（teamBのADMINがteamAの記録を更新しようとする越境）は403")
        void 別scopeADMINは403() throws Exception {
            setAuth(adminBId);
            mockMvc.perform(put("/api/v1/teams/{teamId}/service-records/{id}", teamAId, recordAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(updateBody())))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("正当ADMINは200")
        void 正当ADMINは200() throws Exception {
            setAuth(adminAId);
            mockMvc.perform(put("/api/v1/teams/{teamId}/service-records/{id}", teamAId, recordAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(updateBody())))
                    .andExpect(status().isOk());
        }

        private Map<String, Object> updateBody() {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("memberUserId", memberAId);
            body.put("serviceDate", LocalDate.now().toString());
            body.put("title", "更新後タイトル");
            return body;
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 5. 確定（変更系・entity由来: checkAdminOrAbove）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("5. PATCH /teams/{teamId}/service-records/{id}/confirm（確定）")
    class ConfirmRecord {

        @Test
        @DisplayName("非ADMINメンバーは403")
        void 非ADMINメンバーは403() throws Exception {
            setAuth(memberAId);
            mockMvc.perform(patch("/api/v1/teams/{teamId}/service-records/{id}/confirm", teamAId, recordAId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("別scope ADMINは403")
        void 別scopeADMINは403() throws Exception {
            setAuth(adminBId);
            mockMvc.perform(patch("/api/v1/teams/{teamId}/service-records/{id}/confirm", teamAId, recordAId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("正当ADMINは200")
        void 正当ADMINは200() throws Exception {
            setAuth(adminAId);
            mockMvc.perform(patch("/api/v1/teams/{teamId}/service-records/{id}/confirm", teamAId, recordAId))
                    .andExpect(status().isOk());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 6. 削除（変更系・entity由来: checkAdminOrAbove）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("6. DELETE /teams/{teamId}/service-records/{id}（削除）")
    class DeleteRecord {

        @Test
        @DisplayName("非ADMINメンバーは403")
        void 非ADMINメンバーは403() throws Exception {
            setAuth(memberAId);
            mockMvc.perform(delete("/api/v1/teams/{teamId}/service-records/{id}", teamAId, recordAId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("別scope ADMINは403")
        void 別scopeADMINは403() throws Exception {
            setAuth(adminBId);
            mockMvc.perform(delete("/api/v1/teams/{teamId}/service-records/{id}", teamAId, recordAId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("正当ADMINは204")
        void 正当ADMINは204() throws Exception {
            setAuth(adminAId);
            mockMvc.perform(delete("/api/v1/teams/{teamId}/service-records/{id}", teamAId, recordAId))
                    .andExpect(status().isNoContent());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 7. 複製（変更系・entity由来: checkAdminOrAbove）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("7. POST /teams/{teamId}/service-records/{id}/duplicate（複製）")
    class DuplicateRecord {

        @Test
        @DisplayName("非ADMINメンバーは403")
        void 非ADMINメンバーは403() throws Exception {
            setAuth(memberAId);
            mockMvc.perform(post("/api/v1/teams/{teamId}/service-records/{id}/duplicate", teamAId, recordAId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("別scope ADMINは403")
        void 別scopeADMINは403() throws Exception {
            setAuth(adminBId);
            mockMvc.perform(post("/api/v1/teams/{teamId}/service-records/{id}/duplicate", teamAId, recordAId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("正当ADMINは201")
        void 正当ADMINは201() throws Exception {
            setAuth(adminAId);
            mockMvc.perform(post("/api/v1/teams/{teamId}/service-records/{id}/duplicate", teamAId, recordAId))
                    .andExpect(status().isCreated());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 8. メンバー履歴一覧・サマリー（閲覧系: checkMembership）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("8. GET /teams/{teamId}/members/{userId}/service-history（+summary）")
    class MemberHistory {

        @Test
        @DisplayName("非メンバーは履歴一覧403")
        void 非メンバーは履歴一覧403() throws Exception {
            setAuth(outsiderId);
            mockMvc.perform(get("/api/v1/teams/{teamId}/members/{userId}/service-history", teamAId, memberAId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("別scope ADMINは履歴一覧403")
        void 別scopeADMINは履歴一覧403() throws Exception {
            setAuth(adminBId);
            mockMvc.perform(get("/api/v1/teams/{teamId}/members/{userId}/service-history", teamAId, memberAId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("正当ADMINは履歴一覧200")
        void 正当ADMINは履歴一覧200() throws Exception {
            setAuth(adminAId);
            mockMvc.perform(get("/api/v1/teams/{teamId}/members/{userId}/service-history", teamAId, memberAId))
                    .andExpect(status().isOk());
        }

        @Test
        @DisplayName("非メンバーはサマリー403")
        void 非メンバーはサマリー403() throws Exception {
            setAuth(outsiderId);
            mockMvc.perform(get("/api/v1/teams/{teamId}/members/{userId}/service-history/summary",
                            teamAId, memberAId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("正当ADMINはサマリー200")
        void 正当ADMINはサマリー200() throws Exception {
            setAuth(adminAId);
            mockMvc.perform(get("/api/v1/teams/{teamId}/members/{userId}/service-history/summary",
                            teamAId, memberAId))
                    .andExpect(status().isOk());
        }

        // ── CMP-261227-0023: months は 1〜24 ──────────────────────────────

        @Test
        @DisplayName("AC-1: months=1 は200で月別集計が1件")
        void AC1_下限は200() throws Exception {
            setAuth(adminAId);
            performSummary(teamAId, "1")
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.monthlyCounts.length()").value(1));
        }

        @Test
        @DisplayName("AC-2: months=24 は200で月別集計が24件")
        void AC2_上限は200() throws Exception {
            setAuth(adminAId);
            performSummary(teamAId, "24")
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.monthlyCounts.length()").value(24));
        }

        @ParameterizedTest(name = "months={0}")
        @ValueSource(strings = {"0", "-1", "25"})
        @DisplayName("AC-3: 範囲外の months は400（COMMON_001・field=months）")
        void AC3_範囲外は400(String months) throws Exception {
            setAuth(adminAId);
            performSummary(teamAId, months)
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error.code").value("COMMON_001"))
                    .andExpect(jsonPath("$.error.fieldErrors[*].field", hasItem("months")));
        }

        @Test
        @DisplayName("AC-4: 上限を大きく超える months=1200 は400")
        void AC4_大きく超える値は400() throws Exception {
            setAuth(adminAId);
            // 検証が外れてもテストJVMを巻き込まず失敗するよう、int の最大値は使わない
            performSummary(teamAId, "1200")
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error.code").value("COMMON_001"))
                    .andExpect(jsonPath("$.error.fieldErrors[*].field", hasItem("months")));
        }

        @Test
        @DisplayName("AC-5: months 省略は既定の6件")
        void AC5_省略は6件() throws Exception {
            setAuth(adminAId);
            mockMvc.perform(get("/api/v1/teams/{teamId}/members/{userId}/service-history/summary",
                            teamAId, memberAId))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.monthlyCounts.length()").value(6));
        }

        @Test
        @DisplayName("AC-5: months= （空）は既定の6件")
        void AC5_空は6件() throws Exception {
            setAuth(adminAId);
            performSummary(teamAId, "")
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.monthlyCounts.length()").value(6));
        }

        @ParameterizedTest(name = "months={0}")
        @ValueSource(strings = {"abc", "2147483648"})
        @DisplayName("AC-6: int に変換できない months は400")
        void AC6_変換できない値は400(String months) throws Exception {
            setAuth(adminAId);
            performSummary(teamAId, months)
                    .andExpect(status().isBadRequest());
        }

        @Test
        @DisplayName("AC-7: 非メンバーは範囲内の months=24 でも403")
        void AC7_非メンバーは403() throws Exception {
            setAuth(outsiderId);
            performSummary(teamAId, "24")
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("AC-7: 非メンバーの months=25 は存在しないチームと同じ400（チームの有無が漏れない）")
        void AC7_範囲外はチームの有無によらず400() throws Exception {
            setAuth(outsiderId);
            for (Long teamId : List.of(teamAId, Long.MAX_VALUE)) {
                performSummary(teamId, "25")
                        .andExpect(status().isBadRequest())
                        .andExpect(jsonPath("$.error.code").value("COMMON_001"));
            }
        }

        private ResultActions performSummary(Long teamId, String months) throws Exception {
            return mockMvc.perform(get("/api/v1/teams/{teamId}/members/{userId}/service-history/summary",
                    teamId, memberAId).param("months", months));
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 9. リアクション（checkMembership + 既存の本人確認）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("9. POST/DELETE /teams/{teamId}/service-records/{id}/reactions")
    class Reactions {

        @Test
        @DisplayName("非メンバーがリアクション追加→403")
        void 非メンバーは追加403() throws Exception {
            setAuth(outsiderId);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("reactionType", "LIKE");
            mockMvc.perform(post("/api/v1/teams/{teamId}/service-records/{id}/reactions", teamAId, recordAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(body)))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("別scope ADMINがリアクション追加→403")
        void 別scopeADMINは追加403() throws Exception {
            setAuth(adminBId);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("reactionType", "LIKE");
            mockMvc.perform(post("/api/v1/teams/{teamId}/service-records/{id}/reactions", teamAId, recordAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(body)))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("本人（記録のmemberUserId本人）は201")
        void 本人は201() throws Exception {
            setAuth(memberAId);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("reactionType", "LIKE");
            mockMvc.perform(post("/api/v1/teams/{teamId}/service-records/{id}/reactions", teamAId, recordAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(body)))
                    .andExpect(status().isCreated());
        }

        @Test
        @DisplayName("非メンバーがリアクション削除→403")
        void 非メンバーは削除403() throws Exception {
            setAuth(outsiderId);
            mockMvc.perform(delete("/api/v1/teams/{teamId}/service-records/{id}/reactions", teamAId, recordAId))
                    .andExpect(status().isForbidden());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 10. 添付ファイル（変更系: checkAdminOrAbove）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("10. 添付ファイル upload-url / register / delete")
    class Attachments {

        @Test
        @DisplayName("非ADMINメンバーはアップロードURL発行403")
        void 非ADMINメンバーはアップロードURL発行403() throws Exception {
            setAuth(memberAId);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("fileName", "test.jpg");
            body.put("contentType", "image/jpeg");
            body.put("fileSize", 1000);
            mockMvc.perform(post(
                            "/api/v1/teams/{teamId}/service-records/{id}/attachments/upload-url", teamAId, recordAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(body)))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("別scope ADMINはアップロードURL発行403")
        void 別scopeADMINはアップロードURL発行403() throws Exception {
            setAuth(adminBId);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("fileName", "test.jpg");
            body.put("contentType", "image/jpeg");
            body.put("fileSize", 1000);
            mockMvc.perform(post(
                            "/api/v1/teams/{teamId}/service-records/{id}/attachments/upload-url", teamAId, recordAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(body)))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("非ADMINメンバーは添付登録403")
        void 非ADMINメンバーは添付登録403() throws Exception {
            setAuth(memberAId);
            mockMvc.perform(post("/api/v1/teams/{teamId}/service-records/{id}/attachments", teamAId, recordAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(attachmentBody())))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("正当ADMINは添付登録201")
        void 正当ADMINは添付登録201() throws Exception {
            setAuth(adminAId);
            String fileKey = presignAttachmentFileKey();
            mockMvc.perform(post("/api/v1/teams/{teamId}/service-records/{id}/attachments", teamAId, recordAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(attachmentBody(fileKey))))
                    .andExpect(status().isCreated());
        }

        @Test
        @DisplayName("非ADMINメンバーは添付削除403")
        void 非ADMINメンバーは添付削除403() throws Exception {
            setAuth(memberAId);
            mockMvc.perform(delete("/api/v1/teams/{teamId}/service-records/{id}/attachments/{aid}",
                            teamAId, recordAId, 999L))
                    .andExpect(status().isForbidden());
        }

        private Map<String, Object> attachmentBody() {
            return attachmentBody("service-records/test/key.jpg");
        }

        private Map<String, Object> attachmentBody(String fileKey) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("fileKey", fileKey);
            body.put("fileName", "test.jpg");
            body.put("contentType", "image/jpeg");
            body.put("fileSize", 1000);
            return body;
        }

        private String presignAttachmentFileKey() throws Exception {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("fileName", "test.jpg");
            body.put("contentType", "image/jpeg");
            body.put("fileSize", 1000);
            String response = mockMvc.perform(post(
                            "/api/v1/teams/{teamId}/service-records/{id}/attachments/upload-url",
                            teamAId, recordAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(body)))
                    .andExpect(status().isOk())
                    .andReturn()
                    .getResponse()
                    .getContentAsString();
            return objectMapper.readTree(response).path("data").path("fileKey").asText();
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 11. CSVエクスポート（閲覧系: checkMembership）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("11. GET /teams/{teamId}/service-records/export（CSV）")
    class ExportCsv {

        @Test
        @DisplayName("非メンバーは403")
        void 非メンバーは403() throws Exception {
            setAuth(outsiderId);
            mockMvc.perform(get("/api/v1/teams/{teamId}/service-records/export", teamAId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("別scope ADMINは403")
        void 別scopeADMINは403() throws Exception {
            setAuth(adminBId);
            mockMvc.perform(get("/api/v1/teams/{teamId}/service-records/export", teamAId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("正当ADMINは200")
        void 正当ADMINは200() throws Exception {
            setAuth(adminAId);
            mockMvc.perform(get("/api/v1/teams/{teamId}/service-records/export", teamAId))
                    .andExpect(status().isOk());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 12. 認可Wave6ロットD追補: SERVICE_RECORD_001/004/010/013/014/015 の
    //     HTTP ステータス契約（GlobalExceptionHandler.ERROR_CODE_STATUS_MAP 登録の裏取り）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("12. ロットDステータス契約（RECORD_NOT_FOUND/ATTACHMENT_NOT_FOUND/ALREADY_CONFIRMED/NOT_OWN_RECORD）")
    class LotDStatusContract {

        @Test
        @DisplayName("teamBのURLでteamAのrecordIdを叩く越境（BOLA）はRECORD_NOT_FOUNDで404（IDOR秘匿）")
        void teamB越境でrecordId不一致は404() throws Exception {
            setAuth(adminBId);
            // teamBId のADMIN が自スコープの teamBId パスで、teamA所属の recordAId を指定する。
            // findByIdAndTeamId(recordAId, teamBId) はヒットしないため RECORD_NOT_FOUND → 404 で秘匿する。
            mockMvc.perform(get("/api/v1/teams/{teamId}/service-records/{id}", teamBId, recordAId))
                    .andExpect(status().isNotFound());
        }

        @Test
        @DisplayName("存在しないrecordIdはRECORD_NOT_FOUNDで404")
        void 存在しないrecordIdは404() throws Exception {
            setAuth(adminAId);
            mockMvc.perform(get("/api/v1/teams/{teamId}/service-records/{id}", teamAId, 9_999_999L))
                    .andExpect(status().isNotFound());
        }

        @Test
        @DisplayName("確定済み記録の再確定はALREADY_CONFIRMEDで409")
        void 確定済み記録の再確定は409() throws Exception {
            setAuth(adminAId);
            mockMvc.perform(patch("/api/v1/teams/{teamId}/service-records/{id}/confirm",
                            teamAId, confirmedRecordAId))
                    .andExpect(status().isConflict());
        }

        @Test
        @DisplayName("存在しない添付IDの削除はATTACHMENT_NOT_FOUNDで404")
        void 存在しない添付IDの削除は404() throws Exception {
            setAuth(adminAId);
            mockMvc.perform(delete("/api/v1/teams/{teamId}/service-records/{id}/attachments/{aid}",
                            teamAId, recordAId, 999L))
                    .andExpect(status().isNotFound());
        }

        @Test
        @DisplayName("本人以外（記録のmemberUserId本人でない）のリアクションはNOT_OWN_RECORDで403")
        void 本人以外のリアクションは403() throws Exception {
            // recordAId の memberUserId は memberAId。adminA は同チームのADMINだが本人ではない。
            setAuth(adminAId);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("reactionType", "LIKE");
            mockMvc.perform(post("/api/v1/teams/{teamId}/service-records/{id}/reactions", teamAId, recordAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(body)))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("service_record_settings行が未作成のチームでのリアクションはSETTINGS_NOT_FOUNDで404")
        void 設定未作成チームのリアクションは404() throws Exception {
            // adminB は teamB の ADMIN 兼メンバー。recordBId は adminB 自身の記録だが、
            // teamB には service_record_settings 行を作っていない（設定未作成 → 404）。
            setAuth(adminBId);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("reactionType", "LIKE");
            mockMvc.perform(post("/api/v1/teams/{teamId}/service-records/{id}/reactions", teamBId, recordBId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(body)))
                    .andExpect(status().isNotFound());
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
                                + "VALUES (:email, :emailLookup, 'SVCAUTHZ', 'テスト', 'SVCAUTHZ テスト', 'ACTIVE', "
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
        var team = TeamOrgFixtureHelper.commitTeam(transactionManager, em, name);
        committedTeams.add(team);
        return team.id();
    }
}
