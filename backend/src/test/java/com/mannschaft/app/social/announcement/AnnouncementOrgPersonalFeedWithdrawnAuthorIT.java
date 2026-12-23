package com.mannschaft.app.social.announcement;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.service.UserStatusLookupService;
import com.mannschaft.app.bulletin.entity.BulletinThreadEntity;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.organization.teamgroup.entity.OrgTeamGroupEntity;
import com.mannschaft.app.social.announcement.WithdrawnAuthorFixtures.AuthorState;
import com.mannschaft.app.social.announcement.WithdrawnAuthorProbe.Observed;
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
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import static com.mannschaft.app.social.announcement.WithdrawnAuthorFixtures.assertUserId;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * CMP-261218-1643 AC-2 試練（red 先行）: 組織のお知らせ一覧（{@code GET /api/v1/organizations/{orgId}/announcements}）と
 * 個人横断一覧（{@code GET /api/v1/announcements/me}）で、退会者の {@code authorId} を明示 null にする。
 *
 * <ul>
 *   <li>(a) /me の所属0件は空・未読0・退会者照会0回</li>
 *   <li>(b) 複数所属で所属外を含めず、SUPPORTER の可視範囲を維持</li>
 *   <li>(c) include_read=false/true で既読除外・未読数・固定ページメタ（nextCursor=null・hasNext=false）を維持</li>
 *   <li>(d) 組織の宛先内／宛先外チーム員・組織所属を分け、返却した行の作者だけを照会・匿名化（委任閲覧の行は組織一覧に出ず
 *       チームダッシュボード側。委任閲覧の本文プレビューは AC-5 の BulletinPreviewWithdrawnAuthorIT）</li>
 *   <li>(e) 他人・他組織の継続トークンは既存の 400（COMMON_001）で、退会者を照会しない</li>
 * </ul>
 *
 * <p>実 Security フィルタ・実 MySQL。照会の観測は {@link WithdrawnAuthorProbe}（UserStatusLookupService の委譲 proxy に
 * 一時 advisor を足して引数を記録し、退会判定 SELECT を数える）。Valkey（継続トークン）だけインメモリで裏打ちする。</p>
 */
@AutoConfigureMockMvc
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261218-1643 AC-2 組織・個人横断お知らせ一覧の退会者 authorId")
class AnnouncementOrgPersonalFeedWithdrawnAuthorIT extends AbstractMySqlIntegrationTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private UserStatusLookupService userStatusLookupService;
    @PersistenceContext private EntityManager em;

    private String key;
    private Long orgX;
    private Long orgY;
    private UUID east;
    private UUID west;
    private Long t1;
    private Long t2;
    private Long active;

    @BeforeEach
    void setUp() {
        key = UUID.randomUUID().toString().substring(0, 8);
        orgX = TeamOrgFixtureHelper.insertOrganization(em, "退会者試練の組織X", "wd1643-x-" + key);
        orgY = TeamOrgFixtureHelper.insertOrganization(em, "退会者試練の組織Y", "wd1643-y-" + key);
        east = saveGroup(orgX, "東");
        west = saveGroup(orgX, "西");
        t1 = TeamOrgFixtureHelper.insertTeam(em, "東のチーム", "wd1643-t1-" + key);
        t2 = TeamOrgFixtureHelper.insertTeam(em, "西のチーム", "wd1643-t2-" + key);
        affiliate(t1, orgX, east);
        affiliate(t2, orgX, west);
        active = WithdrawnAuthorFixtures.saveUser(em, "wd1643-active-" + key);
        em.flush();
    }

    // ═════════════════ (a) /me の所属0件 ═════════════════

    @Test
    @DisplayName("AC-2a /me: 所属0件なら data は空・未読0・退会者照会は0回（他人の退会者作者の告知があっても）")
    void ac2a_所属0件は空で照会しない() throws Exception {
        Long lonely = WithdrawnAuthorFixtures.saveUser(em, "wd1643-lonely-" + key);
        WithdrawnAuthorFixtures.feed(em, AnnouncementScopeType.TEAM, t1, WithdrawnAuthorFixtures.author(em,
                AuthorState.PENDING), AnnouncementVisibility.PUBLIC, active);

        Observed<JsonNode> res = WithdrawnAuthorProbe.observe(userStatusLookupService, () -> me(lonely, "false"));

        assertThat(res.value().path("data").isArray()).isTrue();
        assertThat(res.value().path("data")).isEmpty();
        assertThat(res.value().path("meta").path("unreadCount").asLong()).isZero();
        assertThat(res.lookupCount()).as("退会判定 SELECT").isZero();
        assertThat(res.filterExistingArgs()).as("filterExisting の呼び出し").isEmpty();
    }

    // ═════════════════ (b) 複数所属・SUPPORTER の範囲 ═════════════════

    @Test
    @DisplayName("AC-2b /me: チーム MEMBER＋組織 SUPPORTER の複数所属。所属外を含めず SUPPORTER の範囲を維持し、退会者は authorId=null")
    void ac2b_複数所属で範囲を維持し退会者はnull() throws Exception {
        Long viewer = WithdrawnAuthorFixtures.saveUser(em, "wd1643-multi-" + key);
        MembershipTestHelper.insertMembership(em, viewer, ScopeType.TEAM, t1, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, viewer, ScopeType.ORGANIZATION, orgX, RoleKind.SUPPORTER);
        Long pending = WithdrawnAuthorFixtures.author(em, AuthorState.PENDING);
        Long purged = WithdrawnAuthorFixtures.author(em, AuthorState.PURGED);

        Long teamMembers = WithdrawnAuthorFixtures.feed(em, AnnouncementScopeType.TEAM, t1, pending,
                AnnouncementVisibility.MEMBERS_AND_ABOVE, active).getId();
        Long teamPublicZero = WithdrawnAuthorFixtures.feed(em, AnnouncementScopeType.TEAM, t1, 0L,
                AnnouncementVisibility.PUBLIC, active).getId();
        Long orgSupporters = WithdrawnAuthorFixtures.feed(em, AnnouncementScopeType.ORGANIZATION, orgX, active,
                AnnouncementVisibility.SUPPORTERS_AND_ABOVE, active).getId();
        Long orgSupportersPurged = WithdrawnAuthorFixtures.feed(em, AnnouncementScopeType.ORGANIZATION, orgX, purged,
                AnnouncementVisibility.SUPPORTERS_AND_ABOVE, active).getId();
        Long orgMembersOnly = WithdrawnAuthorFixtures.feed(em, AnnouncementScopeType.ORGANIZATION, orgX, pending,
                AnnouncementVisibility.MEMBERS_AND_ABOVE, active).getId();
        Long notMine = WithdrawnAuthorFixtures.feed(em, AnnouncementScopeType.TEAM, t2, pending,
                AnnouncementVisibility.PUBLIC, active).getId();

        Observed<JsonNode> res = WithdrawnAuthorProbe.observe(userStatusLookupService, () -> me(viewer, "false"));
        JsonNode body = res.value();

        assertThat(ids(body)).as("所属内・可視範囲内だけ（SUPPORTER は MEMBERS を見ない・所属外は出ない）")
                .containsExactlyInAnyOrder(teamMembers, teamPublicZero, orgSupporters, orgSupportersPurged)
                .doesNotContain(orgMembersOnly, notMine);
        assertUserId(item(body, teamMembers), "authorId", pending, true, "チーム MEMBERS・受付中");
        assertUserId(item(body, teamPublicZero), "authorId", 0L, true, "チーム PUBLIC・ID 0");
        assertUserId(item(body, orgSupporters), "authorId", active, false, "組織 SUPPORTERS・有効");
        assertUserId(item(body, orgSupportersPurged), "authorId", purged, true, "組織 SUPPORTERS・パージ済み");
        assertThat(res.filterExistingArgs()).as("返却ページの作者集合で1回だけ照会（ID 0 は除く）")
                .containsExactly(Set.of(pending, active, purged));
        assertThat(res.lookupCount()).as("退会判定 SELECT は1回").isEqualTo(1);
    }

    // ═════════════════ (c) include_read ═════════════════

    @Test
    @DisplayName("AC-2c /me: include_read=false は既読を除外し未読数=件数、true は既読を含め未読数は未読だけ。どちらも nextCursor=null・hasNext=false で退会者は null")
    void ac2c_既読の扱いと固定メタを維持() throws Exception {
        Long viewer = WithdrawnAuthorFixtures.saveUser(em, "wd1643-reader-" + key);
        MembershipTestHelper.insertMembership(em, viewer, ScopeType.TEAM, t1, RoleKind.MEMBER);
        Long pending = WithdrawnAuthorFixtures.author(em, AuthorState.PENDING);
        Long unread = WithdrawnAuthorFixtures.feed(em, AnnouncementScopeType.TEAM, t1, pending,
                AnnouncementVisibility.PUBLIC, active).getId();
        Long read = WithdrawnAuthorFixtures.feed(em, AnnouncementScopeType.TEAM, t1, pending,
                AnnouncementVisibility.PUBLIC, active).getId();
        em.persist(AnnouncementReadStatusEntity.builder().announcementFeedId(read).userId(viewer).build());
        em.flush();

        JsonNode unreadOnly = me(viewer, "false");
        assertThat(ids(unreadOnly)).containsExactly(unread);
        assertThat(unreadOnly.path("meta").path("unreadCount").asLong()).isEqualTo(1);
        assertFixedMeta(unreadOnly);
        assertUserId(item(unreadOnly, unread), "authorId", pending, true, "include_read=false");

        JsonNode withRead = me(viewer, "true");
        assertThat(ids(withRead)).containsExactlyInAnyOrder(unread, read);
        assertThat(withRead.path("meta").path("unreadCount").asLong()).isEqualTo(1);
        assertThat(item(withRead, read).path("isRead").asBoolean()).isTrue();
        assertFixedMeta(withRead);
        assertUserId(item(withRead, unread), "authorId", pending, true, "include_read=true・未読");
        assertUserId(item(withRead, read), "authorId", pending, true, "include_read=true・既読");
    }

    // ═════════════════ (d) 組織: 宛先内／宛先外／組織所属 ═════════════════

    @Test
    @DisplayName("AC-2d 組織一覧: 宛先内チーム員・宛先外チーム員・組織直属 MEMBER で、返却した行の作者だけを照会し退会者は null（宛先付きの行の可否は従来どおり）")
    void ac2d_返却行だけ照会し匿名化() throws Exception {
        Long eastAuthor = WithdrawnAuthorFixtures.author(em, AuthorState.PENDING);
        Long westAuthor = WithdrawnAuthorFixtures.author(em, AuthorState.PURGED);
        Long allAuthor = WithdrawnAuthorFixtures.author(em, AuthorState.PENDING);
        Long eastFeed = orgThreadFeed(eastAuthor, "[\"" + east + "\"]");
        Long westFeed = orgThreadFeed(westAuthor, "[\"" + west + "\"]");
        Long allFeed = WithdrawnAuthorFixtures.feed(em, AnnouncementScopeType.ORGANIZATION, orgX, allAuthor,
                AnnouncementVisibility.PUBLIC, active).getId();
        Long activeFeed = WithdrawnAuthorFixtures.feed(em, AnnouncementScopeType.ORGANIZATION, orgX, active,
                AnnouncementVisibility.PUBLIC, active).getId();

        Long eastMember = WithdrawnAuthorFixtures.saveUser(em, "wd1643-east-" + key);
        MembershipTestHelper.insertMembership(em, eastMember, ScopeType.TEAM, t1, RoleKind.MEMBER);
        Long westMember = WithdrawnAuthorFixtures.saveUser(em, "wd1643-west-" + key);
        MembershipTestHelper.insertMembership(em, westMember, ScopeType.TEAM, t2, RoleKind.MEMBER);
        Long orgMember = WithdrawnAuthorFixtures.saveUser(em, "wd1643-om-" + key);
        MembershipTestHelper.insertMembership(em, orgMember, ScopeType.ORGANIZATION, orgX, RoleKind.MEMBER);
        em.flush();

        record Case(String label, Long viewer, List<Long> expected, Set<Long> authors) {
        }
        // 組織一覧は直属経路で読める行だけを返す（宛先チームへの委任閲覧の行はチームダッシュボード側に出る。
        // 委任閲覧の本文プレビューは AC-5 の BulletinPreviewWithdrawnAuthorIT で検査する）。宛先付きの行は
        // チーム員の組織一覧に出ないので、その作者を照会に含めないことを確かめる。
        List<Case> cases = List.of(
                new Case("宛先内（東）チーム員", eastMember, List.of(allFeed, activeFeed),
                        Set.of(allAuthor, active)),
                new Case("宛先外（西）チーム員", westMember, List.of(allFeed, activeFeed),
                        Set.of(allAuthor, active)),
                new Case("組織直属 MEMBER", orgMember, List.of(eastFeed, westFeed, allFeed, activeFeed),
                        Set.of(eastAuthor, westAuthor, allAuthor, active)));
        for (Case c : cases) {
            Observed<JsonNode> res = WithdrawnAuthorProbe.observe(userStatusLookupService, () -> orgList(c.viewer(),
                    orgX, null));
            JsonNode body = res.value();
            assertThat(ids(body)).as("%s: 一覧に出る告知は従来どおり", c.label())
                    .containsExactlyInAnyOrderElementsOf(c.expected());
            for (JsonNode item : body.path("data")) {
                long id = item.path("id").asLong();
                Long expectedAuthor = id == activeFeed ? active : null;
                assertUserId(item, "authorId", expectedAuthor, id != activeFeed, c.label() + " / 告知 " + id);
            }
            assertThat(res.filterExistingArgs()).as("%s: 返却した行の作者だけを1回で照会（見えない宛先の作者を含めない）",
                    c.label()).containsExactly(c.authors());
        }
    }

    // ═════════════════ (e) 継続トークン ═════════════════

    @Test
    @DisplayName("AC-2e 組織一覧: 他人の継続トークン・他組織への流用は既存の 400（COMMON_001）で、退会者を照会しない")
    void ac2e_他人他組織のトークンは400で照会しない() throws Exception {
        Map<String, String> store = stubValkeyWithMap();
        Long owner = WithdrawnAuthorFixtures.saveUser(em, "wd1643-owner-" + key);
        MembershipTestHelper.insertMembership(em, owner, ScopeType.ORGANIZATION, orgX, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, owner, ScopeType.ORGANIZATION, orgY, RoleKind.MEMBER);
        Long stranger = WithdrawnAuthorFixtures.saveUser(em, "wd1643-stranger-" + key);
        MembershipTestHelper.insertMembership(em, stranger, ScopeType.ORGANIZATION, orgX, RoleKind.MEMBER);
        for (int i = 0; i < 3; i++) {
            WithdrawnAuthorFixtures.feed(em, AnnouncementScopeType.ORGANIZATION, orgX,
                    WithdrawnAuthorFixtures.author(em, AuthorState.PENDING), AnnouncementVisibility.PUBLIC, active);
        }
        WithdrawnAuthorFixtures.feed(em, AnnouncementScopeType.ORGANIZATION, orgY,
                WithdrawnAuthorFixtures.author(em, AuthorState.PENDING), AnnouncementVisibility.PUBLIC, active);

        JsonNode first = orgList(owner, orgX, null, "1");
        assertThat(first.path("meta").path("hasNext").asBoolean()).as("前提: 続きがある").isTrue();
        long token = first.path("meta").path("nextCursor").asLong();
        assertThat(store).as("前提: 継続トークンを発行した").isNotEmpty();
        assertUserId(first.path("data").get(0), "authorId", null, true, "1ページ目");

        for (Object[] c : new Object[][] {{"他人のトークン", stranger, orgX}, {"他組織への流用", owner, orgY}}) {
            Long viewer = (Long) c[1];
            Long org = (Long) c[2];
            Observed<MvcResult> res = WithdrawnAuthorProbe.observe(userStatusLookupService, () -> {
                em.flush();
                String path = "/api/v1/organizations/" + org + "/announcements";
                return mockMvc.perform(get(path).servletPath(path).param("cursor", String.valueOf(token))
                        .with(user(viewer.toString()))).andReturn();
            });
            assertThat(res.value().getResponse().getStatus()).as("%s", c[0]).isEqualTo(400);
            JsonNode err = objectMapper.readTree(res.value().getResponse().getContentAsString(StandardCharsets.UTF_8));
            assertThat(err.path("error").path("code").asText()).as("%s", c[0]).isEqualTo("COMMON_001");
            assertThat(res.filterExistingArgs()).as("%s: 退会者を照会しない", c[0]).isEmpty();
            assertThat(res.lookupCount()).as("%s: 退会判定 SELECT なし", c[0]).isZero();
        }

        // 本人の続きは引ける（2ページ目でも退会者は null）
        JsonNode second = orgList(owner, orgX, token, "1");
        assertThat(second.path("data")).hasSize(1);
        assertUserId(second.path("data").get(0), "authorId", null, true, "2ページ目");
    }

    // ═════════════════ helpers ═════════════════

    private void assertFixedMeta(JsonNode body) {
        assertThat(body.path("meta").has("nextCursor")).isTrue();
        assertThat(body.path("meta").path("nextCursor").isNull()).as("個人横断は継続不能: nextCursor=null").isTrue();
        assertThat(body.path("meta").path("hasNext").asBoolean()).as("hasNext=false").isFalse();
    }

    @SuppressWarnings("unchecked")
    private Map<String, String> stubValkeyWithMap() {
        Map<String, String> store = new ConcurrentHashMap<>();
        ValueOperations<String, String> ops = Mockito.mock(ValueOperations.class);
        Mockito.when(redisTemplate.opsForValue()).thenReturn(ops);
        Mockito.when(ops.get(any())).thenAnswer(inv -> store.get(String.valueOf((Object) inv.getArgument(0))));
        Mockito.when(ops.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenAnswer(inv ->
                store.putIfAbsent(inv.getArgument(0), inv.getArgument(1)) == null);
        return store;
    }

    /** 組織 X の PUBLIC 告知（元は組織掲示板スレッド。宛先グループ指定）。 */
    private Long orgThreadFeed(Long feedAuthor, String groups) {
        BulletinThreadEntity thread = BulletinThreadEntity.builder()
                .scopeType(com.mannschaft.app.bulletin.ScopeType.ORGANIZATION).scopeId(orgX)
                .authorId(active).title("退会者試練の掲示板").body("掲示板の本文").build();
        em.persist(thread);
        AnnouncementFeedEntity feed = AnnouncementFeedEntity.builder().scopeType(AnnouncementScopeType.ORGANIZATION)
                .scopeId(orgX).sourceType(AnnouncementSourceType.BULLETIN_THREAD).sourceId(thread.getId())
                .authorId(feedAuthor).titleCache("宛先付きの告知").excerptCache("要約")
                .visibility(AnnouncementVisibility.PUBLIC).targetGroupIds(groups).build();
        em.persist(feed);
        em.flush();
        return feed.getId();
    }

    private JsonNode me(Long viewer, String includeRead) throws Exception {
        em.flush();
        em.clear();
        String path = "/api/v1/announcements/me";
        String json = mockMvc.perform(get(path).servletPath(path).param("include_read", includeRead)
                        .with(user(viewer.toString())))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return objectMapper.readTree(json);
    }

    private JsonNode orgList(Long viewer, Long org, Long cursor) throws Exception {
        return orgList(viewer, org, cursor, "50");
    }

    private JsonNode orgList(Long viewer, Long org, Long cursor, String limit) throws Exception {
        em.flush();
        em.clear();
        String path = "/api/v1/organizations/" + org + "/announcements";
        var request = get(path).servletPath(path).param("limit", limit).with(user(viewer.toString()));
        if (cursor != null) {
            request = request.param("cursor", cursor.toString());
        }
        MvcResult result = mockMvc.perform(request).andReturn();
        assertThat(result.getResponse().getStatus()).as(result.getResponse().getContentAsString()).isEqualTo(200);
        return objectMapper.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private static List<Long> ids(JsonNode body) {
        List<Long> ids = new ArrayList<>();
        body.path("data").forEach(item -> ids.add(item.path("id").asLong()));
        return ids;
    }

    private static JsonNode item(JsonNode body, Long id) {
        for (JsonNode item : body.path("data")) {
            if (item.path("id").asLong() == id) {
                return item;
            }
        }
        throw new AssertionError("一覧に告知 " + id + " が無い: " + body);
    }

    private UUID saveGroup(Long orgId, String name) {
        OrgTeamGroupEntity group = OrgTeamGroupEntity.builder().organizationId(orgId)
                .name(name + UUID.randomUUID().toString().substring(0, 8)).build();
        em.persist(group);
        return group.getId();
    }

    private void affiliate(Long teamId, Long orgId, UUID groupId) {
        em.persist(TeamOrgMembershipEntity.builder().teamId(teamId).organizationId(orgId)
                .status(TeamOrgMembershipEntity.Status.ACTIVE).groupId(groupId)
                .invitedAt(LocalDateTime.now().minusDays(2))
                .respondedAt(LocalDateTime.now().minusDays(1)).build());
    }
}
