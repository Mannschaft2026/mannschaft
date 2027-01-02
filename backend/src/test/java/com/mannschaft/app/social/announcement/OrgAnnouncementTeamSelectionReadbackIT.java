package com.mannschaft.app.social.announcement;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.bulletin.TargetType;
import com.mannschaft.app.bulletin.entity.BulletinAttachmentEntity;
import com.mannschaft.app.bulletin.entity.BulletinThreadEntity;
import com.mannschaft.app.cms.PostStatus;
import com.mannschaft.app.cms.PostType;
import com.mannschaft.app.cms.Visibility;
import com.mannschaft.app.cms.entity.BlogPostEntity;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.storage.acl.StorageAclEntity;
import com.mannschaft.app.common.storage.acl.StorageAclMode;
import com.mannschaft.app.common.storage.acl.StorageAclScopeType;
import com.mannschaft.app.common.storage.acl.StorageAclStatus;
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
 * あわせて、②が T3 へ新しく起こす押し出しを新旧で比較できる形で記録する（AC-B8・B8f・B8s。Codex 検分 1134 の差し戻し対応。
 * 事項7・11 の材料）。AC-B2d・B8d は、S7（CMP-261231-1620・元コンテンツの資格）と S3（CMP-261231-1138・正式に削除した
 * 掲示板の除外）が main に入った後の<b>正しい挙動</b>（T3 にも新しい露出が無いこと）を主張する（陣立て書 §4-3 の反転）。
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

        /**
         * 入口の拒否を、告知の判定とは独立に検査する（Codex 検分 1134 指摘4）。T2 だけの人は T3 に在籍しないので、
         * {@code DashboardService#getTeamDashboard} 冒頭の共通の門 {@code checkScopeContentAccess}
         * （{@code DashboardService.java:474-477} → {@code ScopeContentAccessGate#checkScopeContentAccess} の
         * {@code isMember} 偽）で 403 {@code COMMON_002} になる。正常応答・別の例外・別のコードはすべて失敗にする
         * （告知一覧が空で通ってしまう抜け道を塞ぐ）。陽性対照として、同じ告知が T3 の MEMBER の T3 の応答には出ることも主張する。
         */
        @Test
        @DisplayName("T2 だけの人が T3 のダッシュボードを直打ちすると、入口で 403 COMMON_002（応答が返らない。陽性対照: T3 の MEMBER には同じ告知が出る）")
        void t2OnlyOpeningT3DashboardIsDeniedAtEntry() {
            AnnouncementFeedEntity feed = bulletinFeed(AnnouncementVisibility.MEMBERS_AND_ABOVE, t1, t3);
            assertThat(teamNotice("M3", t3, feed.getId())).as("陽性対照: T3 の MEMBER の T3 の応答には出る").isPresent();
            flushAndClear();

            assertThatThrownBy(() -> dashboardService.getTeamDashboard(people.get("M2"), t3, "WEEK"))
                    .as("T2 だけの人の T3 のダッシュボード")
                    .isExactlyInstanceOf(BusinessException.class)
                    .satisfies(e -> assertThat(((BusinessException) e).getErrorCode().getCode()).isEqualTo("COMMON_002"));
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

        /**
         * 組織一覧の元ブログ課金 LOCKED（S7 の AC-1620-15 を T3 だけの人で。陣立て書 §4-3「AC-B2q の T3 だけの人の行に
         * 元 LOCKED は抜粋なし」）。PUBLIC×公開記事は Qd が成り立つので②で T3 だけの人の一覧に新しく出る（D2）。その記事に
         * 組織の課金（題名は伏せない）があるとき、一覧の行は accessState=LOCKED で元の種別・ID・抜粋・宛先の記録が null で、
         * 題名だけを返す（買っていない人への有料記事の先頭の露出が、T3 にも広がらないこと）。
         */
        @ParameterizedTest(name = "閲覧者={0}")
        @ValueSource(strings = {"M3", "G3"})
        @DisplayName("T3 だけの MEMBER・GUEST: PUBLIC×公開記事に組織の課金（LOCKED）があるとき、一覧には出るが accessState=LOCKED で sourceType・sourceId・excerptCache・targetAudience が null（題名だけ）")
        void lockedSourceInListHidesExcerptForT3Only(String who) throws Exception {
            AnnouncementFeedEntity locked = blogFeed(AnnouncementVisibility.PUBLIC, Visibility.PUBLIC, t1, t3);
            addOrgGate("POST", locked.getSourceId(), false);
            AnnouncementFeedEntity open = blogFeed(AnnouncementVisibility.PUBLIC, Visibility.PUBLIC, t1, t3);
            assertLegacyMissesT3(locked);

            JsonNode lockedItem = orgListItem(who, locked.getId());
            JsonNode openItem = orgListItem(who, open.getId());
            System.out.println("AC-B2q RECORD 組織一覧の元 LOCKED who=" + who + " locked=" + lockedItem + " open=" + openItem);
            assertThat(openItem.path("accessState").asText()).as("陽性対照: 課金の無い記事は FULL").isEqualTo("FULL");
            assertThat(openItem.path("sourceId").asLong()).isEqualTo(open.getSourceId());
            assertThat(lockedItem.path("accessState").asText()).as("元ブログ LOCKED の行").isEqualTo("LOCKED");
            for (String k : List.of("sourceType", "sourceId", "excerptCache", "targetAudience")) {
                assertThat(lockedItem.path(k).isNull() || lockedItem.path(k).isMissingNode()).as(who + " の " + k + " は null")
                        .isTrue();
            }
            assertThat(lockedItem.path("titleCache").asText()).as("題名は残す").isEqualTo(locked.getTitleCache());
            assertThat(lockedItem.toString()).as("行のどこにも抜粋が無い").doesNotContain(locked.getExcerptCache());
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

    // ═════════════════════ AC-B2d 告知と元コンテンツの資格が違う組み合わせ（ダッシュボードの返却項目。H2・指摘1） ═════════════════════

    /**
     * T3 の閲覧者（直属なし）について、ダッシュボードの返却項目（id・title_cache・source_type・source_id・excerpt_cache・
     * access_state）とプレビューを組み合わせて記録・主張する（陣立て書 AC-B2d の表。Codex 検分 1134 指摘1）。
     *
     * <p>S7（CMP-261231-1620。PR #7146）の前は、ダッシュボードが告知自身の課金だけを評価し、元ブログの個別の可視性・課金を
     * 評価しなかったため、修正後に [t1,t3] の 2 番目として新しく一致する T3 の者に、元記事の資格で読めなくても
     * {@code source_type}・{@code source_id}・{@code excerpt_cache} が FULL で新しく返っていた（②が T3 へ広げる露出。
     * 旧版の本 IT はその実測を「露出の記録」として固定していた）。S7 でダッシュボードが本文プレビューと同じ判定で元を評価する
     * ようになったので、本 IT は<b>是正後の正しい挙動</b>を主張する（陣立て書 §4-3 の反転。期待を緩めたのではなく、仕様に基づく反転）:</p>
     * <ul>
     *   <li>プレビューが 404 の組み合わせ（D4〜D6）: T3 のダッシュボードに項目が無く、応答のどの項目にも、その告知の ID・題名・
     *       抜粋・元の（種別, ID）の組が無い（{@link #assertNoTrace}。旧版の「FULL で返る」より強い主張）</li>
     *   <li>プレビューが LOCKED の組み合わせ（D7）: access_state=LOCKED で題名だけ（source_*・excerpt_cache・target_audience の
     *       キーが無い。D8 の告知 LOCKED と同じ形）</li>
     *   <li>元を読める者（D9）: FULL で元の情報を返す（正しい表示。変えない）</li>
     *   <li>既読資格（D4〜D6。Codex 検分 1134c 中1）: S7 は既読の経路を絞らないので、ダッシュボードに出ず本文も読めない告知を
     *       T3 の者が ID 指定で新しく既読にできる。その実測を「既読資格の増加の記録」として固定する（{@link #observeRead}）</li>
     * </ul>
     *
     * <p>値は「キーがある／値が null／非空」の区別で固定する（{@link #fields}）。各ケースで、DB から読み戻した保存値
     * （{@code [t1, t3]}）が旧照合（{@link #legacyTeamSelected}。35b89408 の {@code teamSelected} の再現）では T3 に一致しない
     * ことを前提として主張する（修正前の T3 にはもともと項目が無い。修正後も、元を読めない者には項目が無いまま＝新しい露出なし）。</p>
     */
    @Nested
    @DisplayName("AC-B2d 告知×元ブログの資格差（T3・直属なし）: ダッシュボードの返却項目とプレビュー")
    class B2dSourceEligibility {

        @ParameterizedTest(name = "閲覧者={0}")
        @ValueSource(strings = {"S3", "A2S3"})
        @DisplayName("PUBLIC 告知×会員限定記事・T3 の SUPPORTER（純 SUPPORTER／宛先外 T2 ADMIN 兼 T3 SUPPORTER）: プレビュー 404。S7 の是正後、T3 のダッシュボードに項目が無く、ID・題名・抜粋・元の ID が1つも無い（掲載・本文の新しい露出なし）。【既読資格の増加の記録】ただし ID 指定の既読は通る（単件 200・read-batch 1件・既読行1。応答は id・isRead・markedCount だけで題名・抜粋・元の情報なし）")
        void publicFeedOverMembersBlogForSupporter(String who) throws Exception {
            BlogPostEntity post = saveBlog(Visibility.MEMBERS_AND_ABOVE);
            AnnouncementFeedEntity feed = saveFeed(AnnouncementSourceType.BLOG_POST, post.getId(), author,
                    AnnouncementVisibility.PUBLIC, teams(t1, t3));
            assertLegacyMissesT3(feed);

            Observed o = observe("PUBLIC×会員限定/" + who, feed, who);
            assertThat(o.preview()).as("プレビュー（AC-ALIC1-B03 と同じ）").isEqualTo("404");
            assertNoTrace(o, feed, who);
            assertReadEligibility(observeRead(o.label(), feed, who), feed);
        }

        @ParameterizedTest(name = "元記事={0} 閲覧者={1}")
        @org.junit.jupiter.params.provider.CsvSource({"PRIVATE, M3", "PRIVATE, A3", "ADMINS_AND_ABOVE, M3",
                "ADMINS_AND_ABOVE, A3"})
        @DisplayName("PUBLIC 告知×PRIVATE／管理者限定記事・T3 の MEMBER・ADMIN: 委任でもプレビュー 404。S7 の是正後、T3 のダッシュボードに項目が無く、ID・題名・抜粋・元の ID が1つも無い（掲載・本文の新しい露出なし）。【既読資格の増加の記録】ただし ID 指定の既読は通る（単件 200・read-batch 1件・既読行1。応答は id・isRead・markedCount だけで題名・抜粋・元の情報なし）")
        void publicFeedOverPrivateOrAdminBlog(String blogVisibility, String who) throws Exception {
            BlogPostEntity post = saveBlog(Visibility.valueOf(blogVisibility));
            AnnouncementFeedEntity feed = saveFeed(AnnouncementSourceType.BLOG_POST, post.getId(), author,
                    AnnouncementVisibility.PUBLIC, teams(t1, t3));
            assertLegacyMissesT3(feed);

            Observed o = observe("PUBLIC×" + blogVisibility + "/" + who, feed, who);
            assertThat(o.preview()).as("プレビュー（AC-ALIC1-B04 と同じ）").isEqualTo("404");
            assertNoTrace(o, feed, who);
            assertReadEligibility(observeRead(o.label(), feed, who), feed);
        }

        @ParameterizedTest(name = "閲覧者={0}")
        @ValueSource(strings = {"M3", "A3"})
        @DisplayName("告知 FULL×元ブログ HIDDEN・T3 の MEMBER・ADMIN: 課金前は委任 200、課金 HIDDEN でプレビュー 404（C05）。S7 の是正後、T3 のダッシュボードに項目が無く、ID・題名・抜粋・元の ID が1つも無い（掲載・本文の新しい露出なし）。【既読資格の増加の記録】ただし ID 指定の既読は通る（単件 200・read-batch 1件・既読行1。応答は id・isRead・markedCount だけで題名・抜粋・元の情報なし）")
        void fullFeedOverHiddenBlog(String who) throws Exception {
            BlogPostEntity post = saveBlog(Visibility.MEMBERS_AND_ABOVE);
            AnnouncementFeedEntity feed = saveFeed(AnnouncementSourceType.BLOG_POST, post.getId(), author,
                    AnnouncementVisibility.MEMBERS_AND_ABOVE, teams(t1, t3));
            String beforeGate = observePreview(feed, who);
            Map<String, String> beforeGateFields = teamNotice(who, t3, feed.getId())
                    .map(OrgAnnouncementTeamSelectionReadbackIT::fields).orElseGet(() -> Map.of("掲載", "なし"));
            addOrgGate("POST", post.getId(), true);
            assertLegacyMissesT3(feed);

            Observed o = observe("FULL×HIDDEN/" + who + "（課金前のプレビュー=" + beforeGate + "）", feed, who);
            assertThat(beforeGate).as("陽性対照: 課金を掛ける前は委任 200").isEqualTo("委");
            assertThat(beforeGateFields).as("陽性対照: 課金を掛ける前は T3 のダッシュボードに FULL で出る（元を委任で読める）")
                    .containsEntry("access_state", "値:FULL")
                    .containsEntry("source_id", "値:" + post.getId());
            assertThat(o.preview()).as("元ブログ HIDDEN のプレビュー").isEqualTo("404");
            assertNoTrace(o, feed, who);
            assertReadEligibility(observeRead(o.label(), feed, who), feed);
        }

        @ParameterizedTest(name = "閲覧者={0}")
        @ValueSource(strings = {"M3", "A3"})
        @DisplayName("告知 FULL×元ブログ LOCKED・T3 の MEMBER・ADMIN（チームの ADMIN は組織の課金を素通ししない）: プレビューは LOCKED で本文・ID・URL が null（C04）。S7 の是正後、T3 のダッシュボードは access_state=LOCKED で題名だけ（source_*・excerpt・target_audience のキーが無い）")
        void fullFeedOverLockedBlog(String who) throws Exception {
            BlogPostEntity post = saveBlog(Visibility.CUSTOM);
            addOrgGate("POST", post.getId(), false);
            AnnouncementFeedEntity feed = saveFeed(AnnouncementSourceType.BLOG_POST, post.getId(), author,
                    AnnouncementVisibility.MEMBERS_AND_ABOVE, teams(t1, t3));
            assertLegacyMissesT3(feed);

            Observed o = observe("FULL×LOCKED/" + who, feed, who);
            assertThat(o.preview()).as("プレビュー").isEqualTo("200(LOCKED)");
            assertLockedPreviewHidesSource(o.previewData());
            assertTitleOnlyLocked(o, feed);
        }

        @Test
        @DisplayName("告知 LOCKED・T3 のチーム ADMIN: プレビューは LOCKED（組織の課金を素通ししない C08）。ダッシュボードは access_state=LOCKED で source_*・excerpt・target_audience のキーが無い（露出なし）")
        void lockedFeedForTeamAdmin() throws Exception {
            BlogPostEntity post = saveBlog(Visibility.MEMBERS_AND_ABOVE);
            AnnouncementFeedEntity feed = saveFeed(AnnouncementSourceType.BLOG_POST, post.getId(), author,
                    AnnouncementVisibility.MEMBERS_AND_ABOVE, teams(t1, t3));
            addOrgGate("ANNOUNCEMENT", feed.getId(), false);
            assertLegacyMissesT3(feed);

            Observed o = observe("LOCKED/A3", feed, "A3");
            assertThat(o.preview()).as("プレビュー").isEqualTo("200(LOCKED)");
            assertLockedPreviewHidesSource(o.previewData());
            assertTitleOnlyLocked(o, feed);
        }

        /**
         * 組織直属 SUPPORTER 兼 T3 MEMBER（T1 には所属しない。第6回 H1）。直属の宛先資格と委任資格 Qa は独立に算出され
         * （{@code OrgAnnouncementAudienceAccess.java:113-119}）、直属経路が既知の拒否なら委任経路を試す
         * （{@code AnnouncementPreviewService.java:94-108}）。AC-ALIC1-B01/B02 のグループ宛てを [t1,t3] のチーム指定に置き換えた版。
         */
        @Test
        @DisplayName("組織直属 SUPPORTER 兼 T3 MEMBER: SUPPORTERS 告知×会員限定ブログは委任で 200（sourceUrl=null・attachments=[]。修正前は 404）、SUPPORTERS 告知×掲示板は直属経路で 200・添付ありのまま。元を読めるので、S7 の後も T3 のダッシュボードは FULL で元の情報を返す（正しい表示）")
        void orgSupporterAndT3Member() throws Exception {
            Long u = teamPerson("os3m", t3, RoleKind.MEMBER);
            MembershipTestHelper.insertMembership(em, u, ScopeType.ORGANIZATION, orgX, RoleKind.SUPPORTER);
            people.put("OS_M3", u);
            BlogPostEntity post = saveBlog(Visibility.MEMBERS_AND_ABOVE);
            AnnouncementFeedEntity blog = saveFeed(AnnouncementSourceType.BLOG_POST, post.getId(), author,
                    AnnouncementVisibility.SUPPORTERS_AND_ABOVE, teams(t1, t3));
            BulletinThreadEntity thread = orgThread(author);
            saveThreadAttachment(thread);
            AnnouncementFeedEntity bulletin = saveFeed(AnnouncementSourceType.BULLETIN_THREAD, thread.getId(), author,
                    AnnouncementVisibility.SUPPORTERS_AND_ABOVE, teams(t1, t3));
            assertLegacyMissesT3(blog);
            assertLegacyMissesT3(bulletin);

            Observed b = observe("OS兼T3M/SUPPORTERS×会員限定", blog, "OS_M3");
            Observed d = observe("OS兼T3M/SUPPORTERS×掲示板", bulletin, "OS_M3");
            assertThat(b.preview()).as("SUPPORTERS×会員限定ブログ（Qa が新しく成り立つ）").isEqualTo("委");
            assertThat(d.preview()).as("掲示板は直属経路（sourceUrl あり）のまま").isEqualTo("直");
            assertThat(d.previewData().path("attachments").size()).as("直属経路の添付の取得は維持").isEqualTo(1);
            assertReadableFull(b, blog, post.getId());
            assertReadableFull(d, bulletin, thread.getId());
        }

        private record Observed(String label, String preview, JsonNode previewData, Map<String, String> fields) { }

        /** プレビューと T3 のダッシュボードの返却項目を観測し、主張の前に RECORD 行へ書く（修正を戻した実行でも記録を残す）。 */
        private Observed observe(String label, AnnouncementFeedEntity feed, String who) throws Exception {
            String summary = observePreview(feed, who);
            MvcResult result = preview(feed, who).andReturn();
            JsonNode data = objectMapper.readTree(result.getResponse().getContentAsString()).path("data");
            Optional<Map<String, Object>> item = teamNotice(who, t3, feed.getId());
            Map<String, String> f = item.map(OrgAnnouncementTeamSelectionReadbackIT::fields)
                    .orElseGet(() -> Map.of("掲載", "なし"));
            System.out.println("AC-B2d RECORD " + label + " feed=" + feed.getId() + " プレビュー=" + summary
                    + " ダッシュボード(T3)=" + f);
            return new Observed(label, summary, data, f);
        }

        /**
         * 元を読めない者（プレビュー 404）について、S7 の是正後の正しい挙動を主張する: T3 のダッシュボードにその告知の項目が無く、
         * 応答のどの項目にも、その告知の ID・題名・抜粋・元の（種別, ID）の組が無い（旧版の「FULL で返る」の反転。
         * {@code DashboardAnnouncementSourceEligibilityIT#assertNoTrace} と同じ観点に ID を足した）。
         */
        private void assertNoTrace(Observed o, AnnouncementFeedEntity feed, String who) {
            assertThat(o.fields()).as(o.label() + "（T3 のダッシュボードに項目が無い）").isEqualTo(Map.of("掲載", "なし"));
            assertNoTraceInTeamNotices(who, t3, o.label(), feed);
        }

        private List<String> fieldNames(JsonNode node) {
            assertThat(node.isObject()).as("JSON のオブジェクト: " + node).isTrue();
            List<String> names = new ArrayList<>();
            node.fieldNames().forEachRemaining(names::add);
            return names;
        }

        /** 単件の既読・read-batch の実測（状態・応答本文・既読行）。read-batch は同じ元・同じ宛先の別の告知（双子）で測る。 */
        private record ReadObserved(String label, int singleStatus, String singleBody, long singleRows,
                                    int batchStatus, String batchBody, int batchMarked, long batchRows,
                                    AnnouncementFeedEntity twin) { }

        /**
         * 元を読めない（ダッシュボードに出ない・プレビュー 404）告知を、T3 の者が ID 指定で既読にできるかを実測し、
         * 主張の前に RECORD 行へ書く（Codex 検分 1134c 中1。既読の経路は宛先資格と告知自身の課金だけを見る）。
         */
        private ReadObserved observeRead(String label, AnnouncementFeedEntity feed, String who) throws Exception {
            AnnouncementFeedEntity twin = saveFeed(feed.getSourceType(), feed.getSourceId(), author, feed.getVisibility(),
                    feed.getTargetTeamIds());
            assertLegacyMissesT3(twin);
            Long viewer = people.get(who);
            flushAndClear();
            String singlePath = "/api/v1/organizations/" + orgX + "/announcements/" + feed.getId() + "/read";
            MvcResult single = mockMvc.perform(post(singlePath).servletPath(singlePath).with(user(viewer.toString())))
                    .andReturn();
            em.flush();
            long singleRows = countRead(feed.getId(), viewer);
            flushAndClear();
            String batchPath = "/api/v1/organizations/" + orgX + "/announcements/read-batch";
            MvcResult batch = mockMvc.perform(post(batchPath).servletPath(batchPath).with(user(viewer.toString()))
                    .contentType(MediaType.APPLICATION_JSON).content("{\"feedIds\":[" + twin.getId() + "]}")).andReturn();
            em.flush();
            long batchRows = countRead(twin.getId(), viewer);
            String batchBody = batch.getResponse().getContentAsString();
            int marked = batch.getResponse().getStatus() == 200
                    ? objectMapper.readTree(batchBody).path("data").path("markedCount").asInt() : -1;
            ReadObserved r = new ReadObserved(label, single.getResponse().getStatus(),
                    single.getResponse().getContentAsString(), singleRows, batch.getResponse().getStatus(), batchBody,
                    marked, batchRows, twin);
            System.out.println("AC-B2d RECORD 既読 " + label + " feed=" + feed.getId() + " single=" + r.singleStatus()
                    + " body=" + r.singleBody() + " rows=" + r.singleRows() + " | twin=" + twin.getId() + " batch="
                    + r.batchStatus() + " body=" + r.batchBody() + " marked=" + r.batchMarked() + " rows=" + r.batchRows());
            return r;
        }

        /**
         * 既読の応答の契約を完全に固定する（Codex 検分 1134d 中1）: ルートの鍵は {@code data} だけ、単件の {@code data} の鍵は
         * {@code id}・{@code isRead} だけで id は対象の告知・isRead は true、read-batch の {@code data} の鍵は {@code markedCount}
         * だけで値は 1。あわせて、告知の題名・抜粋・元の ID・元の種別・本文の鍵が応答の文字列に無いことも主張する。
         */
        private void assertReadResponsesCarryNoContent(ReadObserved r, AnnouncementFeedEntity feed) throws Exception {
            JsonNode single = objectMapper.readTree(r.singleBody());
            assertThat(fieldNames(single)).as(r.label() + " 単件の既読の応答のルートの鍵").containsExactly("data");
            assertThat(fieldNames(single.path("data"))).as(r.label() + " 単件の既読の応答の data の鍵")
                    .containsExactlyInAnyOrder("id", "isRead");
            assertThat(single.path("data").path("id").isIntegralNumber()).as(r.label() + " data.id は整数").isTrue();
            assertThat(single.path("data").path("id").asLong()).as(r.label() + " data.id は対象の告知").isEqualTo(feed.getId());
            assertThat(single.path("data").path("isRead").isBoolean()).as(r.label() + " data.isRead は真偽値").isTrue();
            assertThat(single.path("data").path("isRead").asBoolean()).as(r.label() + " data.isRead").isTrue();
            JsonNode batch = objectMapper.readTree(r.batchBody());
            assertThat(fieldNames(batch)).as(r.label() + " read-batch の応答のルートの鍵").containsExactly("data");
            assertThat(fieldNames(batch.path("data"))).as(r.label() + " read-batch の応答の data の鍵")
                    .containsExactly("markedCount");
            assertThat(batch.path("data").path("markedCount").isIntegralNumber()).isTrue();
            assertThat(batch.path("data").path("markedCount").asInt()).as(r.label() + " markedCount").isEqualTo(1);
            for (String body : List.of(r.singleBody(), r.batchBody())) {
                assertThat(body).as(r.label() + " の既読の応答に題名・抜粋が無い")
                        .doesNotContain(feed.getTitleCache(), feed.getExcerptCache(),
                                r.twin().getTitleCache(), r.twin().getExcerptCache());
                assertThat(body).as(r.label() + " の既読の応答に元の情報・本文の鍵が無い")
                        .doesNotContain("sourceId", "sourceType", "source_id", "source_type", "titleCache",
                                "excerptCache", "title_cache", "excerpt_cache", "blogPost", "body");
            }
        }

        /**
         * 【既読資格の増加の記録】ダッシュボードに出ず本文も読めない告知を、T3 の者が ID 指定で既読にできること（実測の固定）。
         * S7 は掲載とプレビューだけを元の資格で絞り、既読の経路（{@code AnnouncementReadCommandService}）は宛先資格と告知自身の
         * 課金だけを見るので、②で宛先に新しく一致した T3 の者は単件 200・read-batch 1件で既読行が書かれる。旧照合では T3 に
         * 一致しない（{@link #assertLegacyMissesT3}）ので、修正前は 404・0件と推定（旧の既読は未実測）。応答は id・isRead・
         * markedCount だけで、題名・抜粋・元の情報は返さない（{@link #assertReadResponsesCarryNoContent}）。この増加を是正する
         * （既読も元の資格で絞る）なら、ここの期待を反転させること（期待を緩めて通さない）。
         */
        private void assertReadEligibility(ReadObserved r, AnnouncementFeedEntity feed) throws Exception {
            assertThat(r.singleStatus()).as(r.label() + "【既読資格の増加の記録】単件の既読が通る").isEqualTo(200);
            assertThat(r.singleRows()).as(r.label() + " 単件の既読で既読行が書かれる").isEqualTo(1);
            assertThat(r.batchStatus()).as(r.label() + " read-batch").isEqualTo(200);
            assertThat(r.batchMarked()).as(r.label() + "【既読資格の増加の記録】read-batch で既読になる").isEqualTo(1);
            assertThat(r.batchRows()).as(r.label() + " read-batch で既読行が書かれる").isEqualTo(1);
            assertReadResponsesCarryNoContent(r, feed);
        }

        /** 最終結果が LOCKED の項目の形（題名だけ。元の種別・ID・抜粋・宛先の記録のキーが無い）を主張する（D7・D8）。 */
        private void assertTitleOnlyLocked(Observed o, AnnouncementFeedEntity feed) {
            assertThat(o.fields()).as(o.label() + "（T3 のダッシュボードは access_state=LOCKED で題名だけ）")
                    .containsEntry("id", "値:" + feed.getId())
                    .containsEntry("title_cache", "非空")
                    .containsEntry("access_state", "値:LOCKED")
                    .containsEntry("source_type", "キーなし")
                    .containsEntry("source_id", "キーなし")
                    .containsEntry("excerpt_cache", "キーなし")
                    .containsEntry("target_audience", "キーなし");
        }

        /** 元を読める者について、告知 FULL の項目として元の種別・ID・非空の抜粋が返ること（正しい表示）を区別付きで主張する。 */
        private void assertReadableFull(Observed o, AnnouncementFeedEntity feed, Long sourceId) {
            assertThat(o.fields()).as(o.label() + "（T3 のダッシュボード）")
                    .containsEntry("id", "値:" + feed.getId())
                    .containsEntry("title_cache", "非空")
                    .containsEntry("access_state", "値:FULL")
                    .containsEntry("source_type", "値:" + feed.getSourceType().name())
                    .containsEntry("source_id", "値:" + sourceId)
                    .containsEntry("excerpt_cache", "非空")
                    // チームのダッシュボードには宛先の記録を出さない（キーはあるが値は null）
                    .containsEntry("target_audience", "null");
        }

        private void assertLockedPreviewHidesSource(JsonNode data) {
            assertThat(data.path("accessState").asText()).isEqualTo("LOCKED");
            assertThat(data.path("sourceId").isNull()).as("プレビューの sourceId は null").isTrue();
            assertThat(data.path("sourceUrl").isNull()).as("プレビューの sourceUrl は null").isTrue();
            assertThat(data.path("blogPost").isNull()).as("プレビューの本文は null").isTrue();
        }
    }

    // ═════════════════════ AC-B8d 正式に削除した通常の掲示板（H3・指摘2） ═════════════════════

    /**
     * 正式の削除操作 {@code BulletinThreadService#deleteThread}（{@code softDelete}）で元スレッドを消した同じ告知 ID について、
     * ダッシュボード・プレビュー・単件の既読・read-batch を確かめる（陣立て書 AC-B8d。SQL の {@code source_deleted_at} 直書きの試験
     * {@link #b8_existingExclusionsStillApply} とは別条件）。
     *
     * <p>正式の削除は {@code bulletin_threads.deleted_at} を立てるだけで、告知の {@code source_deleted_at} を立てない。S3
     * （CMP-261231-1138。PR #7077）の前は告知の検索条件が通常スレッドの論理削除を除かなかったので、修正後の T3 には削除済み
     * スレッドの告知が新しく掲載され、既読にもできた（旧版の本 IT はその実測を「露出の記録」として固定していた）。S3 で正式に
     * 削除した掲示板の告知は全経路（ダッシュボード・一覧・単件の既読・read-batch）から除かれるようになったので、本 IT は
     * <b>是正後の正しい挙動</b>を主張する（陣立て書 §4-3 の反転。期待を緩めたのではなく、仕様に基づく反転）: T3 の MEMBER・
     * ADMIN・SUPPORTER にも、先頭の T1 にも掲載されず、単件の既読は 404 で既読行が書かれず、read-batch は 0 件。プレビューは 404。
     * 削除前は同じ閲覧者に掲載・委任 200 であることを陽性対照として主張する。修正前の T3 は旧照合で不一致なので、もともと
     * 不掲載・404・0件（前提として {@link #legacyTeamSelected} で主張）。つまり②は T3 へ新しい露出を起こさない。</p>
     */
    @Nested
    @DisplayName("AC-B8d 正式に削除した通常の掲示板の告知（[t1,t3]。S3 の是正後は T3・T1 とも全経路で除く）")
    class B8dFormalBulletinDelete {

        @Autowired private com.mannschaft.app.bulletin.service.BulletinThreadService bulletinThreadService;

        @ParameterizedTest(name = "閲覧者={0} 告知={1}")
        @org.junit.jupiter.params.provider.CsvSource({"M3, MEMBERS_AND_ABOVE", "A3, MEMBERS_AND_ABOVE",
                "S3, SUPPORTERS_AND_ABOVE"})
        @DisplayName("T3 の MEMBER・ADMIN・SUPPORTER: BulletinThreadService#deleteThread の後、source_deleted_at は未設定のままでも、T3 のダッシュボードに掲載されず、単件の既読 404（既読行0）・read-batch 0件・プレビュー 404（新しい露出なし。削除前は掲載・委任 200）")
        void formallyDeletedThreadFeed(String who, String visibility) throws Exception {
            BulletinThreadEntity thread1 = orgThread(author);
            AnnouncementFeedEntity single = saveFeed(AnnouncementSourceType.BULLETIN_THREAD, thread1.getId(), author,
                    visibility, teams(t1, t3));
            BulletinThreadEntity thread2 = orgThread(author);
            AnnouncementFeedEntity batch = saveFeed(AnnouncementSourceType.BULLETIN_THREAD, thread2.getId(), author,
                    visibility, teams(t1, t3));
            String beforeDelete = observePreview(single, who);
            boolean beforeDeleteOnT3 = teamNotice(who, t3, single.getId()).isPresent();
            assertLegacyMissesT3(single);
            assertLegacyMissesT3(batch);

            deleteThreads(thread1, thread2, single, batch);

            boolean onDashboardSingle = teamNotice(who, t3, single.getId()).isPresent();
            boolean onDashboardBatch = teamNotice(who, t3, batch.getId()).isPresent();
            String previewSingle = observePreview(single, who);
            String previewBatch = observePreview(batch, who);
            int singleRead = singleReadStatus(single, who);
            int batchMarked = readBatchMarked(List.of(batch.getId()), who);
            System.out.println("AC-B8d RECORD who=" + who + " 削除前のプレビュー=" + beforeDelete + " 削除前の掲載T3="
                    + beforeDeleteOnT3 + " single=" + single.getId() + " dashboardT3=" + onDashboardSingle
                    + " preview=" + previewSingle + " singleRead=" + singleRead + " | batch=" + batch.getId()
                    + " dashboardT3=" + onDashboardBatch + " preview=" + previewBatch + " readBatchMarked=" + batchMarked);

            assertThat(beforeDelete).as("陽性対照: 削除前は委任 200").isEqualTo("委");
            assertThat(beforeDeleteOnT3).as("陽性対照: 削除前は T3 のダッシュボードに掲載される").isTrue();
            assertThat(onDashboardSingle).as("S3 の後: T3 のダッシュボードに掲載されない").isFalse();
            assertThat(onDashboardBatch).isFalse();
            assertNoTraceInTeamNotices(who, t3, "S3 の後の T3", single, batch);
            assertThat(previewSingle).as("プレビューは元スレッドが読めないので 404").isEqualTo("404");
            assertThat(previewBatch).isEqualTo("404");
            assertThat(singleRead).as("S3 の後: 単件の既読は 404").isEqualTo(404);
            assertThat(countRead(single.getId(), people.get(who))).as("既読行は書かれない").isZero();
            assertThat(batchMarked).as("S3 の後: read-batch は 0 件").isZero();
            assertThat(countRead(batch.getId(), people.get(who))).isZero();
        }

        @Test
        @DisplayName("T1（先頭）の MEMBER: deleteThread の後、T1 のダッシュボードに掲載されず、単件の既読 404（既読行0）・read-batch 0件・プレビュー 404（S3 が先頭にも効く対照。削除前は掲載・委任 200・既読の前には何も書かない）")
        void formallyDeletedThreadFeedIsRejectedForT1() throws Exception {
            BulletinThreadEntity thread1 = orgThread(author);
            AnnouncementFeedEntity single = saveFeed(AnnouncementSourceType.BULLETIN_THREAD, thread1.getId(), author,
                    AnnouncementVisibility.MEMBERS_AND_ABOVE, teams(t1, t3));
            BulletinThreadEntity thread2 = orgThread(author);
            AnnouncementFeedEntity batch = saveFeed(AnnouncementSourceType.BULLETIN_THREAD, thread2.getId(), author,
                    AnnouncementVisibility.MEMBERS_AND_ABOVE, teams(t1, t3));
            String beforeDelete = observePreview(single, "M1");
            boolean beforeDeleteOnT1 = teamNotice("M1", t1, single.getId()).isPresent();

            deleteThreads(thread1, thread2, single, batch);

            boolean onT1Single = teamNotice("M1", t1, single.getId()).isPresent();
            boolean onT1Batch = teamNotice("M1", t1, batch.getId()).isPresent();
            String previewSingle = observePreview(single, "M1");
            String previewBatch = observePreview(batch, "M1");
            int singleRead = singleReadStatus(single, "M1");
            int batchMarked = readBatchMarked(List.of(batch.getId()), "M1");
            System.out.println("AC-B8d RECORD who=M1 削除前のプレビュー=" + beforeDelete + " 削除前の掲載T1=" + beforeDeleteOnT1
                    + " single=" + single.getId() + " dashboardT1=" + onT1Single + " preview=" + previewSingle
                    + " singleRead=" + singleRead + " | batch=" + batch.getId() + " dashboardT1=" + onT1Batch
                    + " preview=" + previewBatch + " readBatchMarked=" + batchMarked);

            assertThat(beforeDelete).as("陽性対照: 削除前は委任 200").isEqualTo("委");
            assertThat(beforeDeleteOnT1).as("陽性対照: 削除前は T1 のダッシュボードに掲載される").isTrue();
            assertThat(onT1Single).as("S3 の後: T1 のダッシュボードに掲載されない").isFalse();
            assertThat(onT1Batch).isFalse();
            assertNoTraceInTeamNotices("M1", t1, "S3 の後の T1", single, batch);
            assertThat(previewSingle).as("プレビューは元スレッドが読めないので 404").isEqualTo("404");
            assertThat(previewBatch).isEqualTo("404");
            assertThat(singleRead).as("S3 の後: T1 の単件の既読は 404").isEqualTo(404);
            assertThat(countRead(single.getId(), people.get("M1"))).as("既読行は書かれない").isZero();
            assertThat(batchMarked).as("S3 の後: T1 の read-batch は 0 件").isZero();
            assertThat(countRead(batch.getId(), people.get("M1"))).isZero();
        }

        /** 正式の操作で 2 つのスレッドを消し、元の deleted_at が立ち、告知の source_deleted_at は立たないことを確かめる。 */
        private void deleteThreads(BulletinThreadEntity thread1, BulletinThreadEntity thread2,
                                   AnnouncementFeedEntity single, AnnouncementFeedEntity batch) {
            flushAndClear();
            bulletinThreadService.deleteThread(com.mannschaft.app.bulletin.ScopeType.ORGANIZATION, orgX,
                    thread1.getId(), author);
            bulletinThreadService.deleteThread(com.mannschaft.app.bulletin.ScopeType.ORGANIZATION, orgX,
                    thread2.getId(), author);
            flushAndClear();
            assertThat(threadDeletedAt(thread1.getId())).as("正式の削除で元スレッドの deleted_at が立つ").isNotNull();
            assertThat(threadDeletedAt(thread2.getId())).isNotNull();
            assertThat(row(single.getId()).get("source_deleted_at")).as("告知の source_deleted_at は立たない")
                    .isNull();
            assertThat(row(batch.getId()).get("source_deleted_at")).isNull();
        }
    }

    // ═════════════════════ AC-B8・B8f・B8s 押し出しと開始前告知（新旧の比較・指摘3） ═════════════════════

    /**
     * 新しく一致した [t1,t3] の告知 X が、従来から T3 に一致していた告知（全チーム宛て）を上限から押し出すこと、
     * FE の描画 ID と一括既読の ID が変わること、開始前の告知が掲載・既読になることを、新旧で比較できる形で固定する
     * （陣立て書 AC-B8・B8f・B8s。Codex 検分 1134 指摘3）。
     *
     * <p>新旧の比較の作り: 各試験は、(1) X の読み戻し値が旧照合では T3 に一致しないこと（{@link #legacyTeamSelected}）、
     * (2) 旧判定での期待（X を候補から除いた結果）、(3) 新判定での期待を、それぞれ RECORD 行に書いてから新判定の期待を主張する。
     * 修正を一時的に戻した実行では、RECORD 行の実測値が (2) に一致する（scratchpad/b/ の記録）。</p>
     *
     * <p>FE の描画・一括既読は {@code WidgetAnnouncements.vue} の規則を {@link #feView} で再現する（ピン留めは 3 件まで
     * 〔チームの全件ページがあるとき。{@code :135-144}〕、通常は 5 件まで、一括既読はチーム項目のスコープごとの team read-all と、
     * 取得済み一覧の組織の未読の read-batch〔{@code :222-239}〕）。FE の処理自体は②で変わらない（是正は S2）。</p>
     */
    @Nested
    @DisplayName("AC-B8・B8f・B8s 新しく一致した [t1,t3] による押し出し・描画と一括既読・開始前告知（T3 の MEMBER）")
    class B8Displacement {

        @Autowired private com.mannschaft.app.social.announcement.audience.AnnouncementAudienceMatcher matcher;

        @Test
        @DisplayName("AC-B8 BE の応答の5件目・6件目: 新しい X が先頭に入り、従来5件目だった E が押し出される（旧判定 A〜E → 新判定 X・A〜D）")
        void beFiveSixBoundary() throws Exception {
            List<AnnouncementFeedEntity> olds = allTeamFeeds(5, 1);
            AnnouncementFeedEntity x = bulletinFeed(AnnouncementVisibility.MEMBERS_AND_ABOVE, t1, t3);
            setCreatedAt(x.getId(), 0);
            assertLegacyMissesT3(x);

            List<Long> be = dashboardIds("M3", t3);
            List<Long> legacy = ids(olds);
            List<Long> expected = List.of(x.getId(), olds.get(0).getId(), olds.get(1).getId(), olds.get(2).getId(),
                    olds.get(3).getId());
            System.out.println("AC-B8 RECORD 5/6 X=" + x.getId() + " BE=" + be + " 旧判定の期待=" + legacy
                    + " 新判定の期待=" + expected + " 押し出し=" + olds.get(4).getId());
            assertThat(be).as("新判定の BE の5件").containsExactlyElementsOf(expected);
            assertThat(be).as("従来5件目だった E は外れる").doesNotContain(olds.get(4).getId());
            assertThat(dashboardIds("M1", t1)).as("T1（先頭）は前後とも同じ X・A〜D（対照）").containsExactlyElementsOf(expected);
        }

        @Test
        @DisplayName("AC-B8 Matcher の20件目・21件目: 新しい X が入り、従来20件目だった告知が Matcher の結果から外れる")
        void matcherTwentyTwentyOneBoundary() {
            List<AnnouncementFeedEntity> olds = allTeamFeeds(20, 1);
            AnnouncementFeedEntity x = bulletinFeed(AnnouncementVisibility.MEMBERS_AND_ABOVE, t1, t3);
            setCreatedAt(x.getId(), 0);
            assertLegacyMissesT3(x);

            List<Long> picked = matcherIds(t3);
            List<Long> expected = new ArrayList<>();
            expected.add(x.getId());
            expected.addAll(ids(olds).subList(0, 19));
            System.out.println("AC-B8 RECORD 20/21 X=" + x.getId() + " Matcher=" + picked + " 旧判定の期待=" + ids(olds)
                    + " 押し出し=" + olds.get(19).getId());
            assertThat(picked).as("新判定の Matcher の20件").containsExactlyElementsOf(expected);
        }

        @Test
        @DisplayName("AC-B8 Matcher の20件目・21件目（ピン留め優先）: 最も古いピン留めの X が先頭に入り、従来20件目の告知が外れる。BE の5件は作成日時順なので X は出ない")
        void matcherPinnedPriority() throws Exception {
            List<AnnouncementFeedEntity> olds = allTeamFeeds(20, 1);
            AnnouncementFeedEntity x = bulletinFeed(AnnouncementVisibility.MEMBERS_AND_ABOVE, t1, t3);
            setCreatedAt(x.getId(), 60);
            pin(x.getId());
            assertLegacyMissesT3(x);

            List<Long> picked = matcherIds(t3);
            List<Long> expected = new ArrayList<>();
            expected.add(x.getId());
            expected.addAll(ids(olds).subList(0, 19));
            List<Long> be = dashboardIds("M3", t3);
            System.out.println("AC-B8 RECORD 20/21 pinned X=" + x.getId() + " Matcher=" + picked + " BE=" + be
                    + " 旧判定の期待 Matcher=" + ids(olds) + " BE=" + ids(olds).subList(0, 5));
            assertThat(picked).as("ピン留めの X が先頭、従来20件目は外れる").containsExactlyElementsOf(expected);
            assertThat(be).as("BE の5件は作成日時の新しい順で、古い X は入らない（前後で同じ）")
                    .containsExactlyElementsOf(ids(olds).subList(0, 5));
        }

        @Test
        @DisplayName("AC-B8f ピン留め A・B・C＋通常2件に、新しいピン留め X: 描画は X・A・B（＋通常1件）、C は描画されないのに一括既読に入る。通常の2件目は BE から外れる")
        void newPinnedPushesOutC() throws Exception {
            List<AnnouncementFeedEntity> pinned = allTeamFeeds(3, 1);
            pinned.forEach(f -> pin(f.getId()));
            List<AnnouncementFeedEntity> normal = allTeamFeeds(2, 4);
            AnnouncementFeedEntity x = bulletinFeed(AnnouncementVisibility.MEMBERS_AND_ABOVE, t1, t3);
            setCreatedAt(x.getId(), 0);
            pin(x.getId());
            assertLegacyMissesT3(x);
            Long a = pinned.get(0).getId();
            Long b = pinned.get(1).getId();
            Long c = pinned.get(2).getId();
            Long n1 = normal.get(0).getId();
            Long n2 = normal.get(1).getId();

            FeView view = observeFe("B8f-C", List.of(a, b, c, n1, n2), List.of(a, b, c, n1, n2), List.of(a, b, c, n1, n2));
            assertThat(view.be()).containsExactly(x.getId(), a, b, c, n1);
            assertThat(view.rendered()).as("描画: ピン留め3件（X・A・B）＋通常").containsExactly(x.getId(), a, b, n1);
            assertThat(view.orgReadBatch()).as("一括既読: 描画されない C を含む").containsExactly(x.getId(), a, b, c, n1);
            assertThat(view.teamReadAll()).isEmpty();
            assertThat(view.dbRead()).containsExactlyInAnyOrder(x.getId(), a, b, c, n1);
            assertThat(view.dbRead()).as("BE から外れた通常の2件目は既読にならない").doesNotContain(n2);
        }

        @Test
        @DisplayName("AC-B8f ピン留め A・B・C より古いピン留め X: X 自身は描画されず、一括既読だけされる。通常の2件目は BE から外れる")
        void newPinnedItselfNotRendered() throws Exception {
            List<AnnouncementFeedEntity> pinned = allTeamFeeds(3, 1);
            pinned.forEach(f -> pin(f.getId()));
            AnnouncementFeedEntity x = bulletinFeed(AnnouncementVisibility.MEMBERS_AND_ABOVE, t1, t3);
            setCreatedAt(x.getId(), 4);
            pin(x.getId());
            List<AnnouncementFeedEntity> normal = allTeamFeeds(2, 5);
            assertLegacyMissesT3(x);
            Long a = pinned.get(0).getId();
            Long b = pinned.get(1).getId();
            Long c = pinned.get(2).getId();
            Long n1 = normal.get(0).getId();
            Long n2 = normal.get(1).getId();

            FeView view = observeFe("B8f-X", List.of(a, b, c, n1, n2), List.of(a, b, c, n1, n2), List.of(a, b, c, n1, n2));
            assertThat(view.be()).containsExactly(a, b, c, x.getId(), n1);
            assertThat(view.rendered()).as("描画: X は4件目のピン留めで出ない").containsExactly(a, b, c, n1);
            assertThat(view.orgReadBatch()).as("一括既読: 描画されない X を含む").containsExactly(a, b, c, x.getId(), n1);
            assertThat(view.dbRead()).containsExactlyInAnyOrder(a, b, c, x.getId(), n1);
        }

        @Test
        @DisplayName("AC-B8f チーム告知と組織告知の混在: 新しい組織 X がチーム告知 E を押し出し、チーム read-all が送られなくなる（1回→0回）。E・F は未読のまま")
        void mixedTeamAndOrgFeeds() throws Exception {
            List<AnnouncementFeedEntity> orgs = allTeamFeeds(4, 1);
            AnnouncementFeedEntity e = teamFeed(5);
            AnnouncementFeedEntity f = teamFeed(6);
            AnnouncementFeedEntity x = bulletinFeed(AnnouncementVisibility.MEMBERS_AND_ABOVE, t1, t3);
            setCreatedAt(x.getId(), 0);
            assertLegacyMissesT3(x);
            List<Long> abcd = ids(orgs);
            List<Long> legacyBe = new ArrayList<>(abcd);
            legacyBe.add(e.getId());

            FeView view = observeFe("B8f-mix", legacyBe, legacyBe, abcd);
            System.out.println("AC-B8f RECORD mix 旧判定の期待: team read-all=[" + t3 + "] DB 既読=" + abcd + "+E=" + e.getId()
                    + "+F=" + f.getId());
            List<Long> expectedBe = new ArrayList<>();
            expectedBe.add(x.getId());
            expectedBe.addAll(abcd);
            assertThat(view.be()).containsExactlyElementsOf(expectedBe);
            assertThat(view.teamReadAll()).as("チーム read-all の送信（旧判定では T3 に1回）").isEmpty();
            assertThat(view.orgReadBatch()).as("組織 read-batch の ID").containsExactlyElementsOf(expectedBe);
            assertThat(view.dbRead()).containsExactlyInAnyOrderElementsOf(expectedBe);
            assertThat(view.dbRead()).as("チーム告知 E（押し出し）・F（取得範囲外）は未読のまま").doesNotContain(e.getId(), f.getId());
        }

        @Test
        @DisplayName("AC-B8s 開始前の [t1,t3] 告知: T3 のダッシュボードに掲載され、単件の既読 200・read-batch 1件（修正前は不掲載・404・0件）。組織一覧は除き、プレビューは 404（前後で同じ）")
        void notYetStartedFeed() throws Exception {
            AnnouncementFeedEntity single = blogFeed(AnnouncementVisibility.PUBLIC, Visibility.PUBLIC, t1, t3);
            AnnouncementFeedEntity batch = blogFeed(AnnouncementVisibility.PUBLIC, Visibility.PUBLIC, t1, t3);
            AnnouncementFeedEntity started = blogFeed(AnnouncementVisibility.PUBLIC, Visibility.PUBLIC, t1, t3);
            setStartsInFuture(single.getId());
            setStartsInFuture(batch.getId());
            assertLegacyMissesT3(single);
            assertLegacyMissesT3(batch);

            Optional<Map<String, Object>> dashSingleItem = teamNotice("M3", t3, single.getId());
            boolean dashSingle = dashSingleItem.isPresent();
            boolean dashBatch = teamNotice("M3", t3, batch.getId()).isPresent();
            Map<String, String> singleFields = dashSingleItem.map(OrgAnnouncementTeamSelectionReadbackIT::fields)
                    .orElseGet(() -> Map.of("掲載", "なし"));
            List<Long> listed = orgList("M3").ids();
            String preview = observePreview(single, "M3");
            int singleRead = singleReadStatus(single, "M3");
            int batchMarked = readBatchMarked(List.of(batch.getId()), "M3");
            System.out.println("AC-B8s RECORD single=" + single.getId() + " batch=" + batch.getId() + " dashboardT3="
                    + dashSingle + "/" + dashBatch + " 項目(single)=" + singleFields + " orgList=" + listed + " preview=" + preview + " singleRead="
                    + singleRead + " readBatchMarked=" + batchMarked + " 旧判定の期待: dashboard=false/false singleRead=404"
                    + " readBatchMarked=0");

            assertThat(listed).as("陽性対照: 開始済みの同じ形の告知は組織一覧に出る").contains(started.getId());
            assertThat(dashSingle).as("T3 のダッシュボードに掲載（S5）").isTrue();
            assertThat(dashBatch).isTrue();
            // 返却項目の実測（S5 は S7 の対象外。元の公開記事を読めるので FULL で元の種別・ID・抜粋を返す。残存影響として記録）
            assertThat(singleFields).as("T3 のダッシュボードの項目（開始前でも FULL）")
                    .containsEntry("id", "値:" + single.getId())
                    .containsEntry("title_cache", "非空")
                    .containsEntry("access_state", "値:FULL")
                    .containsEntry("source_type", "値:BLOG_POST")
                    .containsEntry("source_id", "値:" + single.getSourceId())
                    .containsEntry("excerpt_cache", "非空");
            assertThat(listed).as("組織一覧は開始前を除く（前後で同じ）").doesNotContain(single.getId(), batch.getId());
            assertThat(preview).as("プレビューは開始前を除く（前後で同じ）").isEqualTo("404");
            assertThat(singleRead).as("単件の既読が新しく通る").isEqualTo(200);
            assertThat(batchMarked).as("read-batch で新しく既読になる").isEqualTo(1);
        }

        // ─── B8 の観測ヘルパー ───

        private record FeView(List<Long> be, List<Long> rendered, List<Long> orgReadBatch, List<Long> teamReadAll,
                              List<Long> dbRead) { }

        /**
         * T3 の MEMBER のダッシュボードの BE の取得 ID から、FE の描画 ID・一括既読で送る ID を {@code WidgetAnnouncements.vue}
         * の規則で求め、実際に team read-all・組織 read-batch を送って DB 上の既読 ID を読む。旧判定の期待も RECORD に残す。
         */
        private FeView observeFe(String label, List<Long> legacyBe, List<Long> legacyRendered, List<Long> legacyBatch)
                throws Exception {
            List<Map<String, Object>> items = teamNotices(people.get("M3"), t3);
            List<Long> be = items.stream().map(i -> ((Number) i.get("id")).longValue()).toList();
            List<Long> pinnedIds = items.stream().filter(i -> Boolean.TRUE.equals(i.get("is_pinned")))
                    .limit(3).map(i -> ((Number) i.get("id")).longValue()).toList();
            List<Long> normalIds = items.stream().filter(i -> !Boolean.TRUE.equals(i.get("is_pinned")))
                    .limit(5).map(i -> ((Number) i.get("id")).longValue()).toList();
            List<Long> rendered = new ArrayList<>(pinnedIds);
            rendered.addAll(normalIds);
            List<Long> teamScopes = items.stream().filter(i -> "TEAM".equals(i.get("scope_type")))
                    .map(i -> ((Number) i.get("scope_id")).longValue()).distinct().toList();
            List<Long> orgUnread = items.stream()
                    .filter(i -> "ORGANIZATION".equals(i.get("scope_type")) && !Boolean.TRUE.equals(i.get("is_read")))
                    .map(i -> ((Number) i.get("id")).longValue()).toList();
            for (Long team : teamScopes) {
                teamReadAll(team, "M3");
            }
            if (!orgUnread.isEmpty()) {
                readBatchMarked(orgUnread, "M3");
            }
            List<Long> dbRead = readFeedIds(people.get("M3"));
            System.out.println("AC-B8f RECORD " + label + " BE=" + be + " 描画=" + rendered + " read-batch=" + orgUnread
                    + " team-read-all=" + teamScopes + " DB既読=" + dbRead + " | 旧判定の期待 BE=" + legacyBe
                    + " 描画=" + legacyRendered + " read-batch=" + legacyBatch);
            return new FeView(be, rendered, orgUnread, teamScopes, dbRead);
        }

        private List<Long> matcherIds(Long teamId) {
            flushAndClear();
            return matcher.findVisibleOrgFeeds(teamId, java.util.Set.of(AnnouncementVisibility.PUBLIC,
                            AnnouncementVisibility.SUPPORTERS_AND_ABOVE, AnnouncementVisibility.MEMBERS_AND_ABOVE), 20)
                    .stream().map(AnnouncementFeedEntity::getId).toList();
        }

        /** 全チーム宛て（従来から T3 に一致していた告知）を n 件、作成日時を startMinutes 分前から1分ずつ古くして作る。 */
        private List<AnnouncementFeedEntity> allTeamFeeds(int n, int startMinutes) {
            List<AnnouncementFeedEntity> feeds = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                AnnouncementFeedEntity feed = bulletinFeed(AnnouncementVisibility.MEMBERS_AND_ABOVE);
                setCreatedAt(feed.getId(), startMinutes + i);
                feeds.add(feed);
            }
            return feeds;
        }

        /** T3 のチーム告知（掲示板）を作り、作成日時を minutesAgo 分前にする。 */
        private AnnouncementFeedEntity teamFeed(int minutesAgo) {
            BulletinThreadEntity thread = BulletinThreadEntity.builder()
                    .scopeType(com.mannschaft.app.bulletin.ScopeType.TEAM).scopeId(t3)
                    .authorId(people.get("A3")).title("T3 の掲示板").body("本文").build();
            em.persist(thread);
            AnnouncementFeedEntity feed = AnnouncementFeedEntity.builder().scopeType(AnnouncementScopeType.TEAM)
                    .scopeId(t3).sourceType(AnnouncementSourceType.BULLETIN_THREAD).sourceId(thread.getId())
                    .authorId(people.get("A3")).titleCache("T3 のチーム告知").excerptCache("T3 の要約")
                    .visibility(AnnouncementVisibility.MEMBERS_AND_ABOVE).build();
            em.persist(feed);
            setCreatedAt(feed.getId(), minutesAgo);
            return feed;
        }

        private List<Long> dashboardIds(String who, Long teamId) {
            return teamNotices(people.get(who), teamId).stream().map(i -> ((Number) i.get("id")).longValue()).toList();
        }

        private List<Long> ids(List<AnnouncementFeedEntity> feeds) {
            return feeds.stream().map(AnnouncementFeedEntity::getId).toList();
        }

        private void teamReadAll(Long teamId, String who) throws Exception {
            flushAndClear();
            String path = "/api/v1/teams/" + teamId + "/announcements/read-all";
            int status = mockMvc.perform(post(path).servletPath(path).with(user(people.get(who).toString())))
                    .andReturn().getResponse().getStatus();
            assertThat(status).as("team read-all").isEqualTo(200);
            em.flush();
        }
    }

    // ═════════════════════ 旧照合の再現（新旧の比較の前提） ═════════════════════

    /**
     * 35b89408 の {@code AnnouncementAudienceMatcher#teamSelected}（修正前の照合）をそのまま再現する。
     * 新旧の比較の前提（「旧照合ではこの告知は T3 に一致しない」）を試験の中で主張するために使う。
     */
    static boolean legacyTeamSelected(String targetTeamIds, Long teamId) {
        String needle = teamId.toString();
        return targetTeamIds.contains("\"" + needle + "\"")
                || targetTeamIds.matches(".*[\\[,]" + needle + "[,\\]].*");
    }

    /** DB から読み戻した保存値が、旧照合では T1 に一致し T3 に一致しないこと（新しい判定でだけ T3 に一致する告知であること）。 */
    private void assertLegacyMissesT3(AnnouncementFeedEntity feed) {
        flushAndClear();
        String stored = em.find(AnnouncementFeedEntity.class, feed.getId()).getTargetTeamIds();
        assertThat(stored).as("MySQL の JSON 列の読み戻し（AC-B0）").isEqualTo("[" + t1 + ", " + t3 + "]");
        assertThat(legacyTeamSelected(stored, t1)).as("旧照合: 先頭の T1 は一致").isTrue();
        assertThat(legacyTeamSelected(stored, t3)).as("旧照合: 2 番目の T3 は不一致（修正前の T3 には出ない）").isFalse();
        flushAndClear();
    }

    /** ダッシュボードの項目の返却状態を「キーなし」「null」「空」「非空」「値:…」で区別して記録する（第7回 L1）。 */
    private static Map<String, String> fields(Map<String, Object> item) {
        Map<String, String> f = new LinkedHashMap<>();
        for (String k : List.of("id", "title_cache", "access_state", "source_type", "source_id", "excerpt_cache",
                "target_audience")) {
            if (!item.containsKey(k)) {
                f.put(k, "キーなし");
            } else if (item.get(k) == null) {
                f.put(k, "null");
            } else if (k.equals("title_cache") || k.equals("excerpt_cache")) {
                f.put(k, item.get(k).toString().isEmpty() ? "空" : "非空");
            } else {
                f.put(k, "値:" + item.get(k));
            }
        }
        return f;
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

    /**
     * チームのダッシュボードの応答（お知らせの全項目）に、指定した告知の痕跡が1つも無いことを主張する（T1・T3 共通。
     * AC-B2d・AC-B8d）。痕跡 = 告知の ID、題名（title_cache）、抜粋（excerpt_cache）、元の（source_type, source_id）の組。
     * 告知の ID で項目を探すだけでは、別の項目に題名・抜粋・元の情報が残った場合を検出できないため、全項目を走査する。
     *
     * <p>元の ID は、(source_type, source_id) の組の不在に加えて、<b>source_id の値そのものがどの項目にも無い</b>ことも主張する
     * （種別を問わない。旧版の AC-B8d の T3 の検証と同じ強さを保つ）。各試験は setUp で組織・チームを新しく作り、応答に出うる
     * 告知はその試験で作ったものだけなので、種別の違う別の元（ブログと掲示板の ID の採番は別）と値が偶然に重なる無関係な項目は
     * 応答に入らない。</p>
     */
    private void assertNoTraceInTeamNotices(String who, Long teamId, String label, AnnouncementFeedEntity... feeds) {
        List<Map<String, Object>> items = teamNotices(people.get(who), teamId);
        for (AnnouncementFeedEntity feed : feeds) {
            assertThat(items).as(label + "（" + who + " の応答に告知 " + feed.getId() + " の ID・題名・抜粋・元の ID が無い）")
                    .noneMatch(i -> feed.getId().equals(asLong(i.get("id")))
                            || feed.getTitleCache().equals(i.get("title_cache"))
                            || feed.getExcerptCache().equals(i.get("excerpt_cache"))
                            || (feed.getSourceId().equals(asLong(i.get("source_id")))
                                && feed.getSourceType().name().equals(i.get("source_type"))));
            assertThat(items).as(label + "（" + who + " の応答のどの項目にも元の ID " + feed.getSourceId()
                            + " の値が無い。種別を問わない）")
                    .noneMatch(i -> feed.getSourceId().equals(asLong(i.get("source_id"))));
        }
    }

    /** 組織一覧（limit=50）から告知 1 件の行を取り出す（無ければ試験を失敗させる）。 */
    private JsonNode orgListItem(String who, Long feedId) throws Exception {
        flushAndClear();
        String path = "/api/v1/organizations/" + orgX + "/announcements";
        MvcResult result = mockMvc.perform(get(path).servletPath(path).param("limit", "50")
                .with(user(people.get(who).toString()))).andReturn();
        assertThat(result.getResponse().getStatus()).as(who + " の組織一覧").isEqualTo(200);
        for (JsonNode item : objectMapper.readTree(result.getResponse().getContentAsString()).path("data")) {
            if (item.path("id").asLong() == feedId) {
                return item;
            }
        }
        throw new AssertionError(who + " の組織一覧に告知 " + feedId + " が無い");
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
        BulletinThreadEntity thread = orgThread(author);
        return saveFeed(AnnouncementSourceType.BULLETIN_THREAD, thread.getId(), feedAuthor, visibility,
                teams(targetTeams));
    }

    private AnnouncementFeedEntity blogFeed(String feedVisibility, Visibility blogVisibility, Long... targetTeams) {
        BlogPostEntity post = saveBlog(blogVisibility);
        return saveFeed(AnnouncementSourceType.BLOG_POST, post.getId(), author, feedVisibility, teams(targetTeams));
    }

    private BlogPostEntity saveBlog(Visibility blogVisibility) {
        BlogPostEntity post = BlogPostEntity.builder().organizationId(orgX).authorId(author)
                .title("宛先2番目の記事").slug("ts-" + UUID.randomUUID()).body("記事の本文").visibility(blogVisibility)
                .status(PostStatus.PUBLISHED).postType(PostType.BLOG).build();
        em.persist(post);
        return post;
    }

    private BulletinThreadEntity orgThread(Long writer) {
        BulletinThreadEntity thread = BulletinThreadEntity.builder()
                .scopeType(com.mannschaft.app.bulletin.ScopeType.ORGANIZATION).scopeId(orgX)
                .authorId(writer).title("宛先2番目の掲示板").body("掲示板の本文").build();
        em.persist(thread);
        return thread;
    }

    /** 掲示板スレッドの添付（直属経路の添付の取得の確認用。OrgAnnouncementDelegatedPreviewIT#saveOrgAttachment と同じ形）。 */
    private void saveThreadAttachment(BulletinThreadEntity thread) {
        String fileKey = "ts-readback/" + UUID.randomUUID();
        BulletinAttachmentEntity attachment = BulletinAttachmentEntity.builder()
                .targetType(TargetType.THREAD).targetId(thread.getId()).fileKey(fileKey)
                .originalFilename("試練.pdf").fileSize(20L).contentType("application/pdf").createdBy(author).build();
        em.persist(attachment);
        em.persist(StorageAclEntity.builder().fileKey(fileKey).ownerId(author)
                .scopeType(StorageAclScopeType.ORGANIZATION).scopeKey(orgX.toString())
                .aclMode(StorageAclMode.CONTENT_BOUND).status(StorageAclStatus.CLAIMED)
                .contentType("application/pdf").parentContentReferenceType("BULLETIN_THREAD")
                .parentContentReferenceKey(thread.getId().toString())
                .attachmentBindingType("BULLETIN_ATTACHMENT")
                .attachmentBindingKey(attachment.getId().toString())
                .expiresAt(java.time.Instant.now().plusSeconds(3600)).build());
    }

    private Object threadDeletedAt(Long threadId) {
        em.flush();
        return em.createNativeQuery("SELECT deleted_at FROM bulletin_threads WHERE id = :id")
                .setParameter("id", threadId).getSingleResult();
    }

    /** 作成日時を「DB の現在時刻の minutesAgo 分前」にする（並びを固定するため。比較はすべて DB の時刻どうし）。 */
    private void setCreatedAt(Long feedId, int minutesAgo) {
        em.flush();
        em.createNativeQuery("UPDATE announcement_feeds SET created_at = NOW() - INTERVAL :m MINUTE WHERE id = :id")
                .setParameter("m", minutesAgo).setParameter("id", feedId).executeUpdate();
    }

    private void pin(Long feedId) {
        em.flush();
        em.createNativeQuery("UPDATE announcement_feeds SET is_pinned = TRUE, pinned_at = NOW(), pinned_by = :by "
                        + "WHERE id = :id")
                .setParameter("by", author).setParameter("id", feedId).executeUpdate();
    }

    private void setStartsInFuture(Long feedId) {
        em.flush();
        em.createNativeQuery("UPDATE announcement_feeds SET starts_at = NOW() + INTERVAL 1 DAY WHERE id = :id")
                .setParameter("id", feedId).executeUpdate();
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
