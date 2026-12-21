package com.mannschaft.app.schedule;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.schedule.entity.ScheduleCrossRefEntity;
import com.mannschaft.app.schedule.entity.ScheduleEntity;
import com.mannschaft.app.schedule.entity.ScheduleAttendanceEntity;
import com.mannschaft.app.schedule.repository.ScheduleAttendanceRepository;
import com.mannschaft.app.schedule.repository.ScheduleCrossRefRepository;
import com.mannschaft.app.schedule.repository.ScheduleRepository;
import com.mannschaft.app.schedule.service.ScheduleAttendanceService;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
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
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;

import java.time.LocalDateTime;
import java.util.List;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 認可根治戦役 Wave6-B5 — schedule ドメインの出席統計・招待受信系 API 契約テスト（試練 / red 先行）。
 *
 * <p>正本: {@code .claude/campaigns/2026-07-10-authz-idor-audit.md} Wave6-B5 節。
 * 金型は同ドメインの {@code ScheduleWriteScopeContractIT}（{@code @AutoConfigureMockMvc(addFilters=false)}
 * ＋実 MySQL ＋手動 SecurityContext ＋ {@code MembershipTestHelper}）をそのまま踏襲する。
 * 秘匿ステータスも同ドメインの既存規約に合わせ 403 で固定する。</p>
 *
 * <p>対象は以下の 2 系統:</p>
 * <ul>
 *   <li><b>出席率統計</b>（{@code ScheduleCommonController}）— チーム/組織の取得・CSV エクスポート
 *       計 4 EP。名簿全体・期間横断のユーザー別出席率という管理者向け集計のため、当該スコープの
 *       ADMIN/DEPUTY_ADMIN のみ。<b>CSV は最大 1 万人分を返す経路のため重点的に固定する。</b></li>
 *   <li><b>スケジュール招待受信</b>（{@code ScheduleInvitationController}）— TEAM/ORGANIZATION 両系統の
 *       一覧/承認/拒否/最終確認 計 7 EP。一覧は受信側スコープのメンバー、状態遷移は受信側スコープの
 *       ADMIN。あわせて URL の scope と招待 entity の target の不一致（BOLA）を封鎖する。</li>
 * </ul>
 *
 * <p>日時フィクスチャは文字列リテラルではなく {@code LocalDateTime} で bind する
 * （JST/UTC 9 時間ズレで TZ 境界の集計が漏れる事故の回避）。</p>
 */
@AutoConfigureMockMvc(addFilters = false)
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("schedule 出席統計・招待受信 認可契約テスト（試練）")
class ScheduleStatsAndInvitationScopeContractIT extends AbstractMySqlIntegrationTest {

    /** 統計 API の期間クエリ。LocalDateTime で組み立てて ISO 文字列化する（TZ ズレ回避）。 */
    private static final LocalDateTime FROM = LocalDateTime.of(2026, 4, 1, 0, 0);
    private static final LocalDateTime TO = LocalDateTime.of(2026, 4, 30, 23, 59);

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private ScheduleRepository scheduleRepository;

    @Autowired
    private ScheduleAttendanceRepository attendanceRepository;

    @Autowired
    private ScheduleAttendanceService scheduleAttendanceService;

    @Autowired
    private jakarta.persistence.EntityManagerFactory entityManagerFactory;

    @Autowired
    private ScheduleCrossRefRepository crossRefRepository;

    @PersistenceContext
    private EntityManager em;

    private Long teamAId;
    private Long teamBId;
    private Long orgAId;
    private Long orgBId;

    private Long adminTeamAId;   // TEAM A の ADMIN（正当）
    private Long adminTeamBId;   // TEAM B の ADMIN（別 scope の越境攻撃者）
    private Long memberTeamAId;  // TEAM A の非 ADMIN メンバー
    private Long adminOrgAId;    // ORG A の ADMIN（正当）
    private Long adminOrgBId;    // ORG B の ADMIN（別 scope の越境攻撃者）
    private Long memberOrgAId;   // ORG A の非 ADMIN メンバー
    private Long outsiderId;     // どこにも所属しない非メンバー

    private String teamASlug;
    private String teamBSlug;
    private String orgASlug;
    private String orgBSlug;

    private Long teamInvitationId;  // TEAM A 宛の PENDING 招待（受信側テスト用）
    private Long orgInvitationId;   // ORG A 宛の PENDING 招待（受信側テスト用）
    private Long awaitingTeamInvitationId; // TEAM A 宛の AWAITING_CONFIRMATION 招待（最終確認用）
    private Long outgoingInvitationId;     // TEAM A 発 → TEAM B 宛の PENDING 招待（送信側の取消用）
    private Long teamAScheduleId;          // TEAM A のスケジュール（統計・リマインド・招待送信の起点）
    private Long orgAScheduleId;
    private Long personalScheduleId;

    @BeforeEach
    void setUp() {
        String suffix = Long.toUnsignedString(System.nanoTime(), Character.MAX_RADIX);
        teamASlug = "w6b5-team-a-" + suffix;
        teamBSlug = "w6b5-team-b-" + suffix;
        teamAId = insertTeam("W6B5 チームA", teamASlug);
        teamBId = insertTeam("W6B5 チームB", teamBSlug);
        orgASlug = "w6b5-org-a-" + suffix;
        orgBSlug = "w6b5-org-b-" + suffix;
        orgAId = insertOrganization("W6B5 組織A", orgASlug);
        orgBId = insertOrganization("W6B5 組織B", orgBSlug);

        adminTeamAId = insertUser("w6b5-admin-team-a-" + suffix + "@example.com");
        adminTeamBId = insertUser("w6b5-admin-team-b-" + suffix + "@example.com");
        memberTeamAId = insertUser("w6b5-member-team-a-" + suffix + "@example.com");
        adminOrgAId = insertUser("w6b5-admin-org-a-" + suffix + "@example.com");
        adminOrgBId = insertUser("w6b5-admin-org-b-" + suffix + "@example.com");
        memberOrgAId = insertUser("w6b5-member-org-a-" + suffix + "@example.com");
        outsiderId = insertUser("w6b5-outsider-" + suffix + "@example.com");

        // checkAdminOrAbove（user_roles）と checkMembership（memberships）は別系統のため
        // ADMIN ユーザーにも memberships 行を張る（ScheduleWriteScopeContractIT 踏襲）。
        MembershipTestHelper.insertMembership(em, adminTeamAId, ScopeType.TEAM, teamAId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, adminTeamAId, "ADMIN", teamAId, null);
        MembershipTestHelper.insertMembership(em, adminTeamBId, ScopeType.TEAM, teamBId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, adminTeamBId, "ADMIN", teamBId, null);
        MembershipTestHelper.insertMembership(em, memberTeamAId, ScopeType.TEAM, teamAId, RoleKind.MEMBER);

        MembershipTestHelper.insertMembership(em, adminOrgAId, ScopeType.ORGANIZATION, orgAId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, adminOrgAId, "ADMIN", null, orgAId);
        MembershipTestHelper.insertMembership(em, adminOrgBId, ScopeType.ORGANIZATION, orgBId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, adminOrgBId, "ADMIN", null, orgBId);
        MembershipTestHelper.insertMembership(em, memberOrgAId, ScopeType.ORGANIZATION, orgAId, RoleKind.MEMBER);
        // outsiderId はどこにも所属させない。

        // 招待元スケジュール（TEAM B 発 → TEAM A 宛 / ORG B 発 → ORG A 宛）。
        Long sourceTeamScheduleId = scheduleRepository.save(ScheduleEntity.builder()
                .teamId(teamBId)
                .title("W6B5 招待元（チームB）")
                .startAt(LocalDateTime.of(2026, 4, 10, 10, 0))
                .endAt(LocalDateTime.of(2026, 4, 10, 12, 0))
                .eventType(EventType.MATCH)
                .visibility(ScheduleVisibility.MEMBERS_ONLY)
                .minViewRole(MinViewRole.MEMBER_PLUS)
                .status(ScheduleStatus.SCHEDULED)
                .createdBy(adminTeamBId)
                .build()).getId();

        Long sourceOrgScheduleId = scheduleRepository.save(ScheduleEntity.builder()
                .organizationId(orgBId)
                .title("W6B5 招待元（組織B）")
                .startAt(LocalDateTime.of(2026, 4, 11, 10, 0))
                .endAt(LocalDateTime.of(2026, 4, 11, 12, 0))
                .eventType(EventType.EVENT)
                .visibility(ScheduleVisibility.MEMBERS_ONLY)
                .minViewRole(MinViewRole.MEMBER_PLUS)
                .status(ScheduleStatus.SCHEDULED)
                .createdBy(adminOrgBId)
                .build()).getId();

        teamInvitationId = crossRefRepository.save(ScheduleCrossRefEntity.builder()
                .sourceScheduleId(sourceTeamScheduleId)
                .targetType(CrossRefTargetType.TEAM)
                .targetId(teamAId)
                .invitedBy(adminTeamBId)
                .status(CrossRefStatus.PENDING)
                .message("W6B5 チーム宛招待")
                .build()).getId();

        orgInvitationId = crossRefRepository.save(ScheduleCrossRefEntity.builder()
                .sourceScheduleId(sourceOrgScheduleId)
                .targetType(CrossRefTargetType.ORGANIZATION)
                .targetId(orgAId)
                .invitedBy(adminOrgBId)
                .status(CrossRefStatus.PENDING)
                .message("W6B5 組織宛招待")
                .build()).getId();

        // 最終確認（confirm）用: AWAITING_CONFIRMATION の TEAM A 宛招待。
        awaitingTeamInvitationId = crossRefRepository.save(ScheduleCrossRefEntity.builder()
                .sourceScheduleId(sourceTeamScheduleId)
                .targetType(CrossRefTargetType.TEAM)
                .targetId(teamAId)
                .invitedBy(adminTeamBId)
                .status(CrossRefStatus.AWAITING_CONFIRMATION)
                .message("W6B5 チーム宛招待（最終確認待ち）")
                .build()).getId();

        // 送信側テスト用: TEAM A の予定（統計・リマインド・招待送信の起点）。
        // attendanceRequired=true は出欠まわりの前提を満たすため。
        teamAScheduleId = scheduleRepository.save(ScheduleEntity.builder()
                .teamId(teamAId)
                .title("W6B5 チームA練習")
                .startAt(LocalDateTime.of(2026, 4, 5, 10, 0))
                .endAt(LocalDateTime.of(2026, 4, 5, 12, 0))
                .eventType(EventType.PRACTICE)
                .visibility(ScheduleVisibility.MEMBERS_ONLY)
                .minViewRole(MinViewRole.MEMBER_PLUS)
                .status(ScheduleStatus.SCHEDULED)
                .attendanceRequired(true)
                .createdBy(adminTeamAId)
                .build()).getId();

        orgAScheduleId = scheduleRepository.save(ScheduleEntity.builder()
                .organizationId(orgAId)
                .title("W6B5 組織A出欠内訳")
                .startAt(LocalDateTime.of(2026, 4, 6, 10, 0))
                .endAt(LocalDateTime.of(2026, 4, 6, 12, 0))
                .eventType(EventType.PRACTICE)
                .visibility(ScheduleVisibility.MEMBERS_ONLY)
                .minViewRole(MinViewRole.MEMBER_PLUS)
                .status(ScheduleStatus.SCHEDULED)
                .attendanceRequired(true)
                .teamBreakdownEnabled(true)
                .createdBy(adminOrgAId)
                .build()).getId();

        personalScheduleId = scheduleRepository.save(ScheduleEntity.builder()
                .userId(adminOrgAId)
                .title("W6B5 個人予定")
                .startAt(LocalDateTime.of(2026, 4, 7, 10, 0))
                .endAt(LocalDateTime.of(2026, 4, 7, 12, 0))
                .eventType(EventType.OTHER)
                .visibility(ScheduleVisibility.MEMBERS_ONLY)
                .minViewRole(MinViewRole.MEMBER_PLUS)
                .status(ScheduleStatus.SCHEDULED)
                .createdBy(adminOrgAId)
                .build()).getId();

        // 取消（cancel）用: TEAM A 発 → TEAM B 宛。送信側 TEAM A の ADMIN のみ取消可。
        outgoingInvitationId = crossRefRepository.save(ScheduleCrossRefEntity.builder()
                .sourceScheduleId(teamAScheduleId)
                .targetType(CrossRefTargetType.TEAM)
                .targetId(teamBId)
                .invitedBy(adminTeamAId)
                .status(CrossRefStatus.PENDING)
                .message("W6B5 送信側招待")
                .build()).getId();

        em.flush();
        em.clear();
    }

    // ═════════════════════════════════════════════════════════════════════
    // 1. GET /teams/{teamId}/attendance-stats（チーム出席率統計）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("1. GET /teams/{teamId}/attendance-stats")
    class TeamAttendanceStats {

        @Test
        @DisplayName("非メンバーは403")
        void 非メンバーは403() throws Exception {
            setAuth(outsiderId);
            mockMvc.perform(statsGet("/api/v1/teams/{teamId}/attendance-stats", teamAId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("非ADMINメンバーは403")
        void 非ADMINメンバーは403() throws Exception {
            setAuth(memberTeamAId);
            mockMvc.perform(statsGet("/api/v1/teams/{teamId}/attendance-stats", teamAId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("別scope ADMIN（teamBのADMIN）は403")
        void 別scopeADMINは403() throws Exception {
            setAuth(adminTeamBId);
            mockMvc.perform(statsGet("/api/v1/teams/{teamId}/attendance-stats", teamAId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("正当なチームADMINは200（正常系）")
        void 正当なチームADMINは200() throws Exception {
            setAuth(adminTeamAId);
            mockMvc.perform(statsGet("/api/v1/teams/{teamId}/attendance-stats", teamAId))
                    .andExpect(status().isOk());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 2. GET /teams/{teamId}/attendance-stats/export（チーム統計CSV）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("2. GET /teams/{teamId}/attendance-stats/export（CSV）")
    class TeamAttendanceStatsExport {

        @Test
        @DisplayName("他チームの出席統計CSVは取得できない（非メンバー403）")
        void 非メンバーは403() throws Exception {
            setAuth(outsiderId);
            mockMvc.perform(statsGet("/api/v1/teams/{teamId}/attendance-stats/export", teamAId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("他チームの出席統計CSVは取得できない（別scope ADMIN 403）")
        void 別scopeADMINは403() throws Exception {
            setAuth(adminTeamBId);
            mockMvc.perform(statsGet("/api/v1/teams/{teamId}/attendance-stats/export", teamAId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("非ADMINメンバーは403")
        void 非ADMINメンバーは403() throws Exception {
            setAuth(memberTeamAId);
            mockMvc.perform(statsGet("/api/v1/teams/{teamId}/attendance-stats/export", teamAId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("正当なチームADMINは200（正常系）")
        void 正当なチームADMINは200() throws Exception {
            setAuth(adminTeamAId);
            mockMvc.perform(statsGet("/api/v1/teams/{teamId}/attendance-stats/export", teamAId))
                    .andExpect(status().isOk());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 3. GET /organizations/{orgId}/attendance-stats（＋CSV）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("3. GET /organizations/{orgId}/attendance-stats（＋CSV）")
    class OrgAttendanceStats {

        @Test
        @DisplayName("非メンバーは403")
        void 非メンバーは403() throws Exception {
            setAuth(outsiderId);
            mockMvc.perform(statsGet("/api/v1/organizations/{orgId}/attendance-stats", orgAId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("非ADMINメンバーは403")
        void 非ADMINメンバーは403() throws Exception {
            setAuth(memberOrgAId);
            mockMvc.perform(statsGet("/api/v1/organizations/{orgId}/attendance-stats", orgAId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("別scope ADMIN（orgBのADMIN）は403")
        void 別scopeADMINは403() throws Exception {
            setAuth(adminOrgBId);
            mockMvc.perform(statsGet("/api/v1/organizations/{orgId}/attendance-stats", orgAId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("正当な組織ADMINは200（正常系）")
        void 正当な組織ADMINは200() throws Exception {
            setAuth(adminOrgAId);
            mockMvc.perform(statsGet("/api/v1/organizations/{orgId}/attendance-stats", orgAId))
                    .andExpect(status().isOk());
        }

        @Test
        @DisplayName("他組織の出席統計CSVは取得できない（別scope ADMIN 403）")
        void CSV_別scopeADMINは403() throws Exception {
            setAuth(adminOrgBId);
            mockMvc.perform(statsGet("/api/v1/organizations/{orgId}/attendance-stats/export", orgAId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("CSV: 非ADMINメンバーは403")
        void CSV_非ADMINメンバーは403() throws Exception {
            setAuth(memberOrgAId);
            mockMvc.perform(statsGet("/api/v1/organizations/{orgId}/attendance-stats/export", orgAId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("CSV: 正当な組織ADMINは200（正常系）")
        void CSV_正当な組織ADMINは200() throws Exception {
            setAuth(adminOrgAId);
            mockMvc.perform(statsGet("/api/v1/organizations/{orgId}/attendance-stats/export", orgAId))
                    .andExpect(status().isOk());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 4. GET /teams|organizations/{id}/schedule-invitations（受信一覧）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("4. GET /{scope}/{id}/schedule-invitations（受信一覧）")
    class ListInvitations {

        @Test
        @DisplayName("チーム一覧: 非メンバーは403")
        void チーム一覧_非メンバーは403() throws Exception {
            setAuth(outsiderId);
            mockMvc.perform(get("/api/v1/teams/{teamId}/schedule-invitations", teamAId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("チーム一覧: 別scope ADMIN（teamBのADMIN）は403")
        void チーム一覧_別scopeADMINは403() throws Exception {
            setAuth(adminTeamBId);
            mockMvc.perform(get("/api/v1/teams/{teamId}/schedule-invitations", teamAId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("チーム一覧: 正当メンバーは200（正常系）")
        void チーム一覧_正当メンバーは200() throws Exception {
            setAuth(memberTeamAId);
            mockMvc.perform(get("/api/v1/teams/{teamId}/schedule-invitations", teamAId))
                    .andExpect(status().isOk());
        }

        @Test
        @DisplayName("組織一覧: 非メンバーは403")
        void 組織一覧_非メンバーは403() throws Exception {
            setAuth(outsiderId);
            mockMvc.perform(get("/api/v1/organizations/{orgId}/schedule-invitations", orgAId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("組織一覧: 別scope ADMIN（orgBのADMIN）は403")
        void 組織一覧_別scopeADMINは403() throws Exception {
            setAuth(adminOrgBId);
            mockMvc.perform(get("/api/v1/organizations/{orgId}/schedule-invitations", orgAId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("組織一覧: 正当メンバーは200（正常系）")
        void 組織一覧_正当メンバーは200() throws Exception {
            setAuth(memberOrgAId);
            mockMvc.perform(get("/api/v1/organizations/{orgId}/schedule-invitations", orgAId))
                    .andExpect(status().isOk());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 5. POST /{scope}/{id}/schedule-invitations/{invitationId}/{accept|reject|confirm}
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("5. POST /{scope}/{id}/schedule-invitations/{invitationId}/*（状態遷移）")
    class RespondInvitation {

        @Test
        @DisplayName("チーム承認: 非メンバーは403")
        void チーム承認_非メンバーは403() throws Exception {
            setAuth(outsiderId);
            mockMvc.perform(post("/api/v1/teams/{teamId}/schedule-invitations/{invitationId}/accept",
                            teamAId, teamInvitationId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("チーム承認: 非ADMINメンバーは403")
        void チーム承認_非ADMINメンバーは403() throws Exception {
            setAuth(memberTeamAId);
            mockMvc.perform(post("/api/v1/teams/{teamId}/schedule-invitations/{invitationId}/accept",
                            teamAId, teamInvitationId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("チーム承認: 送信側（teamBのADMIN）は受信側の権限が無いので403")
        void チーム承認_送信側ADMINは403() throws Exception {
            setAuth(adminTeamBId);
            mockMvc.perform(post("/api/v1/teams/{teamId}/schedule-invitations/{invitationId}/accept",
                            teamAId, teamInvitationId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("BOLA: 自分がADMINのteamBのURLで、teamA宛の招待IDを拒否できない")
        void BOLA_自scopeのURLで他scope宛招待は403() throws Exception {
            setAuth(adminTeamBId);
            mockMvc.perform(post("/api/v1/teams/{teamId}/schedule-invitations/{invitationId}/reject",
                            teamBId, teamInvitationId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("BOLA: 組織入口からチーム宛の招待IDを操作できない")
        void BOLA_組織入口からチーム宛招待は403() throws Exception {
            setAuth(adminOrgAId);
            mockMvc.perform(post("/api/v1/organizations/{orgId}/schedule-invitations/{invitationId}/reject",
                            orgAId, teamInvitationId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("チーム拒否: 正当な受信側ADMINは204（正常系）")
        void チーム拒否_正当な受信側ADMINは204() throws Exception {
            setAuth(adminTeamAId);
            mockMvc.perform(post("/api/v1/teams/{teamId}/schedule-invitations/{invitationId}/reject",
                            teamAId, teamInvitationId))
                    .andExpect(status().isNoContent());
        }

        @Test
        @DisplayName("組織拒否: 非ADMINメンバーは403")
        void 組織拒否_非ADMINメンバーは403() throws Exception {
            setAuth(memberOrgAId);
            mockMvc.perform(post("/api/v1/organizations/{orgId}/schedule-invitations/{invitationId}/reject",
                            orgAId, orgInvitationId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("組織拒否: 別scope ADMIN（orgBのADMIN）は403")
        void 組織拒否_別scopeADMINは403() throws Exception {
            setAuth(adminOrgBId);
            mockMvc.perform(post("/api/v1/organizations/{orgId}/schedule-invitations/{invitationId}/reject",
                            orgAId, orgInvitationId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("組織拒否: 正当な受信側ADMINは204（正常系）")
        void 組織拒否_正当な受信側ADMINは204() throws Exception {
            setAuth(adminOrgAId);
            mockMvc.perform(post("/api/v1/organizations/{orgId}/schedule-invitations/{invitationId}/reject",
                            orgAId, orgInvitationId))
                    .andExpect(status().isNoContent());
        }

        @Test
        @DisplayName("チーム最終確認: 非ADMINメンバーは403")
        void チーム最終確認_非ADMINメンバーは403() throws Exception {
            setAuth(memberTeamAId);
            mockMvc.perform(post("/api/v1/teams/{teamId}/schedule-invitations/{invitationId}/confirm",
                            teamAId, awaitingTeamInvitationId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("チーム最終確認: 別scope ADMIN（teamBのADMIN）は403")
        void チーム最終確認_別scopeADMINは403() throws Exception {
            setAuth(adminTeamBId);
            mockMvc.perform(post("/api/v1/teams/{teamId}/schedule-invitations/{invitationId}/confirm",
                            teamAId, awaitingTeamInvitationId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("チーム最終確認: 正当な受信側ADMINは204（正常系）")
        void チーム最終確認_正当な受信側ADMINは204() throws Exception {
            setAuth(adminTeamAId);
            mockMvc.perform(post("/api/v1/teams/{teamId}/schedule-invitations/{invitationId}/confirm",
                            teamAId, awaitingTeamInvitationId))
                    .andExpect(status().isNoContent());
        }

        // --- 組織承認（acceptOrgInvitation）: TEAM 系と対称に固定する ---

        @Test
        @DisplayName("組織承認: 非メンバーは403")
        void 組織承認_非メンバーは403() throws Exception {
            setAuth(outsiderId);
            mockMvc.perform(post("/api/v1/organizations/{orgId}/schedule-invitations/{invitationId}/accept",
                            orgAId, orgInvitationId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("組織承認: 非ADMINメンバーは403")
        void 組織承認_非ADMINメンバーは403() throws Exception {
            setAuth(memberOrgAId);
            mockMvc.perform(post("/api/v1/organizations/{orgId}/schedule-invitations/{invitationId}/accept",
                            orgAId, orgInvitationId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("組織承認: 送信側（orgBのADMIN）は受信側の権限が無いので403")
        void 組織承認_送信側ADMINは403() throws Exception {
            setAuth(adminOrgBId);
            mockMvc.perform(post("/api/v1/organizations/{orgId}/schedule-invitations/{invitationId}/accept",
                            orgAId, orgInvitationId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("組織承認: 正当な受信側ADMINは200（正常系）")
        void 組織承認_正当な受信側ADMINは200() throws Exception {
            setAuth(adminOrgAId);
            mockMvc.perform(post("/api/v1/organizations/{orgId}/schedule-invitations/{invitationId}/accept",
                            orgAId, orgInvitationId))
                    .andExpect(status().isOk());
        }

        @Test
        @DisplayName("チーム承認: 正当な受信側ADMINは200（正常系）")
        void チーム承認_正当な受信側ADMINは200() throws Exception {
            setAuth(adminTeamAId);
            mockMvc.perform(post("/api/v1/teams/{teamId}/schedule-invitations/{invitationId}/accept",
                            teamAId, teamInvitationId))
                    .andExpect(status().isOk());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 6. GET /schedules/{scheduleId}/stats（出欠集計サマリー・checkScopeViewAccess水準）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("6. GET /schedules/{scheduleId}/stats（出欠集計サマリー）")
    class AttendanceSummary {

        @Test
        @DisplayName("非メンバーは403")
        void 非メンバーは403() throws Exception {
            setAuth(outsiderId);
            mockMvc.perform(get("/api/v1/schedules/{scheduleId}/stats", teamAScheduleId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("別scope ADMIN（teamBのADMIN）は403")
        void 別scopeADMINは403() throws Exception {
            setAuth(adminTeamBId);
            mockMvc.perform(get("/api/v1/schedules/{scheduleId}/stats", teamAScheduleId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("正当メンバーは200（正常系・サマリーはメンバー水準）")
        void 正当メンバーは200() throws Exception {
            setAuth(memberTeamAId);
            mockMvc.perform(get("/api/v1/schedules/{scheduleId}/stats", teamAScheduleId))
                    .andExpect(status().isOk());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 7. POST /schedules/{scheduleId}/remind（リマインド送信・checkScopeAdminAccess水準）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("7. POST /schedules/{scheduleId}/remind（リマインド送信）")
    class SendReminder {

        @Test
        @DisplayName("非メンバーは403")
        void 非メンバーは403() throws Exception {
            setAuth(outsiderId);
            mockMvc.perform(post("/api/v1/schedules/{scheduleId}/remind", teamAScheduleId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("非ADMINメンバーは403（スコープ全員への通知送信のためADMIN水準）")
        void 非ADMINメンバーは403() throws Exception {
            setAuth(memberTeamAId);
            mockMvc.perform(post("/api/v1/schedules/{scheduleId}/remind", teamAScheduleId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("別scope ADMIN（teamBのADMIN）は403")
        void 別scopeADMINは403() throws Exception {
            setAuth(adminTeamBId);
            mockMvc.perform(post("/api/v1/schedules/{scheduleId}/remind", teamAScheduleId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("正当なチームADMINは204（正常系）")
        void 正当なチームADMINは204() throws Exception {
            setAuth(adminTeamAId);
            mockMvc.perform(post("/api/v1/schedules/{scheduleId}/remind", teamAScheduleId))
                    .andExpect(status().isNoContent());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 8. クロス招待の送信・取消（送信側 = 招待元スケジュールの entity 由来 scope の ADMIN）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("8. POST/DELETE /teams/{teamPublicId}/schedules/{id}/cross-invite")
    class CrossInvite {

        /** @Valid 先行400 を避けるため必須項目を充足させたボディを返す。 */
        private String inviteBody() throws Exception {
            return objectMapper.writeValueAsString(
                    java.util.Map.of("targetType", "TEAM", "targetId", teamBId, "message", "招待します"));
        }

        @Test
        @DisplayName("招待送信: 非メンバーは403")
        void 招待送信_非メンバーは403() throws Exception {
            setAuth(outsiderId);
            mockMvc.perform(post("/api/v1/teams/{teamPublicId}/schedules/{scheduleId}/cross-invite",
                            teamASlug, teamAScheduleId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(inviteBody()))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("招待送信: 非ADMINメンバーは403")
        void 招待送信_非ADMINメンバーは403() throws Exception {
            setAuth(memberTeamAId);
            mockMvc.perform(post("/api/v1/teams/{teamPublicId}/schedules/{scheduleId}/cross-invite",
                            teamASlug, teamAScheduleId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(inviteBody()))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("招待送信: 別scope ADMIN（teamBのADMIN）は403")
        void 招待送信_別scopeADMINは403() throws Exception {
            setAuth(adminTeamBId);
            mockMvc.perform(post("/api/v1/teams/{teamPublicId}/schedules/{scheduleId}/cross-invite",
                            teamASlug, teamAScheduleId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(inviteBody()))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("招待送信: 正当な送信側ADMINは201（正常系）")
        void 招待送信_正当な送信側ADMINは201() throws Exception {
            setAuth(adminTeamAId);
            mockMvc.perform(post("/api/v1/teams/{teamPublicId}/schedules/{scheduleId}/cross-invite",
                            teamASlug, teamAScheduleId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(java.util.Map.of(
                                    "targetType", "ORGANIZATION", "targetId", orgBId, "message", "招待します"))))
                    .andExpect(status().isCreated());
        }

        @Test
        @DisplayName("招待取消: 非ADMINメンバーは403")
        void 招待取消_非ADMINメンバーは403() throws Exception {
            setAuth(memberTeamAId);
            mockMvc.perform(delete("/api/v1/teams/{teamPublicId}/schedules/{scheduleId}/cross-invite/{invitationId}",
                            teamASlug, teamAScheduleId, outgoingInvitationId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("招待取消: 受信側（teamBのADMIN）は送信側の権限が無いので403")
        void 招待取消_受信側ADMINは403() throws Exception {
            setAuth(adminTeamBId);
            mockMvc.perform(delete("/api/v1/teams/{teamPublicId}/schedules/{scheduleId}/cross-invite/{invitationId}",
                            teamASlug, teamAScheduleId, outgoingInvitationId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("招待取消: 正当な送信側ADMINは204（正常系）")
        void 招待取消_正当な送信側ADMINは204() throws Exception {
            setAuth(adminTeamAId);
            mockMvc.perform(delete("/api/v1/teams/{teamPublicId}/schedules/{scheduleId}/cross-invite/{invitationId}",
                            teamASlug, teamAScheduleId, outgoingInvitationId))
                    .andExpect(status().isNoContent());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // ヘルパー
    // ═════════════════════════════════════════════════════════════════════

    /** 統計 API の GET を期間クエリ付きで組み立てる。 */
    @Nested
    @DisplayName("組織出欠内訳の URL スコープ境界")
    class AttendanceTeamBreakdownScope {

        @Test
        @DisplayName("チーム別内訳のSQL本数は出欠人数に依存せず6本以下")
        void チーム別内訳のSQL本数は出欠人数に依存しない() throws Exception {
            addOrganizationAttendanceMember("query-small-" + System.nanoTime() + "@example.com");
            long smallCount = measureTeamBreakdownQueryCount();

            for (int i = 0; i < 19; i++) {
                addOrganizationAttendanceMember("query-large-" + i + "-" + System.nanoTime() + "@example.com");
            }
            long largeCount = measureTeamBreakdownQueryCount();

            assertThat(smallCount).isLessThanOrEqualTo(6);
            assertThat(largeCount).isEqualTo(smallCount);
        }

        @Test
        @DisplayName("非管理者には schedule の所属にかかわらず JSON と CSV とも 403")
        void 非管理者には全scheduleが403() throws Exception {
            setAuth(outsiderId);
            for (Long scheduleId : List.of(orgAScheduleId, teamAScheduleId, personalScheduleId)) {
                mockMvc.perform(get("/api/v1/organizations/{orgPublicId}/schedules/{scheduleId}/attendances/team-breakdown",
                                orgASlug, scheduleId))
                        .andExpect(status().isForbidden());
                mockMvc.perform(get("/api/v1/organizations/{orgPublicId}/schedules/{scheduleId}/attendances/team-breakdown/export",
                                orgASlug, scheduleId))
                        .andExpect(status().isForbidden());
            }
            mockMvc.perform(get("/api/v1/organizations/{orgPublicId}/schedules/{scheduleId}/attendances/team-breakdown",
                            orgBSlug, orgAScheduleId))
                    .andExpect(status().isForbidden());
            mockMvc.perform(get("/api/v1/organizations/{orgPublicId}/schedules/{scheduleId}/attendances/team-breakdown/export",
                            orgBSlug, orgAScheduleId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("URL組織ADMIN認可後、別組織 schedule の不一致は JSON と CSV とも 404")
        void 別組織URLはJSONとCSVとも404() throws Exception {
            setAuth(adminOrgBId);

            mockMvc.perform(get("/api/v1/organizations/{orgPublicId}/schedules/{scheduleId}/attendances/team-breakdown",
                            orgBSlug, orgAScheduleId))
                    .andExpect(status().isNotFound());
            mockMvc.perform(get("/api/v1/organizations/{orgPublicId}/schedules/{scheduleId}/attendances/team-breakdown/export",
                            orgBSlug, orgAScheduleId))
                    .andExpect(status().isNotFound());
        }

        @Test
        @DisplayName("TEAM と PERSONAL の schedule は組織 API で JSON と CSV とも 404")
        void 非組織スコープはJSONとCSVとも404() throws Exception {
            setAuth(adminOrgAId);

            for (Long invalidScheduleId : List.of(teamAScheduleId, personalScheduleId)) {
                mockMvc.perform(get("/api/v1/organizations/{orgPublicId}/schedules/{scheduleId}/attendances/team-breakdown",
                                orgASlug, invalidScheduleId))
                        .andExpect(status().isNotFound());
                mockMvc.perform(get("/api/v1/organizations/{orgPublicId}/schedules/{scheduleId}/attendances/team-breakdown/export",
                                orgASlug, invalidScheduleId))
                        .andExpect(status().isNotFound());
            }
        }

        @Test
        @DisplayName("対応する組織 schedule の非管理者は通常どおり JSON と CSV とも 403")
        void 対応組織の非管理者はJSONとCSVとも403() throws Exception {
            setAuth(memberOrgAId);

            mockMvc.perform(get("/api/v1/organizations/{orgPublicId}/schedules/{scheduleId}/attendances/team-breakdown",
                            orgASlug, orgAScheduleId))
                    .andExpect(status().isForbidden());
            mockMvc.perform(get("/api/v1/organizations/{orgPublicId}/schedules/{scheduleId}/attendances/team-breakdown/export",
                            orgASlug, orgAScheduleId))
                    .andExpect(status().isForbidden());
        }
    }

    private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder statsGet(
            String urlTemplate, Long scopeId) {
        return get(urlTemplate, scopeId)
                .param("from", FROM.toString())
                .param("to", TO.toString());
    }

    private void setAuth(Long userId) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(userId.toString(), null, List.of()));
    }

    private void addOrganizationAttendanceMember(String email) {
        Long userId = insertUser(email);
        MembershipTestHelper.insertMembership(em, userId, ScopeType.ORGANIZATION, orgAId, RoleKind.MEMBER);
        attendanceRepository.save(ScheduleAttendanceEntity.builder()
                .scheduleId(orgAScheduleId)
                .userId(userId)
                .status(AttendanceStatus.ATTENDING)
                .build());
        em.flush();
        em.clear();
    }

    private long measureTeamBreakdownQueryCount() throws Exception {
        Statistics statistics = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
        boolean wasEnabled = statistics.isStatisticsEnabled();
        statistics.setStatisticsEnabled(true);
        try {
            em.flush();
            em.clear();
            statistics.clear();
            scheduleAttendanceService.getAttendanceTeamBreakdown(orgAScheduleId);
            return statistics.getPrepareStatementCount();
        } finally {
            statistics.setStatisticsEnabled(wasEnabled);
        }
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
                                + "VALUES (:email, :emailLookup, 'W6B5', 'テスト', 'W6B5 テスト', 'ACTIVE', "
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

    private Long insertTeam(String name, String slug) {
        em.createNativeQuery(
                        "INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, "
                                + "created_at, updated_at) "
                                + "VALUES (:name, 'PUBLIC', 1, 0, 0, :slug, NOW(), NOW())")
                .setParameter("name", name)
                .setParameter("slug", slug)
                .executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM teams WHERE slug = :slug")
                .setParameter("slug", slug)
                .getSingleResult()).longValue();
    }

    private Long insertOrganization(String name, String slug) {
        em.createNativeQuery(
                        "INSERT INTO organizations (name, org_type, visibility, hierarchy_visibility, "
                                + "supporter_enabled, version, slug, created_at, updated_at) "
                                + "VALUES (:name, 'OTHER', 'PUBLIC', 'NONE', 1, 0, :slug, NOW(), NOW())")
                .setParameter("name", name)
                .setParameter("slug", slug)
                .executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM organizations WHERE slug = :slug")
                .setParameter("slug", slug)
                .getSingleResult()).longValue();
    }
}
