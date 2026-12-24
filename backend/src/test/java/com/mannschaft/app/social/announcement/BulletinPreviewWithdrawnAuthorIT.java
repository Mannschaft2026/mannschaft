package com.mannschaft.app.social.announcement;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.bulletin.entity.BulletinThreadEntity;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.organization.teamgroup.entity.OrgTeamGroupEntity;
import com.mannschaft.app.payment.PaymentItemType;
import com.mannschaft.app.payment.entity.ContentPaymentGateEntity;
import com.mannschaft.app.payment.entity.PaymentItemEntity;
import com.mannschaft.app.social.announcement.WithdrawnAuthorFixtures.AuthorState;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import com.mannschaft.app.team.entity.TeamOrgMembershipEntity;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.UUID;

import static com.mannschaft.app.social.announcement.WithdrawnAuthorFixtures.assertUserId;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * CMP-261218-1643 AC-5 試練（red 先行）: 掲示板スレッドを元にしたお知らせの本文プレビュー
 * （{@code GET .../announcements/{id}/preview} の {@code data.bulletinThread.author.id}）で、
 * 掲示板の投稿者が退会者（受付中・パージ済み・ID 0）なら明示 null にする。通常閲覧（チーム・組織の直属）と
 * 委任閲覧（組織告知の宛先チームの現役メンバー）の両方。有効・凍結は保持し、取消後は元に戻る。
 * 課金 LOCKED は本文秘匿・HIDDEN は 404 のまま。
 *
 * <p>お知らせの登録者（feed.authorId）と掲示板の投稿者（thread.authorId）は別人にする（登録者は有効な管理者）。
 * 実 Security フィルタ・実 MySQL・実課金判定。</p>
 *
 * <p>現状（red の理由）: BulletinThreadService#enrichThreads・BulletinAnnouncementPreviewReader#readThread が
 * {@code entity.getAuthorId()} をそのまま {@code AuthorDto.id} にする。</p>
 */
@AutoConfigureMockMvc
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261218-1643 AC-5 掲示板プレビューの退会者 author.id")
class BulletinPreviewWithdrawnAuthorIT extends AbstractMySqlIntegrationTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @PersistenceContext private EntityManager em;

    private String key;
    private Long teamId;
    private Long orgId;
    private Long eastTeam;
    private UUID east;
    private Long registrant;
    private Long teamMember;
    private Long orgMember;
    private Long eastMember;

    @BeforeEach
    void setUp() {
        key = UUID.randomUUID().toString().substring(0, 8);
        teamId = TeamOrgFixtureHelper.insertTeam(em, "掲示板試練チーム", "wd1643-bt-" + key);
        orgId = TeamOrgFixtureHelper.insertOrganization(em, "掲示板試練組織", "wd1643-bo-" + key);
        eastTeam = TeamOrgFixtureHelper.insertTeam(em, "東のチーム", "wd1643-be-" + key);
        OrgTeamGroupEntity group = OrgTeamGroupEntity.builder().organizationId(orgId).name("東" + key).build();
        em.persist(group);
        east = group.getId();
        em.persist(TeamOrgMembershipEntity.builder().teamId(eastTeam).organizationId(orgId)
                .status(TeamOrgMembershipEntity.Status.ACTIVE).groupId(east)
                .invitedAt(LocalDateTime.now().minusDays(2)).respondedAt(LocalDateTime.now().minusDays(1)).build());

        registrant = WithdrawnAuthorFixtures.saveUser(em, "wd1643-registrant-" + key);
        MembershipTestHelper.insertMembership(em, registrant, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, registrant, "ADMIN", teamId, null);
        MembershipTestHelper.insertMembership(em, registrant, ScopeType.ORGANIZATION, orgId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, registrant, "ADMIN", null, orgId);
        teamMember = WithdrawnAuthorFixtures.saveUser(em, "wd1643-bmember-" + key);
        MembershipTestHelper.insertMembership(em, teamMember, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        orgMember = WithdrawnAuthorFixtures.saveUser(em, "wd1643-bom-" + key);
        MembershipTestHelper.insertMembership(em, orgMember, ScopeType.ORGANIZATION, orgId, RoleKind.MEMBER);
        eastMember = WithdrawnAuthorFixtures.saveUser(em, "wd1643-beast-" + key);
        MembershipTestHelper.insertMembership(em, eastMember, ScopeType.TEAM, eastTeam, RoleKind.MEMBER);
        em.flush();
    }

    @ParameterizedTest(name = "投稿者={0}")
    @EnumSource(AuthorState.class)
    @DisplayName("AC-5 通常閲覧（チーム MEMBER）: 掲示板の投稿者が退会者なら bulletinThread.author.id=null、有効・凍結は保持")
    void ac5_チームの通常閲覧(AuthorState state) throws Exception {
        Long writer = WithdrawnAuthorFixtures.author(em, state);
        AnnouncementFeedEntity feed = threadFeed(AnnouncementScopeType.TEAM, teamId, writer, null);

        JsonNode data = preview(feed, teamMember);

        assertThat(data.path("accessState").asText()).as("前提: FULL").isEqualTo("FULL");
        assertThat(data.path("sourceUrl").isNull()).as("前提: 直属経路（sourceUrl あり）").isFalse();
        assertUserId(data.path("bulletinThread").path("author"), "id", writer, state.isWithdrawn(),
                "チーム通常閲覧・投稿者=" + state);
    }

    @ParameterizedTest(name = "投稿者={0}")
    @EnumSource(AuthorState.class)
    @DisplayName("AC-5 通常閲覧（組織直属 MEMBER）: 掲示板の投稿者が退会者なら bulletinThread.author.id=null、有効・凍結は保持")
    void ac5_組織の通常閲覧(AuthorState state) throws Exception {
        Long writer = WithdrawnAuthorFixtures.author(em, state);
        AnnouncementFeedEntity feed = threadFeed(AnnouncementScopeType.ORGANIZATION, orgId, writer, null);

        JsonNode data = preview(feed, orgMember);

        assertThat(data.path("accessState").asText()).isEqualTo("FULL");
        assertUserId(data.path("bulletinThread").path("author"), "id", writer, state.isWithdrawn(),
                "組織通常閲覧・投稿者=" + state);
    }

    @ParameterizedTest(name = "投稿者={0}")
    @EnumSource(AuthorState.class)
    @DisplayName("AC-5 委任閲覧（宛先チームの MEMBER）: 掲示板の投稿者が退会者なら bulletinThread.author.id=null、有効・凍結は保持")
    void ac5_委任閲覧(AuthorState state) throws Exception {
        Long writer = WithdrawnAuthorFixtures.author(em, state);
        AnnouncementFeedEntity feed = threadFeed(AnnouncementScopeType.ORGANIZATION, orgId, writer,
                "[\"" + east + "\"]");

        JsonNode data = preview(feed, eastMember);

        assertThat(data.path("accessState").asText()).isEqualTo("FULL");
        assertThat(data.path("sourceUrl").isNull()).as("前提: 委任経路（sourceUrl=null）").isTrue();
        assertUserId(data.path("bulletinThread").path("author"), "id", writer, state.isWithdrawn(),
                "委任閲覧・投稿者=" + state);
    }

    @Test
    @DisplayName("AC-5 退会受付の取消後は通常閲覧・委任閲覧とも bulletinThread.author.id が元の ID に戻る")
    void ac5_取消後は復元() throws Exception {
        Long writer = WithdrawnAuthorFixtures.author(em, AuthorState.PENDING);
        AnnouncementFeedEntity direct = threadFeed(AnnouncementScopeType.TEAM, teamId, writer, null);
        AnnouncementFeedEntity delegated = threadFeed(AnnouncementScopeType.ORGANIZATION, orgId, writer,
                "[\"" + east + "\"]");
        assertUserId(preview(direct, teamMember).path("bulletinThread").path("author"), "id", writer, true, "受付中・直");
        assertUserId(preview(delegated, eastMember).path("bulletinThread").path("author"), "id", writer, true,
                "受付中・委");

        WithdrawnAuthorFixtures.cancelWithdrawal(em, writer);

        assertUserId(preview(direct, teamMember).path("bulletinThread").path("author"), "id", writer, false, "取消後・直");
        assertUserId(preview(delegated, eastMember).path("bulletinThread").path("author"), "id", writer, false,
                "取消後・委");
    }

    @Test
    @DisplayName("AC-5 課金 LOCKED は従来どおり本文（bulletinThread）を返さず、HIDDEN は 404（投稿者が退会者でも）")
    void ac5_LOCKEDとHIDDENは従来どおり() throws Exception {
        Long writer = WithdrawnAuthorFixtures.author(em, AuthorState.PENDING);
        AnnouncementFeedEntity locked = threadFeed(AnnouncementScopeType.TEAM, teamId, writer, null);
        AnnouncementFeedEntity hidden = threadFeed(AnnouncementScopeType.TEAM, teamId, writer, null);
        gate(locked.getId(), false);
        gate(hidden.getId(), true);

        JsonNode data = preview(locked, teamMember);
        assertThat(data.path("accessState").asText()).isEqualTo("LOCKED");
        assertThat(data.path("bulletinThread").isNull()).as("LOCKED は本文秘匿").isTrue();
        // 投稿者欄だけを見る（JSON 全体の部分文字列は feedId 等の別の数値と偶然一致する）
        assertThat(data.has("bulletinThread") && data.has("blogPost")).as("本文のキーは欠落させない").isTrue();
        assertThat(data.path("blogPost").isNull()).as("LOCKED は本文秘匿").isTrue();
        assertThat(data.findValues("author")).as("投稿者欄を返さない。応答=%s", data).isEmpty();
        assertThat(data.findValues("authorId")).as("作者 ID を返さない。応答=%s", data).isEmpty();

        MvcResult res = previewRaw(hidden, teamMember);
        assertThat(res.getResponse().getStatus()).isEqualTo(404);
        assertThat(objectMapper.readTree(res.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .path("error").path("code").asText()).isEqualTo("ANNOUNCE_001");
    }

    // ───────── helpers ─────────

    /** 投稿者名が出るのは掲示板のスコープに在籍する人だけ（CMP-261222-2300）。利用者行の無い作者は対象外。 */
    private void enrollIfPresent(Long userId, ScopeType scopeType, Long scopeId) {
        em.flush();
        Number users = (Number) em.createNativeQuery("SELECT COUNT(*) FROM users WHERE id = :id")
                .setParameter("id", userId).getSingleResult();
        Number enrolled = (Number) em.createNativeQuery("SELECT COUNT(*) FROM memberships WHERE user_id = :u "
                        + "AND scope_type = :t AND scope_id = :s AND left_at IS NULL")
                .setParameter("u", userId).setParameter("t", scopeType.name()).setParameter("s", scopeId)
                .getSingleResult();
        if (users.longValue() > 0 && enrolled.longValue() == 0) {
            MembershipTestHelper.insertMembership(em, userId, scopeType, scopeId, RoleKind.MEMBER);
        }
    }

    /** 掲示板スレッド（投稿者 writer）を元にした PUBLIC のお知らせ（登録者は有効な管理者）。 */
    private AnnouncementFeedEntity threadFeed(AnnouncementScopeType scope, Long scopeId, Long writer, String groups) {
        BulletinThreadEntity thread = BulletinThreadEntity.builder()
                .scopeType(scope == AnnouncementScopeType.TEAM ? com.mannschaft.app.bulletin.ScopeType.TEAM
                        : com.mannschaft.app.bulletin.ScopeType.ORGANIZATION)
                .scopeId(scopeId).authorId(writer).title("退会者試練の掲示板").body("掲示板の本文").build();
        em.persist(thread);
        enrollIfPresent(writer, scope == AnnouncementScopeType.TEAM ? ScopeType.TEAM : ScopeType.ORGANIZATION, scopeId);
        AnnouncementFeedEntity feed = AnnouncementFeedEntity.builder().scopeType(scope).scopeId(scopeId)
                .sourceType(AnnouncementSourceType.BULLETIN_THREAD).sourceId(thread.getId()).authorId(registrant)
                .titleCache("掲示板のお知らせ").excerptCache("要約").visibility(AnnouncementVisibility.PUBLIC)
                .targetGroupIds(groups).build();
        em.persist(feed);
        em.flush();
        return feed;
    }

    private void gate(Long feedId, boolean titleHidden) {
        PaymentItemEntity item = PaymentItemEntity.builder().teamId(teamId).name("掲示板お知らせ購読")
                .type(PaymentItemType.MONTHLY_FEE).amount(BigDecimal.valueOf(100)).build();
        em.persist(item);
        em.persist(ContentPaymentGateEntity.builder().paymentItemId(item.getId()).contentType("ANNOUNCEMENT")
                .contentId(feedId).isTitleHidden(titleHidden).createdBy(registrant).build());
        em.flush();
    }

    private JsonNode preview(AnnouncementFeedEntity feed, Long viewer) throws Exception {
        MvcResult res = previewRaw(feed, viewer);
        String json = res.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(res.getResponse().getStatus()).as(json).isEqualTo(200);
        return objectMapper.readTree(json).path("data");
    }

    private MvcResult previewRaw(AnnouncementFeedEntity feed, Long viewer) throws Exception {
        em.flush();
        em.clear();
        String scope = feed.getScopeType() == AnnouncementScopeType.TEAM ? "teams" : "organizations";
        String path = "/api/v1/" + scope + "/" + feed.getScopeId() + "/announcements/" + feed.getId() + "/preview";
        return mockMvc.perform(get(path).servletPath(path).with(user(viewer.toString()))).andReturn();
    }
}
