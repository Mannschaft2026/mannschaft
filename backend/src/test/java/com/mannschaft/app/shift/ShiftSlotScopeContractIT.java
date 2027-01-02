package com.mannschaft.app.shift;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.shift.entity.ShiftAssignmentEntity;
import com.mannschaft.app.shift.entity.ShiftRequestEntity;
import com.mannschaft.app.shift.entity.ShiftScheduleEntity;
import com.mannschaft.app.shift.entity.ShiftSlotEntity;
import com.mannschaft.app.shift.repository.ShiftScheduleRepository;
import com.mannschaft.app.shift.repository.ShiftSlotRepository;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.test.context.transaction.BeforeTransaction;
import org.springframework.test.context.transaction.AfterTransaction;
import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.time.LocalTime;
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
 * 認可根治戦役 Wave6 — shift ドメイン（{@code ShiftSlotController}/{@code ShiftSlotService}）
 * 認可契約テスト（試練 / red 先行）。
 *
 * <p>{@code ShiftSlotService} は {@code AccessControlService} を import すらしておらず、
 * 操作者を受け取る口が無かったため、全 6 エンドポイントが無認可だった
 *（認証さえ通れば任意チームのシフト枠を閲覧・改変・割当できた）。</p>
 *
 * <p>金型: {@code ShiftScheduleScopeContractIT}（Wave3-B6・同ドメイン）。
 * {@code /slots/{slotId}} 系は path に teamId を持たず slot 実体からしか scope を
 * 導出できないため、「別 scope ADMIN が slotId を直接指定して越境する」BOLA を重点検証する。</p>
 *
 * <p><b>象限</b>: 非メンバー（無関係ユーザー）/ 別 scope ADMIN（BOLA）/ 非ADMINメンバー /
 * SUPPORTER（参照不可）/ 正当 ADMIN。</p>
 */
@AutoConfigureMockMvc(addFilters = false)
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("shift ドメイン（シフト枠）認可契約テスト（試練）")
class ShiftSlotScopeContractIT extends AbstractMySqlIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private ShiftScheduleRepository scheduleRepository;

    @Autowired
    private ShiftSlotRepository slotRepository;

    @PersistenceContext
    private EntityManager em;

    @Autowired
    private PlatformTransactionManager lifecycleTransactionManager;
    private final java.util.Map<Long, String> committedLifecycleTeams = new java.util.LinkedHashMap<>();

    private Long teamAId;
    private Long teamBId;

    private Long adminTeamAId;      // TEAM A の ADMIN（正当）
    private Long adminTeamBId;      // TEAM B の ADMIN（別 scope の越境攻撃者）
    private Long memberTeamAId;     // TEAM A の非 ADMIN メンバー
    private Long supporterTeamAId;  // TEAM A の SUPPORTER（参照不可）
    private Long outsiderId;        // どのチームにも属さないユーザー
    // CMP-260923-1641 差し戻し対応（Codex 検分指摘）: user_roles に ADMIN ロールを持つが
    // memberships の在籍行を持たない利用者（開発DB実測: チーム管理者ロール609件中2件が該当）。
    // isMember を isAdminOrAbove より先に判定すると、この利用者を越境と誤判定して404を返す回帰が生じる。
    private Long userRolesOnlyAdminTeamAId;

    private Long scheduleAId;       // TEAM A のシフトスケジュール
    private Long slotAId;           // TEAM A のシフト枠

    @BeforeTransaction
    void createCommittedLifecycleParents() {
        teamAId = insertTeam("WAVE6 シフト枠 チームA");
        teamBId = insertTeam("WAVE6 シフト枠 チームB");
    }

    @BeforeEach
    void setUp() {

        adminTeamAId = insertUser("wave6-slot-admin-team-a@example.com");
        adminTeamBId = insertUser("wave6-slot-admin-team-b@example.com");
        memberTeamAId = insertUser("wave6-slot-member-team-a@example.com");
        supporterTeamAId = insertUser("wave6-slot-supporter-team-a@example.com");
        outsiderId = insertUser("wave6-slot-outsider@example.com");
        userRolesOnlyAdminTeamAId = insertUser("wave6-slot-userroles-only-admin-team-a@example.com");

        // checkAdminOrAbove（user_roles）と isMember（memberships）は別系統のため
        // ADMIN ユーザーには両方張る（ShiftScheduleScopeContractIT 踏襲）。
        MembershipTestHelper.insertMembership(em, adminTeamAId, ScopeType.TEAM, teamAId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, adminTeamAId, "ADMIN", teamAId, null);
        MembershipTestHelper.insertMembership(em, adminTeamBId, ScopeType.TEAM, teamBId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, adminTeamBId, "ADMIN", teamBId, null);
        MembershipTestHelper.insertMembership(em, memberTeamAId, ScopeType.TEAM, teamAId, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, supporterTeamAId, ScopeType.TEAM, teamAId, RoleKind.SUPPORTER);
        // memberships は張らず、user_roles の ADMIN 行のみを持つ利用者（CMP-260923-1641 差し戻し対応）。
        MembershipTestHelper.insertUserRole(em, userRolesOnlyAdminTeamAId, "ADMIN", teamAId, null);

        ShiftScheduleEntity scheduleA = scheduleRepository.save(ShiftScheduleEntity.builder()
                .teamId(teamAId)
                .title("WAVE6 シフト枠テスト用スケジュール")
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

        ShiftSlotEntity slotA = slotRepository.save(ShiftSlotEntity.builder()
                .scheduleId(scheduleAId)
                .slotDate(LocalDate.of(2026, 3, 2))
                .startTime(LocalTime.of(9, 0))
                .endTime(LocalTime.of(17, 0))
                .requiredCount(2)
                .build());
        slotAId = slotA.getId();

        em.flush();
        em.clear();
    }

    // ═════════════════════════════════════════════════════════════════════
    // 1. GET /shifts/schedules/{scheduleId}/slots（一覧・参照）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("1. GET /shifts/schedules/{scheduleId}/slots（一覧）")
    class ListSlots extends CommittedParentCleanup {

        @Test
        // CMP-260917-1137: /slots は兄弟エンドポイント GET /schedules/{id} と同じ scheduleId を
        // 経路として使うため、同じ存在オラクル（実在ID→403／不在ID→404で応答が割れる）を抱えていた。
        // 当該チームに所属すらしていない（越境）は不在時と同一の SHIFT_001/404 に寄せる。
        @DisplayName("無所属ユーザーは404（存在オラクル解消）")
        void 無所属ユーザーは404() throws Exception {
            setAuth(outsiderId);
            mockMvc.perform(get("/api/v1/shifts/schedules/{id}/slots", scheduleAId))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code").value("SHIFT_001"));
        }

        @Test
        // CMP-260917-1137: 越境（teamBのADMIN）は存在オラクル解消のため 403(BOLA) → 404 へ変更。
        @DisplayName("別scope ADMIN（teamBのADMIN）は404（存在オラクル解消）")
        void 別scopeADMINは404() throws Exception {
            setAuth(adminTeamBId);
            mockMvc.perform(get("/api/v1/shifts/schedules/{id}/slots", scheduleAId))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code").value("SHIFT_001"));
        }

        @Test
        @DisplayName("SUPPORTERは403（PDF と同じくシフト運用情報は不可）")
        void SUPPORTERは403() throws Exception {
            setAuth(supporterTeamAId);
            mockMvc.perform(get("/api/v1/shifts/schedules/{id}/slots", scheduleAId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("正当メンバーは200")
        void 正当メンバーは200() throws Exception {
            setAuth(memberTeamAId);
            mockMvc.perform(get("/api/v1/shifts/schedules/{id}/slots", scheduleAId))
                    .andExpect(status().isOk());
        }

        @Test
        @DisplayName("正当ADMINは200")
        void 正当ADMINは200() throws Exception {
            setAuth(adminTeamAId);
            mockMvc.perform(get("/api/v1/shifts/schedules/{id}/slots", scheduleAId))
                    .andExpect(status().isOk());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 2. POST /shifts/schedules/{scheduleId}/slots（作成）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("2. POST /shifts/schedules/{scheduleId}/slots（作成）")
    class CreateSlot extends CommittedParentCleanup {

        @Test
        @DisplayName("非ADMINメンバーは403")
        void 非ADMINメンバーは403() throws Exception {
            setAuth(memberTeamAId);
            mockMvc.perform(post("/api/v1/shifts/schedules/{id}/slots", scheduleAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(slotBody())))
                    .andExpect(status().isForbidden());
        }

        @Test
        // CMP-260923-1641: scheduleId 起点の書込系は越境（他チーム/他テナント）を
        // 不在時と同一の SHIFT_001/404 へ畳む（読取系 CMP-260917-1137 と同じ方針）。
        @DisplayName("別scope ADMINは404（存在オラクル解消、不在IDと本文一致）")
        void 別scopeADMINは404() throws Exception {
            setAuth(adminTeamBId);
            String realBody = mockMvc.perform(post("/api/v1/shifts/schedules/{id}/slots", scheduleAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(slotBody())))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code").value("SHIFT_001"))
                    .andReturn().getResponse().getContentAsString();
            String missingBody = mockMvc.perform(post("/api/v1/shifts/schedules/{id}/slots", 999_999_999L)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(slotBody())))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code").value("SHIFT_001"))
                    .andReturn().getResponse().getContentAsString();
            org.assertj.core.api.Assertions.assertThat(realBody).isEqualTo(missingBody);
        }

        @Test
        @DisplayName("正当ADMINは201")
        void 正当ADMINは201() throws Exception {
            setAuth(adminTeamAId);
            mockMvc.perform(post("/api/v1/shifts/schedules/{id}/slots", scheduleAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(slotBody())))
                    .andExpect(status().isCreated());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 3. POST /shifts/schedules/{scheduleId}/slots/bulk（一括作成）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("3. POST /shifts/schedules/{scheduleId}/slots/bulk（一括作成）")
    class BulkCreateSlots extends CommittedParentCleanup {

        @Test
        @DisplayName("非ADMINメンバーは403")
        void 非ADMINメンバーは403() throws Exception {
            setAuth(memberTeamAId);
            mockMvc.perform(post("/api/v1/shifts/schedules/{id}/slots/bulk", scheduleAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(Map.of("slots", List.of(slotBody())))))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("別scope ADMINは404（存在オラクル解消、不在IDと本文一致）")
        void 別scopeADMINは404() throws Exception {
            setAuth(adminTeamBId);
            String realBody = mockMvc.perform(post("/api/v1/shifts/schedules/{id}/slots/bulk", scheduleAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(Map.of("slots", List.of(slotBody())))))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code").value("SHIFT_001"))
                    .andReturn().getResponse().getContentAsString();
            String missingBody = mockMvc.perform(post("/api/v1/shifts/schedules/{id}/slots/bulk", 999_999_999L)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(Map.of("slots", List.of(slotBody())))))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code").value("SHIFT_001"))
                    .andReturn().getResponse().getContentAsString();
            org.assertj.core.api.Assertions.assertThat(realBody).isEqualTo(missingBody);
        }

        @Test
        @DisplayName("正当ADMINは201")
        void 正当ADMINは201() throws Exception {
            setAuth(adminTeamAId);
            mockMvc.perform(post("/api/v1/shifts/schedules/{id}/slots/bulk", scheduleAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(Map.of("slots", List.of(slotBody())))))
                    .andExpect(status().isCreated());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 4. PATCH /shifts/slots/{slotId}（更新・slot実体由来★BOLA要警戒★）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("4. PATCH /shifts/slots/{slotId}（更新）")
    class UpdateSlot extends CommittedParentCleanup {

        @Test
        @DisplayName("非ADMINメンバーは403")
        void 非ADMINメンバーは403() throws Exception {
            setAuth(memberTeamAId);
            mockMvc.perform(patch("/api/v1/shifts/slots/{id}", slotAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(Map.of("note", "更新後"))))
                    .andExpect(status().isForbidden());
        }

        @Test
        // CMP-260923-1641: slotId 起点の書込系は越境を不在時と同一の SHIFT_002/404 へ畳む。
        @DisplayName("別scope ADMIN（teamBのADMINがslotIdを直接指定）は404（存在オラクル解消、不在IDと本文一致）")
        void 別scopeADMINは404() throws Exception {
            setAuth(adminTeamBId);
            String realBody = mockMvc.perform(patch("/api/v1/shifts/slots/{id}", slotAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(Map.of("note", "更新後"))))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code").value("SHIFT_002"))
                    .andReturn().getResponse().getContentAsString();
            String missingBody = mockMvc.perform(patch("/api/v1/shifts/slots/{id}", 999_999_999L)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(Map.of("note", "更新後"))))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code").value("SHIFT_002"))
                    .andReturn().getResponse().getContentAsString();
            org.assertj.core.api.Assertions.assertThat(realBody).isEqualTo(missingBody);
        }

        @Test
        @DisplayName("正当ADMINは200")
        void 正当ADMINは200() throws Exception {
            setAuth(adminTeamAId);
            mockMvc.perform(patch("/api/v1/shifts/slots/{id}", slotAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(Map.of("note", "更新後"))))
                    .andExpect(status().isOk());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 5. PATCH /shifts/slots/{slotId}/assignments（割当・★人の配置を書き換える★）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("5. PATCH /shifts/slots/{slotId}/assignments（差分割当）")
    class PatchSlotAssignments extends CommittedParentCleanup {

        @Test
        @DisplayName("非ADMINメンバーは403（自分を勝手に割り当てられない）")
        void 非ADMINメンバーは403() throws Exception {
            setAuth(memberTeamAId);
            mockMvc.perform(patch("/api/v1/shifts/slots/{id}/assignments", slotAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(assignmentBody())))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("別scope ADMINは404（存在オラクル解消、不在IDと本文一致）")
        void 別scopeADMINは404() throws Exception {
            setAuth(adminTeamBId);
            String realBody = mockMvc.perform(patch("/api/v1/shifts/slots/{id}/assignments", slotAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(assignmentBody())))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code").value("SHIFT_002"))
                    .andReturn().getResponse().getContentAsString();
            String missingBody = mockMvc.perform(patch("/api/v1/shifts/slots/{id}/assignments", 999_999_999L)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(assignmentBody())))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code").value("SHIFT_002"))
                    .andReturn().getResponse().getContentAsString();
            org.assertj.core.api.Assertions.assertThat(realBody).isEqualTo(missingBody);
        }

        @Test
        @DisplayName("正当ADMINは200")
        void 正当ADMINは200() throws Exception {
            setAuth(adminTeamAId);
            mockMvc.perform(patch("/api/v1/shifts/slots/{id}/assignments", slotAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(assignmentBody())))
                    .andExpect(status().isOk());
        }

        private Map<String, Object> assignmentBody() {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("addUserIds", List.of(memberTeamAId));
            body.put("removeUserIds", List.of());
            body.put("slotVersion", 0);
            return body;
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 6. DELETE /shifts/slots/{slotId}（削除・slot実体由来★BOLA要警戒★）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("6. DELETE /shifts/slots/{slotId}（削除）")
    class DeleteSlot extends CommittedParentCleanup {

        @Test
        @DisplayName("非ADMINメンバーは403")
        void 非ADMINメンバーは403() throws Exception {
            setAuth(memberTeamAId);
            mockMvc.perform(delete("/api/v1/shifts/slots/{id}", slotAId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("別scope ADMINは404（存在オラクル解消、不在IDと本文一致）")
        void 別scopeADMINは404() throws Exception {
            setAuth(adminTeamBId);
            String realBody = mockMvc.perform(delete("/api/v1/shifts/slots/{id}", slotAId))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code").value("SHIFT_002"))
                    .andReturn().getResponse().getContentAsString();
            String missingBody = mockMvc.perform(delete("/api/v1/shifts/slots/{id}", 999_999_999L))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code").value("SHIFT_002"))
                    .andReturn().getResponse().getContentAsString();
            org.assertj.core.api.Assertions.assertThat(realBody).isEqualTo(missingBody);
        }

        @ParameterizedTest
        @CsvSource({"PUBLISHED,true", "ARCHIVED,true", "ARCHIVED,false"})
        @DisplayName("AC-1709-1 公開済みとアーカイブ済みの枠は409 SHIFT_012で削除されない")
        void 公開済みとアーカイブ済みの枠は削除されない(ShiftScheduleStatus parentStatus, boolean wasPublished)
                throws Exception {
            prepareParentStatus(parentStatus, wasPublished);
            ShiftRequestEntity request = ShiftRequestEntity.builder()
                    .scheduleId(scheduleAId).slotId(slotAId).userId(memberTeamAId)
                    .slotDate(LocalDate.of(2026, 3, 2)).preference(ShiftPreference.PREFERRED).build();
            ShiftAssignmentEntity assignment = ShiftAssignmentEntity.builder()
                    .slotId(slotAId).userId(memberTeamAId).assignedBy(adminTeamAId)
                    .status(ShiftAssignmentStatus.CONFIRMED).build();
            em.persist(request);
            em.persist(assignment);
            em.flush();
            em.clear();

            setAuth(adminTeamAId);
            mockMvc.perform(delete("/api/v1/shifts/slots/{id}", slotAId))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.error.code").value("SHIFT_012"));
            assertThat(deletedAt("shift_slots", slotAId)).isNull();
            assertThat(deletedAt("shift_requests", request.getId())).isNull();
            assertThat(deletedAt("shift_assignments", assignment.getId())).isNull();
        }

        @ParameterizedTest
        @EnumSource(value = ShiftScheduleStatus.class, names = {"DRAFT", "COLLECTING", "ADJUSTING"})
        @DisplayName("AC-1709-2・4 許可状態なら関連行のない枠は204、再削除は404 SHIFT_002")
        void 許可状態だけ枠を削除できる(ShiftScheduleStatus parentStatus) throws Exception {
            // 調整中は公開取消後と同じように公開履歴を残す。
            prepareParentStatus(parentStatus, parentStatus == ShiftScheduleStatus.ADJUSTING);
            setAuth(adminTeamAId);
            mockMvc.perform(delete("/api/v1/shifts/slots/{id}", slotAId))
                    .andExpect(status().isNoContent());
            assertThat(deletedAt("shift_slots", slotAId)).isNotNull();
            mockMvc.perform(delete("/api/v1/shifts/slots/{id}", slotAId))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code").value("SHIFT_002"));
        }

        private void prepareParentStatus(ShiftScheduleStatus parentStatus, boolean wasPublished) {
            em.createNativeQuery("""
                    UPDATE shift_schedules
                    SET status = :status,
                        published_at = CASE WHEN :wasPublished THEN published_at ELSE NULL END
                    WHERE id = :id
                    """)
                    .setParameter("status", parentStatus.name())
                    .setParameter("wasPublished", wasPublished)
                    .setParameter("id", scheduleAId)
                    .executeUpdate();
            em.clear();
        }

        private Object deletedAt(String table, Long id) {
            return em.createNativeQuery("SELECT deleted_at FROM " + table + " WHERE id = :id")
                    .setParameter("id", id)
                    .getSingleResult();
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 7. user_roles のみに ADMIN ロールを持つ利用者（memberships 在籍行なし＝退会済みでロールだけ残った ADMIN）は通れない
    //    （CMP-261125-2114 で改訂。旧: CMP-260923-1641 は通る仕様だった。ADMIN の判定は在籍を問わないため、
    //    シフトでは在籍を追加で要求する。所属者として 403）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("7. user_rolesのみのADMIN（membershipsの在籍行なし）は在籍が無いので全EPで所属者向けの403")
    class UserRolesOnlyAdmin extends CommittedParentCleanup {

        @Test
        @DisplayName("GET /schedules/{id}/slots（一覧）は403")
        void 一覧は403() throws Exception {
            setAuth(userRolesOnlyAdminTeamAId);
            mockMvc.perform(get("/api/v1/shifts/schedules/{id}/slots", scheduleAId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("POST /schedules/{id}/slots（作成）は403")
        void 作成は403() throws Exception {
            setAuth(userRolesOnlyAdminTeamAId);
            mockMvc.perform(post("/api/v1/shifts/schedules/{id}/slots", scheduleAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(slotBody())))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("POST /schedules/{id}/slots/bulk（一括作成）は403")
        void 一括作成は403() throws Exception {
            setAuth(userRolesOnlyAdminTeamAId);
            mockMvc.perform(post("/api/v1/shifts/schedules/{id}/slots/bulk", scheduleAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(Map.of("slots", List.of(slotBody())))))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("PATCH /slots/{id}（更新）は403")
        void 更新は403() throws Exception {
            setAuth(userRolesOnlyAdminTeamAId);
            mockMvc.perform(patch("/api/v1/shifts/slots/{id}", slotAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(Map.of("note", "更新後"))))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("PATCH /slots/{id}/assignments（差分割当）は403")
        void 差分割当は403() throws Exception {
            setAuth(userRolesOnlyAdminTeamAId);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("addUserIds", List.of(memberTeamAId));
            body.put("removeUserIds", List.of());
            body.put("slotVersion", 0);
            mockMvc.perform(patch("/api/v1/shifts/slots/{id}/assignments", slotAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(body)))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("DELETE /slots/{id}（削除）は403")
        void 削除は403() throws Exception {
            setAuth(userRolesOnlyAdminTeamAId);
            mockMvc.perform(delete("/api/v1/shifts/slots/{id}", slotAId))
                    .andExpect(status().isForbidden());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // ヘルパー
    // ═════════════════════════════════════════════════════════════════════

    private Map<String, Object> slotBody() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("slotDate", LocalDate.of(2026, 3, 3).toString());
        body.put("startTime", "09:00:00");
        body.put("endTime", "17:00:00");
        body.put("requiredCount", 1);
        return body;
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
                                + "VALUES (:email, :emailLookup, 'WAVE6', 'テスト', 'WAVE6 テスト', 'ACTIVE', "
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
            ShiftSlotScopeContractIT.this.createCommittedLifecycleParents();
        }

        @AfterTransaction
        void cleanupCommittedParentsAfterNestedRollback() {
            ShiftSlotScopeContractIT.this.cleanCommittedLifecycleParents();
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
