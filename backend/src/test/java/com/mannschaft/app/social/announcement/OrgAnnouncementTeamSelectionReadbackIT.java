package com.mannschaft.app.social.announcement;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.bulletin.entity.BulletinThreadEntity;
import com.mannschaft.app.cms.PostStatus;
import com.mannschaft.app.cms.PostType;
import com.mannschaft.app.cms.Visibility;
import com.mannschaft.app.cms.entity.BlogPostEntity;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.dashboard.dto.TeamDashboardResponse;
import com.mannschaft.app.dashboard.service.DashboardService;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.payment.PaymentItemType;
import com.mannschaft.app.payment.entity.ContentPaymentGateEntity;
import com.mannschaft.app.payment.entity.PaymentItemEntity;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import com.mannschaft.app.team.entity.TeamOrgMembershipEntity;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * CMP-261231-1134（CMP-261020-1559 から分離）試練: 「チームを選ぶ」の 2 番目以降の宛先チームを、
 * Matcher を通るすべての経路で取りこぼさないこと・広がりすぎないこと（陣立て書 PR-B の AC-B1・B2・B2q・B2r・B6・B6m・B8）。
 *
 * <p><b>なぜ既存の IT で拾えなかったか</b>: 既存の IT は告知を {@code em.persist} した直後、同じ永続化文脈のまま観測する。
 * 文脈に残った Entity の {@code targetTeamIds} は Java が書いた空白なしの {@code [1,3]} なので、旧 Matcher の正規表現でも一致する。
 * 本 IT は観測の前に必ず {@code flush}・{@code clear} し、MySQL の JSON 列の正規化 {@code [1, 3]}（AC-B0 の実測）を読み戻させる。
 * 告知は「修正前の形で直接入れた過去の告知」（AC-B8）と同じく、空白なしの {@code [t1,t3]} を DB に直接保存する。</p>
 *
 * <p>fixture の共通条件（陣立て書 M1）: T1〜T4 は公開チーム・組織 X に ACTIVE 加盟（グループなし）。TEAM_NOTICES は既定（最低ロール PUBLIC・
 * 掲示板機能 ON）。閲覧者は<b>組織 X に直属で在籍しない</b>（直属ありは名前に明記）。SYSTEM_ADMIN は組織 ADMIN と兼任させない。
 * 作者 AUTHOR は組織 X の ADMIN（閲覧者とは別人）。</p>
 *
 * <p>red の理由（main）: T3 は {@code [t1, t3]} の 2 番目なので、旧 Matcher の {@code [\[,]t3[,\]]} が空白で外れる。
 * T1（先頭）・宛先外・他組織・SYSTEM_ADMIN の結果は修正の前後で変わらない対照。</p>
 */
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261231-1134 チームを選ぶ [t1,t3] の 2 番目の宛先チーム（読み戻し後）")
class OrgAnnouncementTeamSelectionReadbackIT extends AbstractMySqlIntegrationTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private DashboardService dashboardService;
    @Autowired private ObjectMapper objectMapper;
    @PersistenceContext private EntityManager em;

    private Long orgX;
    private Long orgY;
    private Long t1;
    private Long t2;
    private Long t3;
    private Long t4;
    private Long ty;
    private Long author;
    private Long authorY;
    private Map<String, Long> people;
    private String key;

    @BeforeEach
    void setUp() {
        key = UUID.randomUUID().toString().substring(0, 8);
        orgX = TeamOrgFixtureHelper.insertOrganization(em, "宛先2番目の組織X", "ts-x-" + key);
        orgY = TeamOrgFixtureHelper.insertOrganization(em, "他組織Y", "ts-y-" + key);
        t1 = TeamOrgFixtureHelper.insertTeam(em, "T1", "ts-t1-" + key);
        t2 = TeamOrgFixtureHelper.insertTeam(em, "T2", "ts-t2-" + key);
        t3 = TeamOrgFixtureHelper.insertTeam(em, "T3", "ts-t3-" + key);
        t4 = TeamOrgFixtureHelper.insertTeam(em, "T4", "ts-t4-" + key);
        ty = TeamOrgFixtureHelper.insertTeam(em, "TY", "ts-ty-" + key);
        for (Long t : List.of(t1, t2, t3, t4)) {
            affiliate(t, orgX);
        }
        affiliate(ty, orgY);

        author = saveUser("author-" + key);
        MembershipTestHelper.insertMembership(em, author, ScopeType.ORGANIZATION, orgX, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, author, "ADMIN", null, orgX);
        authorY = saveUser("author-y-" + key);
        MembershipTestHelper.insertMembership(em, authorY, ScopeType.ORGANIZATION, orgY, RoleKind.MEMBER);

        people = new LinkedHashMap<>();
        people.put("M1", teamPerson("m1", t1, RoleKind.MEMBER));
        people.put("M2", teamPerson("m2", t2, RoleKind.MEMBER));
        people.put("M3", teamPerson("m3", t3, RoleKind.MEMBER));
        people.put("M4", teamPerson("m4", t4, RoleKind.MEMBER));
        Long a3 = teamPerson("a3", t3, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, a3, "ADMIN", t3, null);
        people.put("A3", a3);
        people.put("S3", teamPerson("s3", t3, RoleKind.SUPPORTER));
        // T2 の ADMIN と T3 の SUPPORTER の兼任（宛先外 T2 の役割は数えない）
        Long a2s3 = teamPerson("a2s3", t2, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, a2s3, "ADMIN", t2, null);
        MembershipTestHelper.insertMembership(em, a2s3, ScopeType.TEAM, t3, RoleKind.SUPPORTER);
        people.put("A2S3", a2s3);
        // T3 の GUEST（user_roles だけ・memberships 行なし）
        Long g3 = saveUser("g3-" + key);
        MembershipTestHelper.insertUserRole(em, g3, "GUEST", t3, null);
        people.put("G3", g3);
        people.put("MY", teamPerson("my", ty, RoleKind.MEMBER));
        // SYSTEM_ADMIN だけ（組織 ADMIN と兼任させない）
        Long sa = saveUser("sa-" + key);
        MembershipTestHelper.insertUserRole(em, sa, "SYSTEM_ADMIN", null, null);
        people.put("SA", sa);
        em.flush();
    }

    // ═════════════════════ AC-B1 ダッシュボードの BE の応答 ═════════════════════

    @Test
    @DisplayName("AC-B1 [t1,t3] 宛ての告知は T1・T3 の応答に含まれ、T2・T4 の応答には ID・タイトル・抜粋・元の情報が1つも無い")
    void b1_dashboardShowsOnT1AndT3Only() {
        AnnouncementFeedEntity feed = bulletinFeed(AnnouncementVisibility.MEMBERS_AND_ABOVE, t1, t3);

        assertThat(teamNotice("M1", t1, feed.getId())).as("T1（先頭）").isPresent();
        assertThat(teamNotice("M3", t3, feed.getId())).as("T3（2 番目。読み戻しは [t1, t3]）").isPresent();
        for (String[] c : new String[][] {{"M2", "T2"}, {"M4", "T4"}}) {
            Long team = "T2".equals(c[1]) ? t2 : t4;
            List<Map<String, Object>> items = teamNotices(people.get(c[0]), team);
            assertThat(items).as(c[1] + " の応答に ID が無い")
                    .noneMatch(i -> ((Number) i.get("id")).longValue() == feed.getId());
            assertThat(items).as(c[1] + " の応答にタイトル・抜粋・元の ID が無い")
                    .noneMatch(i -> feed.getTitleCache().equals(i.get("title_cache"))
                            || feed.getExcerptCache().equals(i.get("excerpt_cache"))
                            || Long.valueOf(feed.getSourceId()).equals(asLong(i.get("source_id"))));
        }
    }

    // ═════════════════════ AC-B2 閲覧資格（プレビュー・単件の既読） ═════════════════════

    @Nested
    @DisplayName("AC-B2 閲覧資格（掲示板の告知・すべて直属なし）")
    class B2 {

        @Test
        @DisplayName("T3 の MEMBER（核心）: MEMBERS 告知が T3 のダッシュボードに出て、プレビューは委任 200（sourceUrl=null・attachments=[]）、単件の既読ができる")
        void t3MemberIsDelegated() throws Exception {
            AnnouncementFeedEntity feed = bulletinFeed(AnnouncementVisibility.MEMBERS_AND_ABOVE, t1, t3);

            assertThat(teamNotice("M3", t3, feed.getId())).as("T3 のダッシュボード").isPresent();
            assertThat(observePreview(feed, "M3")).isEqualTo("委");
            assertThat(singleReadStatus(feed, "M3")).isEqualTo(200);
            assertThat(countRead(feed.getId(), people.get("M3"))).isEqualTo(1);
        }

        @Test
        @DisplayName("T3 の ADMIN: MEMBERS 告知が出て、プレビューは委任 200（委任の上限は MEMBER）、単件の既読ができる")
        void t3AdminIsDelegatedCappedAtMember() throws Exception {
            AnnouncementFeedEntity feed = bulletinFeed(AnnouncementVisibility.MEMBERS_AND_ABOVE, t1, t3);

            assertThat(teamNotice("A3", t3, feed.getId())).as("T3 のダッシュボード").isPresent();
            assertThat(observePreview(feed, "A3")).isEqualTo("委");
            assertThat(singleReadStatus(feed, "A3")).isEqualTo(200);
        }

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"S3", "A2S3"})
        @DisplayName("T3 の純 SUPPORTER／T2 ADMIN 兼 T3 SUPPORTER: MEMBERS 告知は出ず 404（修正の前後で同じ対照）")
        void t3SupporterDoesNotSeeMembersFeed(String who) throws Exception {
            AnnouncementFeedEntity feed = bulletinFeed(AnnouncementVisibility.MEMBERS_AND_ABOVE, t1, t3);

            assertThat(teamNotice(who, t3, feed.getId())).as("T3 のダッシュボード").isEmpty();
            assertThat(observePreview(feed, who)).isEqualTo("404");
            assertThat(singleReadStatus(feed, who)).isEqualTo(404);
            assertThat(countRead(feed.getId(), people.get(who))).isZero();
        }

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"S3", "A2S3"})
        @DisplayName("T3 の純 SUPPORTER／T2 ADMIN 兼 T3 SUPPORTER: SUPPORTERS 告知は T3 のダッシュボードに出て、プレビュー 200・単件の既読ができる")
        void t3SupporterSeesSupportersFeed(String who) throws Exception {
            AnnouncementFeedEntity feed = bulletinFeed(AnnouncementVisibility.SUPPORTERS_AND_ABOVE, t1, t3);

            assertThat(teamNotice(who, t3, feed.getId())).as("T3 のダッシュボード").isPresent();
            assertThat(observePreview(feed, who)).isEqualTo("委");
            assertThat(singleReadStatus(feed, who)).isEqualTo(200);
        }

        @ParameterizedTest(name = "告知={0}")
        @ValueSource(strings = {AnnouncementVisibility.MEMBERS_AND_ABOVE, AnnouncementVisibility.SUPPORTERS_AND_ABOVE})
        @DisplayName("T2 だけ: T2 の応答に出ず、プレビュー・単件の既読は 404（対照）")
        void t2OnlyIsOutside(String visibility) throws Exception {
            AnnouncementFeedEntity feed = bulletinFeed(visibility, t1, t3);

            assertThat(teamNotice("M2", t2, feed.getId())).isEmpty();
            assertThat(observePreview(feed, "M2")).isEqualTo("404");
            assertThat(singleReadStatus(feed, "M2")).isEqualTo(404);
        }

        @Test
        @DisplayName("T2 だけの人が T3 のダッシュボードを直打ちしても、MEMBERS 告知は出ない（入口で拒否されるか、一覧に無い）")
        void t2OnlyOpeningT3DashboardDoesNotSeeMembersFeed() {
            AnnouncementFeedEntity feed = bulletinFeed(AnnouncementVisibility.MEMBERS_AND_ABOVE, t1, t3);
            flushAndClear();
            TeamDashboardResponse response;
            try {
                response = dashboardService.getTeamDashboard(people.get("M2"), t3, "WEEK");
            } catch (BusinessException denied) {
                return;
            }
            List<Map<String, Object>> items = response.getTeamNotices() == null ? List.of() : response.getTeamNotices();
            assertThat(items).noneMatch(i -> ((Number) i.get("id")).longValue() == feed.getId());
        }

        @ParameterizedTest(name = "告知={0}")
        @ValueSource(strings = {AnnouncementVisibility.MEMBERS_AND_ABOVE, AnnouncementVisibility.SUPPORTERS_AND_ABOVE})
        @DisplayName("他の組織だけ・SYSTEM_ADMIN だけ: プレビューは 404 で本文が同じ（対照）")
        void outsidersGetIdenticalNotFound(String visibility) throws Exception {
            AnnouncementFeedEntity feed = bulletinFeed(visibility, t1, t3);

            String my = previewBody(feed, "MY", 404);
            String sa = previewBody(feed, "SA", 404);
            assertThat(objectMapper.readTree(my).path("error").path("code").asText()).isEqualTo("ANNOUNCE_001");
            assertThat(objectMapper.readTree(sa).path("error").path("code"))
                    .isEqualTo(objectMapper.readTree(my).path("error").path("code"));
            assertThat(objectMapper.readTree(sa).path("data").isMissingNode()).isTrue();
        }

        @Test
        @DisplayName("T3 の MEMBER・告知の課金 HIDDEN: ダッシュボードに出ず、プレビュー 404・既読0（陽性対照は t3MemberIsDelegated）")
        void hiddenAnnouncementStaysHidden() throws Exception {
            AnnouncementFeedEntity feed = bulletinFeed(AnnouncementVisibility.MEMBERS_AND_ABOVE, t1, t3);
            addOrgGate("ANNOUNCEMENT", feed.getId(), true);

            assertThat(teamNotice("M3", t3, feed.getId())).isEmpty();
            assertThat(observePreview(feed, "M3")).isEqualTo("404");
            readBatchMarked(List.of(feed.getId()), "M3");
            assertThat(countRead(feed.getId(), people.get("M3"))).isZero();
        }

        @Test
        @DisplayName("非公開チームの SUPPORTER は、告知の判定とは別にダッシュボードの入口で 403 COMMON_002（対照）")
        void privateTeamSupporterIsDeniedAtDashboardEntry() {
            Long tp = TeamOrgFixtureHelper.insertTeam(em, "TP", "ts-tp-" + key);
            em.createNativeQuery("UPDATE teams SET visibility = 'MEMBERS_AND_ABOVE' WHERE id = :id").setParameter("id", tp)
                    .executeUpdate();
            affiliate(tp, orgX);
            Long sp = teamPerson("sp", tp, RoleKind.SUPPORTER);
            bulletinFeed(AnnouncementVisibility.SUPPORTERS_AND_ABOVE, t1, tp);
            flushAndClear();

            assertThatThrownBy(() -> dashboardService.getTeamDashboard(sp, tp, "WEEK"))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(e -> assertThat(((BusinessException) e).getErrorCode().getCode()).isEqualTo("COMMON_002"));
        }
    }

    // ═════════════════════ AC-B2d（第7回 M1）両方の宛先チームに所属する者の Qa の上昇 ═════════════════════

    @Nested
    @DisplayName("AC-B2d Qa の上限（直属なし・課金制限なし・[t1,t3] 宛て。delegatedRole は一致した宛先チームの役割の最大）")
    class B2dQa {

        @Test
        @DisplayName("宛先 T1 SUPPORTER 兼 宛先 T3 MEMBER: Qa は SUPPORTER → MEMBER。MEMBERS 告知のプレビューは委任 200・単件の既読と read-batch が許可、SUPPORTERS 告知×会員限定ブログも委任 200。T1 のダッシュボードには MEMBERS 告知は出ない")
        void supporterOfT1AndMemberOfT3RisesToMember() throws Exception {
            Long u = teamPerson("s1m3", t1, RoleKind.SUPPORTER);
            MembershipTestHelper.insertMembership(em, u, ScopeType.TEAM, t3, RoleKind.MEMBER);
            people.put("S1M3", u);
            AnnouncementFeedEntity members = bulletinFeed(AnnouncementVisibility.MEMBERS_AND_ABOVE, t1, t3);
            AnnouncementFeedEntity membersForBatch = bulletinFeed(AnnouncementVisibility.MEMBERS_AND_ABOVE, t1, t3);
            AnnouncementFeedEntity supportersOverMembersBlog = blogFeed(AnnouncementVisibility.SUPPORTERS_AND_ABOVE,
                    Visibility.MEMBERS_AND_ABOVE, t1, t3);

            assertThat(teamNotice("S1M3", t1, members.getId())).as("T1（SUPPORTER）のダッシュボードには前後とも出ない")
                    .isEmpty();
            assertThat(observePreview(members, "S1M3")).as("MEMBERS 告知のプレビュー").isEqualTo("委");
            assertThat(observePreview(supportersOverMembersBlog, "S1M3")).as("SUPPORTERS 告知×会員限定ブログ")
                    .isEqualTo("委");
            assertThat(singleReadStatus(members, "S1M3")).as("単件の既読").isEqualTo(200);
            assertThat(readBatchMarked(List.of(membersForBatch.getId()), "S1M3")).as("read-batch").isEqualTo(1);
        }

        @Test
        @DisplayName("宛先 T1 MEMBER 兼 宛先 T3 SUPPORTER: 前後とも Qa は MEMBER（MEMBERS 告知は委任 200。対照）")
        void memberOfT1AndSupporterOfT3StaysMember() throws Exception {
            Long u = teamPerson("m1s3", t1, RoleKind.MEMBER);
            MembershipTestHelper.insertMembership(em, u, ScopeType.TEAM, t3, RoleKind.SUPPORTER);
            people.put("M1S3", u);
            AnnouncementFeedEntity members = bulletinFeed(AnnouncementVisibility.MEMBERS_AND_ABOVE, t1, t3);

            assertThat(observePreview(members, "M1S3")).isEqualTo("委");
            assertThat(singleReadStatus(members, "M1S3")).isEqualTo(200);
        }

        @Test
        @DisplayName("宛先 T1 SUPPORTER 兼 宛先外 T2 ADMIN: 前後とも Qa は SUPPORTER（MEMBERS 告知は 404・既読不可、SUPPORTERS 告知×会員限定ブログも 404。対照）")
        void supporterOfT1AndAdminOfOutsideT2StaysSupporter() throws Exception {
            Long u = teamPerson("s1a2", t1, RoleKind.SUPPORTER);
            MembershipTestHelper.insertMembership(em, u, ScopeType.TEAM, t2, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, u, "ADMIN", t2, null);
            people.put("S1A2", u);
            AnnouncementFeedEntity members = bulletinFeed(AnnouncementVisibility.MEMBERS_AND_ABOVE, t1, t3);
            AnnouncementFeedEntity supportersOverMembersBlog = blogFeed(AnnouncementVisibility.SUPPORTERS_AND_ABOVE,
                    Visibility.MEMBERS_AND_ABOVE, t1, t3);

            assertThat(observePreview(members, "S1A2")).isEqualTo("404");
            assertThat(observePreview(supportersOverMembersBlog, "S1A2")).isEqualTo("404");
            assertThat(singleReadStatus(members, "S1A2")).isEqualTo(404);
            assertThat(countRead(members.getId(), people.get("S1A2"))).isZero();
        }
    }

    // ═════════════════════ AC-B2q 組織一覧・未読件数 ═════════════════════

    @Nested
    @DisplayName("AC-B2q 組織一覧・ページ内の未読件数（T3 だけの人・直属なし）")
    class B2q {

        @Test
        @DisplayName("PUBLIC×公開記事は Qd が成り立つので一覧に出て未読に数える。既読にすると ID は残り未読件数が減る")
        void publicFeedAppearsForT3Only() throws Exception {
            AnnouncementFeedEntity feed = blogFeed(AnnouncementVisibility.PUBLIC, Visibility.PUBLIC, t1, t3);
            AnnouncementFeedEntity allTeams = blogFeed(AnnouncementVisibility.PUBLIC, Visibility.PUBLIC);

            OrgList before = orgList("M3");
            assertThat(before.ids()).as("陽性対照: 全チーム宛ての PUBLIC×公開記事は一覧に出る（一覧の入口を通れている）")
                    .contains(allTeams.getId());
            assertThat(before.ids()).as("一覧の ID").contains(feed.getId());
            long unreadBefore = before.unreadCount();
            assertThat(unreadBefore).as("ページ内の未読件数").isGreaterThanOrEqualTo(1);

            assertThat(singleReadStatus(feed, "M3")).isEqualTo(200);
            OrgList after = orgList("M3");
            assertThat(after.ids()).as("既読にしても ID は残る").contains(feed.getId());
            assertThat(after.unreadCount()).as("未読件数が1減る").isEqualTo(unreadBefore - 1);
        }

        @Test
        @DisplayName("MEMBERS×会員限定（Qa だけ）・PUBLIC×会員限定記事・宛先外（T2 だけ）は一覧に出ない（D08 の対照）")
        void nonQdFeedsStayOutOfList() throws Exception {
            AnnouncementFeedEntity membersOnly = blogFeed(AnnouncementVisibility.MEMBERS_AND_ABOVE,
                    Visibility.MEMBERS_AND_ABOVE, t1, t3);
            AnnouncementFeedEntity publicOverMembers = blogFeed(AnnouncementVisibility.PUBLIC,
                    Visibility.MEMBERS_AND_ABOVE, t1, t3);
            AnnouncementFeedEntity publicOpen = blogFeed(AnnouncementVisibility.PUBLIC, Visibility.PUBLIC, t1, t3);

            assertThat(orgList("M3").ids()).doesNotContain(membersOnly.getId(), publicOverMembers.getId());
            assertThat(orgList("M2").ids()).as("T2 だけ").doesNotContain(publicOpen.getId());
        }

        @Test
        @DisplayName("T3 だけの GUEST（memberships 行なし）: PUBLIC×公開ブログは一覧に出てプレビュー 200・既読の資格が成り立つ。掲示板・会員限定は 404、ダッシュボードは 403 のまま")
        void guestOfT3() throws Exception {
            AnnouncementFeedEntity open = blogFeed(AnnouncementVisibility.PUBLIC, Visibility.PUBLIC, t1, t3);
            AnnouncementFeedEntity allTeams = blogFeed(AnnouncementVisibility.PUBLIC, Visibility.PUBLIC);
            AnnouncementFeedEntity members = blogFeed(AnnouncementVisibility.PUBLIC, Visibility.MEMBERS_AND_ABOVE, t1, t3);
            AnnouncementFeedEntity thread = bulletinFeed(AnnouncementVisibility.PUBLIC, t1, t3);

            List<Long> listed = orgList("G3").ids();
            assertThat(listed).as("陽性対照: 全チーム宛ての PUBLIC×公開記事").contains(allTeams.getId());
            assertThat(listed).contains(open.getId());
            assertThat(previewStatus(open, "G3")).isEqualTo(200);
            assertThat(singleReadStatus(open, "G3")).isEqualTo(200);
            assertThat(observePreview(members, "G3")).isEqualTo("404");
            assertThat(observePreview(thread, "G3")).isEqualTo("404");
            flushAndClear();
            assertThatThrownBy(() -> dashboardService.getTeamDashboard(people.get("G3"), t3, "WEEK"))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(e -> assertThat(((BusinessException) e).getErrorCode().getCode()).isEqualTo("COMMON_002"));
        }
    }

    // ═════════════════════ AC-B2r 組織の read-all は Matcher を通らない（前後で同じ） ═════════════════════

    @Test
    @DisplayName("AC-B2r 組織の read-all は宛先の判定を通らない: T3 だけの MEMBER の markedCount と書かれた ID の集合は宛先の照合に依らない")
    void b2r_readAllIsIndependentOfMatcher() throws Exception {
        AnnouncementFeedEntity pub13 = bulletinFeed(AnnouncementVisibility.PUBLIC, t1, t3);
        AnnouncementFeedEntity pub12 = bulletinFeed(AnnouncementVisibility.PUBLIC, t1, t2);
        AnnouncementFeedEntity mem13 = bulletinFeed(AnnouncementVisibility.MEMBERS_AND_ABOVE, t1, t3);
        flushAndClear();

        MvcResult result = mockMvc.perform(post("/api/v1/organizations/{o}/announcements/read-all", orgX)
                .with(user(people.get("M3").toString()))).andReturn();
        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        long marked = objectMapper.readTree(result.getResponse().getContentAsString())
                .path("data").path("markedCount").asLong();
        List<Long> written = readFeedIds(people.get("M3"));
        System.out.println("AC-B2r RECORD markedCount=" + marked + " written=" + written
                + " pub13=" + pub13.getId() + " pub12=" + pub12.getId() + " mem13=" + mem13.getId());

        // read-all は「役割→可視性→findUnreadIdsByScope」で、宛先（[t1,t3] か [t1,t2] か）を見ない。
        // 宛先の違う pub13・pub12 は同じ扱いになり、②の修正でこの集合は変わらない（S1 の是正は別行）。
        // main（修正前）で実測した値を固定する: markedCount=2・書かれた ID={pub13, pub12}。mem13 は除かれる。
        assertThat(written).as("宛先の照合に依らず pub13 と pub12 は同じ扱いで書かれる")
                .containsExactlyInAnyOrder(pub13.getId(), pub12.getId());
        assertThat(marked).isEqualTo(2);
    }

    // ═════════════════════ AC-B6 read-batch の混在 ═════════════════════

    @Nested
    @DisplayName("AC-B6 read-batch の混在（T3 の MEMBER）")
    class B6 {

        @Test
        @DisplayName("[t1,t3] の未読だけが既読になり、[t1,t2]・他組織・存在しない ID・重複・期限切れ・元削除済み・HIDDEN は書かない。再送は0件")
        void mixedBatch() throws Exception {
            AnnouncementFeedEntity target = bulletinFeed(AnnouncementVisibility.MEMBERS_AND_ABOVE, t1, t3);
            AnnouncementFeedEntity other = bulletinFeed(AnnouncementVisibility.MEMBERS_AND_ABOVE, t1, t2);
            AnnouncementFeedEntity foreign = foreignFeed();
            AnnouncementFeedEntity expired = bulletinFeed(AnnouncementVisibility.MEMBERS_AND_ABOVE, t1, t3);
            markExpired(expired.getId());
            AnnouncementFeedEntity sourceDeleted = bulletinFeed(AnnouncementVisibility.MEMBERS_AND_ABOVE, t1, t3);
            markSourceDeleted(sourceDeleted.getId());
            AnnouncementFeedEntity hidden = bulletinFeed(AnnouncementVisibility.MEMBERS_AND_ABOVE, t1, t3);
            addOrgGate("ANNOUNCEMENT", hidden.getId(), true);
            long missing = missingId();

            int marked = readBatchMarked(List.of(target.getId(), other.getId(), foreign.getId(), missing,
                    target.getId(), expired.getId(), sourceDeleted.getId(), hidden.getId()), "M3");

            assertThat(marked).isEqualTo(1);
            assertThat(readFeedIds(people.get("M3"))).containsExactly(target.getId());
            assertThat(readBatchMarked(List.of(target.getId()), "M3")).as("再送").isZero();
        }

        @Test
        @DisplayName("50 件ちょうど（[t1,t3] を含む）は受け付けて [t1,t3] だけを既読にする")
        void fiftyIdsBoundary() throws Exception {
            AnnouncementFeedEntity target = bulletinFeed(AnnouncementVisibility.MEMBERS_AND_ABOVE, t1, t3);
            long base = missingId();
            List<Long> ids = new ArrayList<>();
            ids.add(target.getId());
            for (int i = 1; i < 50; i++) {
                ids.add(base + i);
            }
            assertThat(readBatchMarked(ids, "M3")).isEqualTo(1);
        }
    }

    // ═════════════════════ AC-B6m 管理操作の入口 ═════════════════════

    @Nested
    @DisplayName("AC-B6m 削除・ピン留めの入口")
    class B6m {

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"M3", "A3"})
        @DisplayName("閲覧できる T3 の MEMBER・ADMIN（直属なし・組織の操作権限なし）: 他人の告知の DELETE・PATCH pin は 403 ANNOUNCE_002 で行は不変")
        void visibleButNotPermitted(String who) throws Exception {
            AnnouncementFeedEntity feed = bulletinFeed(AnnouncementVisibility.MEMBERS_AND_ABOVE, t1, t3);
            Map<String, Object> before = row(feed.getId());

            assertError(deleteFeed(feed.getId(), who), 403, "ANNOUNCE_002");
            assertError(pinFeed(feed.getId(), who), 403, "ANNOUNCE_002");
            assertThat(row(feed.getId())).as("行は存在し続け、ピン留め・元削除の列は不変").isEqualTo(before);
        }

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"M2", "MY", "SA"})
        @DisplayName("宛先外・他の組織・SYSTEM_ADMIN だけ: 404 ANNOUNCE_001 で行は不変（対照）")
        void invisibleIsNotFound(String who) throws Exception {
            AnnouncementFeedEntity feed = bulletinFeed(AnnouncementVisibility.MEMBERS_AND_ABOVE, t1, t3);
            Map<String, Object> before = row(feed.getId());

            assertError(deleteFeed(feed.getId(), who), 404, "ANNOUNCE_001");
            assertError(pinFeed(feed.getId(), who), 404, "ANNOUNCE_001");
            assertThat(row(feed.getId())).isEqualTo(before);
        }

        @Test
        @DisplayName("存在しない ID は 404 ANNOUNCE_001（対照）")
        void missingIsNotFound() throws Exception {
            long missing = missingId();
            assertError(deleteFeed(missing, "M3"), 404, "ANNOUNCE_001");
            assertError(pinFeed(missing, "M3"), 404, "ANNOUNCE_001");
        }

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"LIVE", "EXPIRED", "SOURCE_DELETED"})
        @DisplayName("作者本人（T3 の MEMBER・直属なし・組織の管理権限なし）: DELETE は 204 でその行だけ消え、PATCH pin は 403 で行は不変（期限切れ・元削除済みも入口は同じ）")
        void authorOfT3(String state) throws Exception {
            Long self = people.get("M3");
            AnnouncementFeedEntity mine = bulletinFeedBy(self, AnnouncementVisibility.MEMBERS_AND_ABOVE, t1, t3);
            AnnouncementFeedEntity others = bulletinFeed(AnnouncementVisibility.MEMBERS_AND_ABOVE, t1, t3);
            switch (state) {
                case "EXPIRED" -> markExpired(mine.getId());
                case "SOURCE_DELETED" -> markSourceDeleted(mine.getId());
                default -> { }
            }
            Map<String, Object> before = row(mine.getId());

            assertError(pinFeed(mine.getId(), "M3"), 403, "ANNOUNCE_002");
            assertThat(row(mine.getId())).as("ピン留めの拒否で行は不変").isEqualTo(before);

            int status = deleteFeed(mine.getId(), "M3").andReturn().getResponse().getStatus();
            assertThat(status).as("作者本人の DELETE").isEqualTo(204);
            em.flush();
            em.clear();
            assertThat(rowExists(mine.getId())).as("その行だけが消える").isFalse();
            assertThat(rowExists(others.getId())).as("他の告知の行は残る").isTrue();
        }

        @Test
        @DisplayName("宛先外（T2 だけ）の作者本人は、入口の閲覧資格を満たさず 404（対照）")
        void authorOutsideTargets() throws Exception {
            AnnouncementFeedEntity mine = bulletinFeedBy(people.get("M2"), AnnouncementVisibility.MEMBERS_AND_ABOVE,
                    t1, t3);

            assertError(deleteFeed(mine.getId(), "M2"), 404, "ANNOUNCE_001");
            assertThat(rowExists(mine.getId())).isTrue();
        }
    }

    // ═════════════════════ AC-B8 遡及（修正前の形で直接入れた過去の告知） ═════════════════════

    @Test
    @DisplayName("AC-B8 過去の [t1,t3] 告知は、今も加盟している T3 に出て、離脱した T3・宛先外には広がらない。既読の記録は残る")
    void b8_retroactiveOnlyToStillAffiliatedTargets() throws Exception {
        AnnouncementFeedEntity feed = bulletinFeed(AnnouncementVisibility.MEMBERS_AND_ABOVE, t1, t3);
        assertThat(singleReadStatus(feed, "M1")).isEqualTo(200);

        assertThat(teamNotice("M3", t3, feed.getId())).as("今も加盟している T3").isPresent();

        em.createNativeQuery("DELETE FROM team_org_memberships WHERE team_id = :t AND organization_id = :o")
                .setParameter("t", t3).setParameter("o", orgX).executeUpdate();
        flushAndClear();
        assertThat(teamNotice("M3", t3, feed.getId())).as("離脱した T3 には出ない").isEmpty();
        assertThat(teamNotice("M2", t2, feed.getId())).as("宛先外").isEmpty();
        assertThat(countRead(feed.getId(), people.get("M1"))).as("既読の記録は残る").isEqualTo(1);
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"EXPIRED", "SOURCE_DELETED", "HIDDEN"})
    @DisplayName("AC-B8 既存の除外条件（期限切れ・source_deleted_at 設定済み・課金 HIDDEN）を通った後の結果: T3 にも T1 にも出ない（対照）")
    void b8_existingExclusionsStillApply(String state) {
        AnnouncementFeedEntity feed = bulletinFeed(AnnouncementVisibility.MEMBERS_AND_ABOVE, t1, t3);
        switch (state) {
            case "EXPIRED" -> markExpired(feed.getId());
            case "SOURCE_DELETED" -> markSourceDeleted(feed.getId());
            default -> addOrgGate("ANNOUNCEMENT", feed.getId(), true);
        }
        assertThat(teamNotice("M1", t1, feed.getId())).isEmpty();
        assertThat(teamNotice("M3", t3, feed.getId())).isEmpty();
    }

    // ═════════════════════ 観測ヘルパー ═════════════════════

    private record OrgList(List<Long> ids, long unreadCount) { }

    private OrgList orgList(String who) throws Exception {
        flushAndClear();
        String path = "/api/v1/organizations/" + orgX + "/announcements";
        MvcResult result = mockMvc.perform(get(path).servletPath(path).param("limit", "50")
                .with(user(people.get(who).toString()))).andReturn();
        assertThat(result.getResponse().getStatus()).as(who + " の組織一覧").isEqualTo(200);
        JsonNode root = objectMapper.readTree(result.getResponse().getContentAsString());
        List<Long> ids = new ArrayList<>();
        root.path("data").forEach(item -> ids.add(item.path("id").asLong()));
        return new OrgList(ids, root.path("meta").path("unreadCount").asLong());
    }

    private Optional<Map<String, Object>> teamNotice(String who, Long teamId, Long feedId) {
        return teamNotices(people.get(who), teamId).stream()
                .filter(item -> ((Number) item.get("id")).longValue() == feedId).findFirst();
    }

    private List<Map<String, Object>> teamNotices(Long viewer, Long teamId) {
        flushAndClear();
        TeamDashboardResponse response = dashboardService.getTeamDashboard(viewer, teamId, "WEEK");
        assertThat(response.getTeamNotices()).as("チームのお知らせウィジェットが見えている").isNotNull();
        return response.getTeamNotices();
    }

    /** プレビューを「404」「直」「委」「200(LOCKED 等)」「その他の状態」に要約する。 */
    private String observePreview(AnnouncementFeedEntity feed, String who) throws Exception {
        MvcResult result = preview(feed, who).andReturn();
        int code = result.getResponse().getStatus();
        JsonNode body = objectMapper.readTree(result.getResponse().getContentAsString());
        if (code == 404) {
            return "ANNOUNCE_001".equals(body.path("error").path("code").asText()) ? "404" : "404(" + body + ")";
        }
        if (code != 200) {
            return String.valueOf(code);
        }
        JsonNode data = body.path("data");
        if (!"FULL".equals(data.path("accessState").asText())) {
            return "200(" + data.path("accessState").asText() + ")";
        }
        boolean hasUrl = !data.path("sourceUrl").isNull() && !data.path("sourceUrl").isMissingNode();
        if (hasUrl) {
            return "直";
        }
        return data.path("attachments").isArray() && data.path("attachments").isEmpty() ? "委" : "委(添付あり)";
    }

    private int previewStatus(AnnouncementFeedEntity feed, String who) throws Exception {
        return preview(feed, who).andReturn().getResponse().getStatus();
    }

    private String previewBody(AnnouncementFeedEntity feed, String who, int expectedStatus) throws Exception {
        MvcResult result = preview(feed, who).andReturn();
        assertThat(result.getResponse().getStatus()).as(who + " のプレビュー").isEqualTo(expectedStatus);
        return result.getResponse().getContentAsString();
    }

    private ResultActions preview(AnnouncementFeedEntity feed, String who) throws Exception {
        flushAndClear();
        String path = "/api/v1/organizations/" + orgX + "/announcements/" + feed.getId() + "/preview";
        return mockMvc.perform(get(path).servletPath(path).with(user(people.get(who).toString())));
    }

    private int singleReadStatus(AnnouncementFeedEntity feed, String who) throws Exception {
        flushAndClear();
        String path = "/api/v1/organizations/" + orgX + "/announcements/" + feed.getId() + "/read";
        int status = mockMvc.perform(post(path).servletPath(path).with(user(people.get(who).toString())))
                .andReturn().getResponse().getStatus();
        em.flush();
        return status;
    }

    private int readBatchMarked(List<Long> feedIds, String who) throws Exception {
        flushAndClear();
        String path = "/api/v1/organizations/" + orgX + "/announcements/read-batch";
        String ids = feedIds.stream().map(String::valueOf).collect(Collectors.joining(","));
        MvcResult result = mockMvc.perform(post(path).servletPath(path).with(user(people.get(who).toString()))
                .contentType(MediaType.APPLICATION_JSON).content("{\"feedIds\":[" + ids + "]}")).andReturn();
        assertThat(result.getResponse().getStatus()).as("read-batch").isEqualTo(200);
        em.flush();
        return objectMapper.readTree(result.getResponse().getContentAsString()).path("data").path("markedCount").asInt();
    }

    private ResultActions deleteFeed(long feedId, String who) throws Exception {
        flushAndClear();
        return mockMvc.perform(delete("/api/v1/organizations/{o}/announcements/{id}", orgX, feedId)
                .with(user(people.get(who).toString())));
    }

    private ResultActions pinFeed(long feedId, String who) throws Exception {
        flushAndClear();
        return mockMvc.perform(patch("/api/v1/organizations/{o}/announcements/{id}/pin", orgX, feedId)
                .with(user(people.get(who).toString())).contentType(MediaType.APPLICATION_JSON)
                .content("{\"pinned\":true}"));
    }

    private void assertError(ResultActions actions, int status, String code) throws Exception {
        MvcResult result = actions.andReturn();
        String body = result.getResponse().getContentAsString();
        assertThat(result.getResponse().getStatus()).as("状態 " + body).isEqualTo(status);
        assertThat(objectMapper.readTree(body).path("error").path("code").asText()).isEqualTo(code);
    }

    private Map<String, Object> row(long feedId) {
        flushAndClear();
        Object[] r = (Object[]) em.createNativeQuery("SELECT is_pinned, pinned_at, pinned_by, source_deleted_at, "
                        + "CAST(target_team_ids AS CHAR) FROM announcement_feeds WHERE id = :id")
                .setParameter("id", feedId).getSingleResult();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("is_pinned", r[0] == null ? null : r[0].toString());
        m.put("pinned_at", r[1] == null ? null : r[1].toString());
        m.put("pinned_by", r[2] == null ? null : r[2].toString());
        m.put("source_deleted_at", r[3] == null ? null : r[3].toString());
        m.put("target_team_ids", r[4] == null ? null : r[4].toString());
        return m;
    }

    private boolean rowExists(long feedId) {
        return ((Number) em.createNativeQuery("SELECT COUNT(*) FROM announcement_feeds WHERE id = :id")
                .setParameter("id", feedId).getSingleResult()).longValue() == 1;
    }

    private long countRead(Long feedId, Long userId) {
        em.flush();
        return ((Number) em.createNativeQuery("SELECT COUNT(*) FROM announcement_read_status "
                        + "WHERE announcement_feed_id = :f AND user_id = :u")
                .setParameter("f", feedId).setParameter("u", userId).getSingleResult()).longValue();
    }

    @SuppressWarnings("unchecked")
    private List<Long> readFeedIds(Long userId) {
        em.flush();
        return ((List<Number>) em.createNativeQuery(
                        "SELECT announcement_feed_id FROM announcement_read_status WHERE user_id = :u")
                .setParameter("u", userId).getResultList()).stream().map(Number::longValue).toList();
    }

    private long missingId() {
        em.flush();
        return ((Number) em.createNativeQuery("SELECT COALESCE(MAX(id), 0) + 100000 FROM announcement_feeds")
                .getSingleResult()).longValue();
    }

    private static Long asLong(Object v) {
        return v instanceof Number n ? n.longValue() : null;
    }

    // ═════════════════════ フィクスチャ ═════════════════════

    /** 修正前の形（空白なし）の [a,b] を直接保存する（AC-B8 の過去の告知と同じ形）。 */
    private static String teams(Long... ids) {
        if (ids.length == 0) {
            return null; // 全チーム宛て（宛先の記録なし）
        }
        return java.util.Arrays.stream(ids).map(String::valueOf).collect(Collectors.joining(",", "[", "]"));
    }

    private AnnouncementFeedEntity bulletinFeed(String visibility, Long... targetTeams) {
        return bulletinFeedBy(author, visibility, targetTeams);
    }

    private AnnouncementFeedEntity bulletinFeedBy(Long feedAuthor, String visibility, Long... targetTeams) {
        BulletinThreadEntity thread = BulletinThreadEntity.builder()
                .scopeType(com.mannschaft.app.bulletin.ScopeType.ORGANIZATION).scopeId(orgX)
                .authorId(author).title("宛先2番目の掲示板").body("掲示板の本文").build();
        em.persist(thread);
        return saveFeed(AnnouncementSourceType.BULLETIN_THREAD, thread.getId(), feedAuthor, visibility,
                teams(targetTeams));
    }

    private AnnouncementFeedEntity blogFeed(String feedVisibility, Visibility blogVisibility, Long... targetTeams) {
        BlogPostEntity post = BlogPostEntity.builder().organizationId(orgX).authorId(author)
                .title("宛先2番目の記事").slug("ts-" + UUID.randomUUID()).body("記事の本文").visibility(blogVisibility)
                .status(PostStatus.PUBLISHED).postType(PostType.BLOG).build();
        em.persist(post);
        return saveFeed(AnnouncementSourceType.BLOG_POST, post.getId(), author, feedVisibility, teams(targetTeams));
    }

    private AnnouncementFeedEntity foreignFeed() {
        BulletinThreadEntity thread = BulletinThreadEntity.builder()
                .scopeType(com.mannschaft.app.bulletin.ScopeType.ORGANIZATION).scopeId(orgY)
                .authorId(authorY).title("他組織の掲示板").body("本文").build();
        em.persist(thread);
        AnnouncementFeedEntity feed = AnnouncementFeedEntity.builder().scopeType(AnnouncementScopeType.ORGANIZATION)
                .scopeId(orgY).sourceType(AnnouncementSourceType.BULLETIN_THREAD).sourceId(thread.getId())
                .authorId(authorY).titleCache("他組織の告知").excerptCache("他組織の要約")
                .visibility(AnnouncementVisibility.MEMBERS_AND_ABOVE).targetTeamIds(teams(ty)).build();
        em.persist(feed);
        return feed;
    }

    private AnnouncementFeedEntity saveFeed(AnnouncementSourceType type, Long sourceId, Long feedAuthor,
                                            String visibility, String targetTeamIds) {
        AnnouncementFeedEntity feed = AnnouncementFeedEntity.builder().scopeType(AnnouncementScopeType.ORGANIZATION)
                .scopeId(orgX).sourceType(type).sourceId(sourceId).authorId(feedAuthor)
                .titleCache("宛先2番目の告知-" + UUID.randomUUID().toString().substring(0, 6))
                .excerptCache("宛先2番目の要約-" + UUID.randomUUID().toString().substring(0, 6))
                .visibility(visibility).targetTeamIds(targetTeamIds).build();
        em.persist(feed);
        return feed;
    }

    private void markExpired(Long feedId) {
        em.flush();
        em.createNativeQuery("UPDATE announcement_feeds SET expires_at = NOW() - INTERVAL 1 DAY WHERE id = :id")
                .setParameter("id", feedId).executeUpdate();
    }

    private void markSourceDeleted(Long feedId) {
        em.flush();
        em.createNativeQuery("UPDATE announcement_feeds SET source_deleted_at = NOW() WHERE id = :id")
                .setParameter("id", feedId).executeUpdate();
    }

    private void addOrgGate(String contentType, Long contentId, boolean titleHidden) {
        PaymentItemEntity item = PaymentItemEntity.builder().organizationId(orgX).name("組織の本文購読")
                .type(PaymentItemType.MONTHLY_FEE).amount(BigDecimal.valueOf(100)).build();
        em.persist(item);
        em.persist(ContentPaymentGateEntity.builder().paymentItemId(item.getId()).contentType(contentType)
                .contentId(contentId).isTitleHidden(titleHidden).createdBy(author).build());
    }

    private void affiliate(Long teamId, Long orgId) {
        em.persist(TeamOrgMembershipEntity.builder().teamId(teamId).organizationId(orgId)
                .status(TeamOrgMembershipEntity.Status.ACTIVE)
                .invitedAt(LocalDateTime.now().minusDays(2)).respondedAt(LocalDateTime.now().minusDays(1)).build());
    }

    private Long teamPerson(String name, Long teamId, RoleKind kind) {
        Long id = saveUser(name + "-" + key);
        MembershipTestHelper.insertMembership(em, id, ScopeType.TEAM, teamId, kind);
        return id;
    }

    private Long saveUser(String name) {
        UserEntity entity = UserEntity.builder().email(name + "@ts-readback.example.com")
                .lastName("試練").firstName("利用者").displayName(name).isSearchable(true)
                .locale("ja").timezone("Asia/Tokyo").status(UserEntity.UserStatus.ACTIVE).build();
        em.persist(entity);
        return entity.getId();
    }

    private void flushAndClear() {
        em.flush();
        em.clear();
    }
}
