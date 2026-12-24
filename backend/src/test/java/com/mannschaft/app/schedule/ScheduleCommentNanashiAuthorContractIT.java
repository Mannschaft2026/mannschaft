package com.mannschaft.app.schedule;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.schedule.entity.ScheduleCommentEntity;
import com.mannschaft.app.schedule.entity.ScheduleEntity;
import com.mannschaft.app.schedule.repository.ScheduleCommentRepository;
import com.mannschaft.app.schedule.repository.ScheduleRepository;
import com.mannschaft.app.schedule.service.GoogleApiClient;
import com.mannschaft.app.schedule.service.GoogleCalendarWebhookService;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * 名無しさん第1弾（CMP-261222-2300）試練: 予定コメントの投稿者匿名化（red 先行）。
 *
 * <p>正本: {@code .claude/campaigns/2026-12-24-nanashi-gungi.md}。予定コメントは既に {@code canEdit/canDelete} を持つ
 * 手本の面。名無しの行は {@code author} を null で消すのではなく {@code author.anonymous=true}（userId・displayName・
 * avatarUrl なし）で返し、FE の {@code schedule.comment.deletedAuthor} を {@code common.anonymousAuthor} へ寄せる。</p>
 *
 * <p>外部 API 遮断の {@code @MockitoBean} は既存の予定コメント IT（{@code ScheduleCommentScopeContractIT}）と同じ組で揃え、
 * テストコンテキストを増やさない。</p>
 */
@AutoConfigureMockMvc(addFilters = false)
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("名無しさん第1弾 試練: 予定コメントの投稿者匿名化契約（CMP-261222-2300）")
class ScheduleCommentNanashiAuthorContractIT extends AbstractMySqlIntegrationTest {

    private static final long ORPHAN_USER_ID = 987_650_201L;

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private ScheduleRepository scheduleRepository;
    @Autowired private ScheduleCommentRepository scheduleCommentRepository;
    @MockitoBean private GoogleApiClient googleApiClient;
    @MockitoBean private GoogleCalendarWebhookService googleCalendarWebhookService;
    @PersistenceContext private EntityManager em;

    private String nonce;
    private Long teamId;
    private Long orgId;
    private Long adminId;
    private Long memberId;
    private Long leftId;
    private Long roleOnlyAdminId;
    private Long systemAdminId;
    private Long scheduleId;

    @BeforeEach
    void setUp() {
        nonce = String.valueOf(System.nanoTime());
        teamId = ScheduleCommentTestFixtures.insertTeam(em, "名無し予定", "nns-team-" + nonce);
        orgId = ScheduleCommentTestFixtures.insertOrganization(em, "名無し予定組織", "nns-org-" + nonce);
        adminId = user("admin");
        memberId = user("member");
        leftId = user("left");
        roleOnlyAdminId = user("roleonly");
        systemAdminId = user("sysadmin");

        MembershipTestHelper.insertMembership(em, adminId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, adminId, "ADMIN", teamId, null);
        MembershipTestHelper.insertMembership(em, memberId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, leftId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        leave(leftId, "TEAM", teamId);
        MembershipTestHelper.insertUserRole(em, roleOnlyAdminId, "ADMIN", teamId, null);
        MembershipTestHelper.insertUserRole(em, systemAdminId, "SYSTEM_ADMIN", null, null);
        em.flush();
        scheduleId = teamSchedule();
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @Test
    @DisplayName("AC1: 在籍メンバーのコメントは今と同じ userId・名前で anonymous=false")
    void AC1_在籍者のコメントは今と同じ() throws Exception {
        UUID c = comment(scheduleId, memberId, "在籍者のコメント", null);
        assertNamed(find(comments(adminId), c).path("author"), memberId);
    }

    @Test
    @DisplayName("AC2: 脱退・ロールだけの元管理者・SYSTEM_ADMIN のコメントは管理者にも名無し（author は anonymous=true で残す）")
    void AC2_非在籍者のコメントは名無し() throws Exception {
        UUID left = comment(scheduleId, leftId, "脱退者のコメント", null);
        UUID roleOnly = comment(scheduleId, roleOnlyAdminId, "ロールだけ元管理者のコメント", null);
        UUID sys = comment(scheduleId, systemAdminId, "運営のコメント", null);
        String body = raw("/api/v1/schedules/" + scheduleId + "/comments?size=50", adminId);
        JsonNode list = objectMapper.readTree(body).path("data");
        for (UUID id : List.of(left, roleOnly, sys)) {
            assertAnonymous(find(list, id).path("author"));
        }
        for (Long u : List.of(leftId, roleOnlyAdminId, systemAdminId)) {
            assertThat(body).doesNotContain(name(u));
        }
    }

    @Test
    @DisplayName("AC2: 同梱の返信と返信一覧でも名無しの判定が同じ")
    void AC2_返信でも名無し() throws Exception {
        UUID parent = comment(scheduleId, memberId, "親コメント", null);
        UUID reply = comment(scheduleId, leftId, "脱退者の返信", parent);
        em.createQuery("UPDATE ScheduleCommentEntity c SET c.replyCount = 1 WHERE c.id = :id")
                .setParameter("id", parent).executeUpdate();
        em.flush();
        em.clear();
        JsonNode replies = objectMapper.readTree(raw(
                "/api/v1/schedules/" + scheduleId + "/comments/" + parent + "/replies?size=50", adminId)).path("data");
        assertAnonymous(find(replies, reply).path("author"));
    }

    @Test
    @DisplayName("AC3: 退会受付中・孤児 ID のコメントも author を null で消さず anonymous=true で返す（500 にしない）")
    void AC3_退会者と孤児ID() throws Exception {
        UUID withdrawing = comment(scheduleId, memberId, "退会予定者のコメント", null);
        UUID orphan = comment(scheduleId, ORPHAN_USER_ID, "物理削除済み投稿者のコメント", null);
        em.createNativeQuery("UPDATE users SET deleted_at = NOW() WHERE id = :id")
                .setParameter("id", memberId).executeUpdate();
        em.flush();
        em.clear();
        JsonNode list = comments(adminId);
        assertAnonymous(find(list, withdrawing).path("author"));
        assertAnonymous(find(list, orphan).path("author"));
    }

    @Test
    @DisplayName("AC6: 名無しの本人（ロールだけの元管理者）は自分のコメントを canEdit=canDelete=true、管理者は他人の名無しコメントを canDelete=true")
    void AC6_フラグ() throws Exception {
        UUID own = comment(scheduleId, roleOnlyAdminId, "名無しの本人のコメント", null);
        UUID others = comment(scheduleId, leftId, "脱退者のコメント", null);
        JsonNode self = find(comments(roleOnlyAdminId), own);
        assertAnonymous(self.path("author"));
        assertThat(self.path("canEdit").asBoolean()).isTrue();
        assertThat(self.path("canDelete").asBoolean()).isTrue();
        JsonNode byAdmin = find(comments(adminId), others);
        assertThat(byAdmin.path("canDelete").asBoolean()).isTrue();
        assertThat(byAdmin.path("canEdit").asBoolean()).isFalse();
    }

    @Test
    @DisplayName("回帰（改訂4）: メンション候補は在籍メンバーを今と同じ userId・名前で返し、脱退者を含めない")
    void 回帰_メンション候補は今と同じ() throws Exception {
        JsonNode candidates = objectMapper.readTree(raw(
                "/api/v1/schedules/" + scheduleId + "/comments/mention-candidates?size=50", adminId)).path("data");
        boolean found = false;
        for (JsonNode c : candidates) {
            assertThat(c.path("userId").asLong()).as("脱退者は候補に出ない").isNotEqualTo(leftId);
            if (c.path("userId").asLong() == memberId) {
                found = true;
                assertThat(c.path("displayName").asText()).isEqualTo(name(memberId));
            }
        }
        assertThat(found).as("在籍メンバーが候補に出る: %s", candidates).isTrue();
    }

    @Test
    @DisplayName("AC25: 組織の予定で、配下に参加中のチームの在籍者のコメントは本名、チームを抜けると名無し")
    void AC25_組織予定の配下チーム在籍() throws Exception {
        Long orgAdmin = user("orgadmin");
        MembershipTestHelper.insertMembership(em, orgAdmin, ScopeType.ORGANIZATION, orgId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, orgAdmin, "ADMIN", null, orgId);
        ScheduleCommentTestFixtures.linkTeamToOrganization(em, teamId, orgId);
        em.flush();
        Long orgSchedule = scheduleRepository.save(ScheduleEntity.builder()
                .organizationId(orgId).title("名無し組織予定").startAt(LocalDateTime.of(2027, 1, 11, 10, 0))
                .endAt(LocalDateTime.of(2027, 1, 11, 12, 0)).eventType(EventType.OTHER)
                .visibility(ScheduleVisibility.MEMBERS_ONLY).minViewRole(MinViewRole.MEMBER_PLUS)
                .includeSupporters(false).status(ScheduleStatus.SCHEDULED).attendanceRequired(false)
                .allowProxyAttendance(true).isProxyAutoAccept(false).createdBy(orgAdmin).build()).getId();
        em.flush();
        UUID c = comment(orgSchedule, memberId, "配下チーム在籍者のコメント", null);
        String url = "/api/v1/schedules/" + orgSchedule + "/comments?size=50";
        assertNamed(find(objectMapper.readTree(raw(url, orgAdmin)).path("data"), c).path("author"), memberId);

        leave(memberId, "TEAM", teamId);
        em.flush();
        em.clear();
        assertAnonymous(find(objectMapper.readTree(raw(url, orgAdmin)).path("data"), c).path("author"));
    }

    // ═════════════════════════════════════════════════════════════════════
    // ヘルパー
    // ═════════════════════════════════════════════════════════════════════

    private JsonNode comments(Long viewer) throws Exception {
        return objectMapper.readTree(raw("/api/v1/schedules/" + scheduleId + "/comments?size=50", viewer))
                .path("data");
    }

    private String raw(String url, Long viewer) throws Exception {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(viewer.toString(), null, List.of()));
        MockHttpServletResponse res = mockMvc.perform(get(url)).andReturn().getResponse();
        String body = res.getContentAsString(StandardCharsets.UTF_8);
        assertThat(res.getStatus()).as("GET %s の応答: %s", url, body).isEqualTo(200);
        return body;
    }

    private void assertAnonymous(JsonNode author) {
        assertThat(author.isMissingNode() || author.isNull())
                .as("名無しの行でも author を消さず anonymous=true で返す").isFalse();
        assertThat(author.path("anonymous").asBoolean(false)).as("anonymous=true: %s", author).isTrue();
        assertThat(absent(author.path("userId"))).as("userId は返さない: %s", author).isTrue();
        assertThat(absent(author.path("displayName"))).as("displayName は返さない: %s", author).isTrue();
        assertThat(absent(author.path("avatarUrl"))).as("avatarUrl は返さない: %s", author).isTrue();
    }

    private void assertNamed(JsonNode author, Long userId) {
        assertThat(author.path("anonymous").isBoolean()).as("在籍の行も anonymous=false を明示: %s", author).isTrue();
        assertThat(author.path("anonymous").asBoolean()).isFalse();
        assertThat(author.path("userId").asLong()).isEqualTo(userId);
        assertThat(author.path("displayName").asText()).isEqualTo(name(userId));
    }

    private static boolean absent(JsonNode node) {
        return node.isMissingNode() || node.isNull();
    }

    private JsonNode find(JsonNode array, UUID id) {
        for (JsonNode node : array) {
            if (id.toString().equals(node.path("id").asText())) {
                return node;
            }
        }
        throw new AssertionError("id=" + id + " が応答に無い: " + array);
    }

    private Long teamSchedule() {
        Long id = scheduleRepository.save(ScheduleEntity.builder()
                .teamId(teamId).title("名無しチーム予定").startAt(LocalDateTime.of(2027, 1, 10, 10, 0))
                .endAt(LocalDateTime.of(2027, 1, 10, 12, 0)).eventType(EventType.PRACTICE)
                .visibility(ScheduleVisibility.MEMBERS_ONLY).minViewRole(MinViewRole.MEMBER_PLUS)
                .status(ScheduleStatus.SCHEDULED).attendanceRequired(true).allowProxyAttendance(true)
                .isProxyAutoAccept(false).createdBy(adminId).build()).getId();
        em.flush();
        em.clear();
        return id;
    }

    private UUID comment(Long schedule, Long author, String body, UUID parentId) {
        ScheduleCommentEntity saved = scheduleCommentRepository.save(ScheduleCommentEntity.builder()
                .scheduleId(schedule).userId(author).body(body).parentId(parentId).rootId(parentId)
                .depth(parentId == null ? 0 : 1).build());
        em.flush();
        em.clear();
        return saved.getId();
    }

    private String name(Long userId) {
        return "名無SC" + userId + "-" + nonce;
    }

    private Long user(String label) {
        Long id = ScheduleCommentTestFixtures.insertUser(em, "nns-" + label + "-" + nonce + "@example.com", "仮");
        em.createNativeQuery("UPDATE users SET display_name = :n WHERE id = :id")
                .setParameter("n", name(id)).setParameter("id", id).executeUpdate();
        return id;
    }

    private void leave(Long userId, String scopeType, Long scopeId) {
        em.createNativeQuery("UPDATE memberships SET left_at = NOW(), leave_reason = 'SELF' "
                        + "WHERE user_id = :u AND scope_type = :t AND scope_id = :s AND left_at IS NULL")
                .setParameter("u", userId).setParameter("t", scopeType).setParameter("s", scopeId).executeUpdate();
    }
}
