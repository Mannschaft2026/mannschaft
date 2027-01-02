package com.mannschaft.app.social.announcement;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.bulletin.entity.BulletinThreadEntity;
import com.mannschaft.app.bulletin.service.BulletinThreadService;
import com.mannschaft.app.common.visibility.perf.SqlIntentCounter;
import com.mannschaft.app.dashboard.service.DashboardService;
import com.mannschaft.app.inbox.service.InboxItemRow;
import com.mannschaft.app.inbox.service.adapter.AnnouncementInboxAdapter;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.organization.teamgroup.entity.OrgTeamGroupEntity;
import com.mannschaft.app.social.announcement.visibility.AnnouncementFeedVisibilityResolver;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import com.mannschaft.app.survey.SurveyStatus;
import com.mannschaft.app.survey.entity.SurveyEntity;
import com.mannschaft.app.team.entity.TeamOrgMembershipEntity;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * CMP-261231-1138（S3）試練: 正式に削除した掲示板スレッド（通常・アンケートの専用スレッド）と、スレッド行の無い孤児を元にする
 * お知らせを、一覧・ダッシュボード・本文プレビュー・個人横断フィード・受信箱・F00 Resolver・単件の既読・read-batch・read-all・
 * ピン留めの上限のどこにも残さないこと（陣立て書 gungi-1620-1138 第7版 §4-2 AC-1138-1〜13。方針 S3-C: 読む側で
 * 「論理削除されていないスレッドが存在する」を条件にする。マイグレーションなし）。
 *
 * <p>削除は正規の操作で行う: 掲示板の削除 API {@code DELETE /api/v1/{teams|organizations}/{id}/bulletin/threads/{threadId}}
 * （{@link BulletinThreadService#deleteThread} の {@code softDelete}。告知の {@code source_deleted_at} は立たない）を作者・管理者が叩く。過去に削除済みの既存データ（AC-1138-3）だけは {@code bulletin_threads.deleted_at} を SQL で直接立てて再現する。
 * 観測は実 Security Filter を通した MockMvc（{@code with(user(id))}）・実 {@link DashboardService}・実 Resolver・実 MySQL で行い、
 * 判定の部品をモックしない。新設予定のメソッド・型は参照しない（出陣の実装の形に依らない）。</p>
 *
 * <p>fixture: 組織 X に東グループ（T1）、T1・T2 が ACTIVE 加盟。OA=組織 X の ADMIN（組織スレッドの作者）、OM=組織の MEMBER、
 * OS=組織の SUPPORTER、T1M・T1N=T1 の MEMBER（組織の直属なし）、T1A=T1 の ADMIN（チームスレッドの作者）、S1=T1 の SUPPORTER、
 * G1=T1 の GUEST（user_roles のみ）、SA=SYSTEM_ADMIN のみ、OUT=どこにも所属しない。</p>
 *
 * <h2>試練の3区分（陣立て書 §6-1。TEST_CONVENTION.md §3.1.1 characterization test）</h2>
 * <ul>
 *   <li><b>R（今の欠陥を再現して赤。出陣で緑にする）</b>:
 *     {@code Routes#ac1_*}・{@code Routes#ac2_*}・{@code Routes#ac3_*}・{@code Routes#ac4_*}・{@code Routes#ac5_*}（AC-1138-1〜5）、
 *     {@code Principals#ac7_*}（AC-1138-7）、{@code Pin#ac8_削除と補充を3回繰り返す}（AC-1138-8 (2)(3)）、
 *     {@code Pin#ac8b_再公開に至る前の補充}（AC-1138-8b のうち元が非公開になった後の補充の段）、
 *     {@code ReadAll#ac10_*}（AC-1138-10 の read-all の一致）、
 *     {@code GuardTable} の行 DELETED_PLAIN・DELETED_SURVEY_PUBLISHED_PARENT・DELETED_SURVEY_DRAFT_PARENT・ORPHAN・NULL_THREAD_ID と
 *     {@code GuardTable#一括_全行を1回で}（AC-1138-10 の Guard の表）。</li>
 *   <li><b>G（初回から緑。現契約の固定）</b>: {@code Routes#ac6_*}（AC-1138-6 陽性対照）、{@code Pin#ac8_有効5件で6件目は409}（(1)）、
 *     {@code Pin#ac8_期限切れのピンは今と同じく数える}（(4)）、{@code Pin#ac8b_有効6件から追加は409_解除は200}、
 *     {@code ReadAll#ac9_*}（AC-1138-9）、{@code GuardTable} の行 LIVE_PLAIN・LIVE_SURVEY_PUBLISHED_PARENT・LIVE_SURVEY_DRAFT_PARENT・
 *     NULL_TYPE、{@code QueryCount#*}（AC-1138-11。陣立て書では S だが、既存の部品だけで実装前から測れるので実行形で置く。
 *     出陣が一括の実在照会を足した後も本数差0のままであることを見る）。</li>
 *   <li><b>S（実装後に評価。試練では骨子と期待だけ）</b>: 新設のメソッド・型を前提にするためここでは書かない
 *     （コンパイルできない呼び出しを置かない・{@code @Disabled} にしない）。出陣への申し送りは本 Javadoc の末尾の TODO と
 *     scratchpad の {@code 1138/S-skeletons.md} に置く。
 *     <ul>
 *       <li>AC-1138-8b（単体）: {@code AnnouncementWritePrecheck#assertPinnable} と {@code AnnouncementFeedService#togglePin} の両方が
 *           {@code AnnouncementFeedQueryRepository} の新しい「有効なピン」の集計1本を呼び、旧
 *           {@code countByScopeTypeAndScopeIdAndIsPinnedTrueAndSourceDeletedAtIsNull} をどちらも呼ばない（Mockito の verify / never）。
 *           あわせてモックで旧集計を固定している単体試験（{@code AnnouncementManageContentDecisionOrderTest}・
 *           {@code AnnouncementCommitteeClosureTest}・{@code AnnouncementFeedServiceTest}）を新しい集計に差し替える。</li>
 *       <li>AC-1138-10（Guard のモック単体の表）: 本 IT の {@code GuardTable} と同じ行を、掲示板側の新しい一括の実在・公開の照会を
 *           モックして単件・一括の両方で検査する。既存の {@code AnnouncementSourcePublicationGuardTest#otherTypesUntouched}
 *           （親の無いスレッドをモック既定値 {@code Optional.empty()} のまま「公開済み」と固定している）と
 *           {@code #retainPublished} の {@code other} 行（{@code findParentSurveyIds} の既定値の空 Map のまま残すと固定）、
 *           {@code AnnouncementSourcePublicationGuardBulletinThreadTest#plainThread_untouched}・{@code #retainPublished_dropsDraftSurveyThreads}
 *           の {@code plainThread} 行は、S3 で「生存スレッドのモックを足す」形に直す対象である。</li>
 *       <li>AC-1138-12（構造）: お知らせ側は掲示板の Repository を直接読まない・Guard を {@code @Transactional} の内側から呼ばない・
 *           ピンの集計を取引内から呼んでも {@code CrossDomainTransactionalTransitiveArchTest} が緑（ArchTest を出陣後に実行）。</li>
 *       <li>AC-1138-13（文書）: F02.6 §5.3（N9 の掲示板の記述）・§6（削除連動）・{@code :156} の上限の定義、
 *           {@code AnnouncementFeedEntity#isPinned} の Javadoc、{@code AnnouncementFeedQueryRepository#SOURCE_PUBLISHED_CONDITION}・
 *           Guard の Javadoc を「有効なピン」「生きているスレッドが存在する」に同期する（検分で差分を読む）。</li>
 *     </ul>
 *   </li>
 * </ul>
 *
 * <p>R の失敗は {@link SoftAssertions} で経路ごとにまとめて出す（どの経路が今赤かを1回の実行で読めるようにする）。
 * 各試験は消した告知と同じ形の<b>生きているスレッドの告知</b>を陽性対照として同じ経路に通し、対照が見えることを先に主張する
 * （「どこにも出ない」が空振りの緑にならないように）。</p>
 */
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261231-1138 正式に削除した掲示板スレッド・孤児を元にする告知は全経路から消える（S3）")
class AnnouncementBulletinThreadDeletedSourceIT extends AbstractMySqlIntegrationTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private DashboardService dashboardService;
    @Autowired private AnnouncementInboxAdapter inboxAdapter;
    @Autowired private AnnouncementFeedVisibilityResolver visibilityResolver;
    @Autowired private AnnouncementSourcePublicationGuard publicationGuard;
    @PersistenceContext private EntityManager em;

    private String key;
    private Long orgX;
    private UUID east;
    private Long t1;
    private Long t2;
    private Map<String, Long> people;

    @Autowired
    private PlatformTransactionManager transactionManager;

    private final List<TeamOrgFixtureHelper.CommittedScope> committedParents = new ArrayList<>();

    private Long commitParent(ScopeType scope, String name, String slug) {
        var parent = TeamOrgFixtureHelper.commitScope(transactionManager, em, scope, name, slug);
        committedParents.add(parent);
        return parent.id();
    }

    @AfterEach
    void removeCommittedParents() {
        committedParents.forEach(parent -> parent.rollbackAndDelete(transactionManager, em));
    }

    @BeforeEach
    void setUp() {
        key = UUID.randomUUID().toString().substring(0, 8);
        orgX = commitParent(ScopeType.ORGANIZATION, "S3 組織X " + key, "s3-x-" + key);
        east = saveGroup("東");
        t1 = commitParent(ScopeType.TEAM, "S3 T1 " + key, "s3-t1-" + key);
        t2 = TeamOrgFixtureHelper.insertTeam(em, "S3 T2 " + key, "s3-t2-" + key);
        affiliate(t1, east);
        affiliate(t2, null);

        people = new LinkedHashMap<>();
        Long oa = orgPerson("oa", RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, oa, "ADMIN", null, orgX);
        people.put("OA", oa);
        people.put("OM", orgPerson("om", RoleKind.MEMBER));
        people.put("OS", orgPerson("os", RoleKind.SUPPORTER));
        people.put("T1M", teamPerson("t1m", RoleKind.MEMBER));
        people.put("T1N", teamPerson("t1n", RoleKind.MEMBER));
        Long t1a = teamPerson("t1a", RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, t1a, "ADMIN", t1, null);
        people.put("T1A", t1a);
        people.put("S1", teamPerson("s1", RoleKind.SUPPORTER));
        Long g1 = saveUser("g1");
        MembershipTestHelper.insertUserRole(em, g1, "GUEST", t1, null);
        people.put("G1", g1);
        Long sa = saveUser("sa");
        MembershipTestHelper.insertUserRole(em, sa, "SYSTEM_ADMIN", null, null);
        people.put("SA", sa);
        people.put("OUT", saveUser("out"));
        em.flush();
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-1138-1〜6 経路ごとに消える（R）・生きているものは今と同じ（G）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("AC-1138-1〜6 経路")
    class Routes {

        @Test
        @DisplayName("R AC-1138-1 組織スレッドを deleteThread で消した告知（全チーム・[t1]・東グループ宛て）は、T1 と組織のダッシュボード・"
                + "組織一覧と未読件数・/me・プレビュー・F00 Resolver・受信箱に出ない。source_deleted_at は立たない")
        void ac1_組織スレッドの削除_読む経路() throws Exception {
            List<Long> live = orgFeedsOnLiveThreads(AnnouncementVisibility.MEMBERS_AND_ABOVE);
            List<Long> deleted = orgFeedsOnFormallyDeletedThreads(AnnouncementVisibility.MEMBERS_AND_ABOVE);
            SoftAssertions soft = new SoftAssertions();
            for (Long feed : deleted) {
                soft.assertThat(sourceDeletedAt(feed)).as("記録: 告知の source_deleted_at は立たない（S3-C は印に頼らない）")
                        .isNull();
            }
            assertHiddenOnReadRoutes(soft, live, deleted, AnnouncementScopeType.ORGANIZATION);
            soft.assertAll();
        }

        @Test
        @DisplayName("R AC-1138-1 削除済みスレッドの組織告知への単件の既読は不在と同じ 404 ANNOUNCE_001 で既読行0（T1M・OM・OA）")
        void ac1_組織スレッドの削除_単件の既読() throws Exception {
            List<Long> live = orgFeedsOnLiveThreads(AnnouncementVisibility.MEMBERS_AND_ABOVE);
            List<Long> deleted = orgFeedsOnFormallyDeletedThreads(AnnouncementVisibility.MEMBERS_AND_ABOVE);
            SoftAssertions soft = new SoftAssertions();
            for (String who : List.of("T1M", "OM", "OA")) {
                soft.assertThat(singleRead(AnnouncementScopeType.ORGANIZATION, live.get(0), who).status())
                        .as("前提: %s は生きているスレッドの告知を既読にできる", who).isEqualTo(200);
                for (Long feed : deleted) {
                    assertSingleReadNotFound(soft, AnnouncementScopeType.ORGANIZATION, feed, who);
                }
            }
            soft.assertAll();
        }

        @Test
        @DisplayName("R AC-1138-1 削除済みスレッドの組織告知は read-batch で黙って除き0件・既読行0（T1M・OM）")
        void ac1_組織スレッドの削除_readBatch() throws Exception {
            List<Long> live = orgFeedsOnLiveThreads(AnnouncementVisibility.MEMBERS_AND_ABOVE);
            List<Long> deleted = orgFeedsOnFormallyDeletedThreads(AnnouncementVisibility.MEMBERS_AND_ABOVE);
            SoftAssertions soft = new SoftAssertions();
            for (String who : List.of("T1M", "OM")) {
                soft.assertThat(readBatch(deleted, who)).as("%s: 削除済みだけを送ると0件", who).isZero();
                for (Long feed : deleted) {
                    soft.assertThat(countRead(feed, who)).as("%s: 削除済み feed=%d の既読行", who, feed).isZero();
                }
                soft.assertThat(readBatch(live, who)).as("前提: %s の生きている告知は既読になる", who).isEqualTo(live.size());
            }
            soft.assertAll();
        }

        @Test
        @DisplayName("R AC-1138-1 組織の read-all は削除済みスレッドの告知に既読を書かない（OM）")
        void ac1_組織スレッドの削除_readAll() throws Exception {
            List<Long> live = orgFeedsOnLiveThreads(AnnouncementVisibility.MEMBERS_AND_ABOVE);
            List<Long> deleted = orgFeedsOnFormallyDeletedThreads(AnnouncementVisibility.MEMBERS_AND_ABOVE);
            int marked = readAll(AnnouncementScopeType.ORGANIZATION, "OM");
            SoftAssertions soft = new SoftAssertions();
            for (Long feed : live) {
                soft.assertThat(countRead(feed, "OM")).as("前提: 生きている feed=%d は既読になる", feed).isEqualTo(1);
            }
            for (Long feed : deleted) {
                soft.assertThat(countRead(feed, "OM")).as("削除済み feed=%d の既読行", feed).isZero();
            }
            soft.assertThat(marked).as("markedCount は生きている告知の件数だけ").isEqualTo(live.size());
            soft.assertAll();
        }

        @Test
        @DisplayName("R AC-1138-2 チームスレッドを deleteThread で消したチーム告知は、チームのダッシュボード・チーム一覧と未読件数・/me・"
                + "プレビュー・Resolver・受信箱・単件の既読・チームの read-all から消える")
        void ac2_チームスレッドの削除() throws Exception {
            Long live = teamFeed(teamThread().getId(), AnnouncementVisibility.MEMBERS_AND_ABOVE);
            Long deletedRead = teamFeed(teamThread().getId(), AnnouncementVisibility.MEMBERS_AND_ABOVE);
            Long deletedAll = teamFeed(teamThread().getId(), AnnouncementVisibility.MEMBERS_AND_ABOVE);
            formalDelete(AnnouncementScopeType.TEAM, sourceOf(deletedRead), "T1A");
            formalDelete(AnnouncementScopeType.TEAM, sourceOf(deletedAll), "T1A");
            List<Long> deleted = List.of(deletedRead, deletedAll);

            SoftAssertions soft = new SoftAssertions();
            assertHiddenOnReadRoutes(soft, List.of(live), deleted, AnnouncementScopeType.TEAM);
            // 書く経路: 単件は T1M、read-all は T1N（互いの既読行が混ざらないように閲覧者を分ける）
            assertSingleReadNotFound(soft, AnnouncementScopeType.TEAM, deletedRead, "T1M");
            int marked = readAll(AnnouncementScopeType.TEAM, "T1N");
            soft.assertThat(countRead(live, "T1N")).as("前提: read-all で生きている告知は既読").isEqualTo(1);
            soft.assertThat(countRead(deletedRead, "T1N") + countRead(deletedAll, "T1N"))
                    .as("チームの read-all は削除済みに既読を書かない").isZero();
            soft.assertThat(marked).as("markedCount").isEqualTo(1);
            soft.assertAll();
        }

        @Test
        @DisplayName("R AC-1138-3 過去に削除済み（deleted_at を SQL で直接立てた既存データ）の組織・チーム告知も同じく消える（マイグレーションなし）")
        void ac3_過去に削除済み() throws Exception {
            List<Long> liveOrg = orgFeedsOnLiveThreads(AnnouncementVisibility.MEMBERS_AND_ABOVE);
            List<Long> pastOrg = new ArrayList<>();
            for (Long feed : orgFeedsOnLiveThreads(AnnouncementVisibility.MEMBERS_AND_ABOVE)) {
                sqlDeleteThread(sourceOf(feed));
                pastOrg.add(feed);
            }
            Long liveTeam = teamFeed(teamThread().getId(), AnnouncementVisibility.MEMBERS_AND_ABOVE);
            Long pastTeam = teamFeed(teamThread().getId(), AnnouncementVisibility.MEMBERS_AND_ABOVE);
            sqlDeleteThread(sourceOf(pastTeam));

            SoftAssertions soft = new SoftAssertions();
            assertHiddenOnReadRoutes(soft, liveOrg, pastOrg, AnnouncementScopeType.ORGANIZATION);
            assertHiddenOnReadRoutes(soft, List.of(liveTeam), List.of(pastTeam), AnnouncementScopeType.TEAM);
            assertSingleReadNotFound(soft, AnnouncementScopeType.ORGANIZATION, pastOrg.get(0), "OM");
            assertSingleReadNotFound(soft, AnnouncementScopeType.TEAM, pastTeam, "T1M");
            soft.assertThat(readBatch(pastOrg.subList(1, pastOrg.size()), "T1M")).as("read-batch（T1M）").isZero();
            readAll(AnnouncementScopeType.ORGANIZATION, "OS");
            readAll(AnnouncementScopeType.TEAM, "T1N");
            soft.assertThat(countRead(pastTeam, "T1N")).as("チームの read-all（T1N）").isZero();
            for (Long feed : pastOrg) {
                soft.assertThat(countRead(feed, "OM") + countRead(feed, "T1M"))
                        .as("過去に削除済み feed=%d の既読行（OM の単件・T1M の read-batch）", feed).isZero();
            }
            soft.assertAll();
        }

        @Test
        @DisplayName("R AC-1138-4 アンケートの専用スレッドを deleteThread で消した告知は、親アンケートが公開済みでも下書きでも消える（組織・チーム）")
        void ac4_アンケートの専用スレッドの削除() throws Exception {
            Long liveOrg = orgFeed(surveyThread(AnnouncementScopeType.ORGANIZATION, SurveyStatus.PUBLISHED),
                    AnnouncementVisibility.MEMBERS_AND_ABOVE, null, null);
            Long liveTeam = teamFeed(surveyThread(AnnouncementScopeType.TEAM, SurveyStatus.PUBLISHED),
                    AnnouncementVisibility.MEMBERS_AND_ABOVE);
            List<Long> deletedOrg = new ArrayList<>();
            List<Long> deletedTeam = new ArrayList<>();
            for (SurveyStatus status : List.of(SurveyStatus.PUBLISHED, SurveyStatus.DRAFT)) {
                Long orgThread = surveyThread(AnnouncementScopeType.ORGANIZATION, status);
                deletedOrg.add(orgFeed(orgThread, AnnouncementVisibility.MEMBERS_AND_ABOVE, null, null));
                formalDelete(AnnouncementScopeType.ORGANIZATION, orgThread, "OA");
                Long teamThread = surveyThread(AnnouncementScopeType.TEAM, status);
                deletedTeam.add(teamFeed(teamThread, AnnouncementVisibility.MEMBERS_AND_ABOVE));
                formalDelete(AnnouncementScopeType.TEAM, teamThread, "T1A");
            }

            SoftAssertions soft = new SoftAssertions();
            assertHiddenOnReadRoutes(soft, List.of(liveOrg), deletedOrg, AnnouncementScopeType.ORGANIZATION);
            assertHiddenOnReadRoutes(soft, List.of(liveTeam), deletedTeam, AnnouncementScopeType.TEAM);
            for (Long feed : deletedOrg) {
                assertSingleReadNotFound(soft, AnnouncementScopeType.ORGANIZATION, feed, "OM");
            }
            for (Long feed : deletedTeam) {
                assertSingleReadNotFound(soft, AnnouncementScopeType.TEAM, feed, "T1M");
            }
            soft.assertAll();
        }

        @Test
        @DisplayName("R AC-1138-5 孤児（スレッドの行が無い BULLETIN_THREAD の告知）も消える（fail-closed）")
        void ac5_孤児() throws Exception {
            List<Long> live = orgFeedsOnLiveThreads(AnnouncementVisibility.MEMBERS_AND_ABOVE);
            Long missingThread = missingThreadId();
            List<Long> orphans = List.of(
                    orgFeed(missingThread, AnnouncementVisibility.MEMBERS_AND_ABOVE, null, null),
                    orgFeed(missingThread + 1, AnnouncementVisibility.MEMBERS_AND_ABOVE, teams(t1), null));
            Long liveTeam = teamFeed(teamThread().getId(), AnnouncementVisibility.MEMBERS_AND_ABOVE);
            Long orphanTeam = teamFeed(missingThread + 2, AnnouncementVisibility.MEMBERS_AND_ABOVE);

            SoftAssertions soft = new SoftAssertions();
            assertHiddenOnReadRoutes(soft, live, orphans, AnnouncementScopeType.ORGANIZATION);
            assertHiddenOnReadRoutes(soft, List.of(liveTeam), List.of(orphanTeam), AnnouncementScopeType.TEAM);
            assertSingleReadNotFound(soft, AnnouncementScopeType.ORGANIZATION, orphans.get(0), "OM");
            assertSingleReadNotFound(soft, AnnouncementScopeType.TEAM, orphanTeam, "T1M");
            soft.assertThat(readBatch(List.of(orphans.get(1)), "T1M")).as("read-batch（T1M）").isZero();
            soft.assertAll();
        }

        @Test
        @DisplayName("G AC-1138-6 陽性対照: 削除していないスレッド（通常・アーカイブ済み・ロック済み）と公開済みアンケートの生きている専用スレッドの告知は"
                + "全経路に出て既読にできる。下書きアンケートの専用スレッドの告知は今と同じく出ない")
        void ac6_陽性対照() throws Exception {
            BulletinThreadEntity archived = orgThread();
            archived.archive();
            BulletinThreadEntity locked = orgThread();
            locked.toggleLock();
            em.flush();
            List<Long> live = new ArrayList<>(orgFeedsOnLiveThreads(AnnouncementVisibility.MEMBERS_AND_ABOVE));
            live.add(orgFeed(archived.getId(), AnnouncementVisibility.MEMBERS_AND_ABOVE, null, null));
            live.add(orgFeed(locked.getId(), AnnouncementVisibility.MEMBERS_AND_ABOVE, teams(t1), null));
            live.add(orgFeed(surveyThread(AnnouncementScopeType.ORGANIZATION, SurveyStatus.PUBLISHED),
                    AnnouncementVisibility.MEMBERS_AND_ABOVE, null, null));
            live.add(orgFeed(surveyThread(AnnouncementScopeType.ORGANIZATION, SurveyStatus.CLOSED),
                    AnnouncementVisibility.MEMBERS_AND_ABOVE, null, null));
            Long draft = orgFeed(surveyThread(AnnouncementScopeType.ORGANIZATION, SurveyStatus.DRAFT),
                    AnnouncementVisibility.MEMBERS_AND_ABOVE, null, null);

            SoftAssertions soft = new SoftAssertions();
            // 下書きのプレビューは、掲示板の画面なら読める作成者 OA にも不在と同じ 404（告知の公開条件は全経路で同じ）
            assertHiddenOnReadRoutes(soft, live, List.of(draft), AnnouncementScopeType.ORGANIZATION,
                    List.of("T1M", "OM", "OA"));
            // 公開済み・締切済みの親を持つ専用スレッドのプレビューは開ける（live の末尾2件）
            for (Long feed : live.subList(live.size() - 2, live.size())) {
                soft.assertThat(preview(AnnouncementScopeType.ORGANIZATION, feed, "OM").status())
                        .as("OM の専用スレッドのプレビュー feed=%d", feed).isEqualTo(200);
            }
            for (Long feed : live) {
                soft.assertThat(singleRead(AnnouncementScopeType.ORGANIZATION, feed, "OM").status())
                        .as("OM の単件の既読 feed=%d", feed).isEqualTo(200);
            }
            soft.assertThat(readBatch(live, "T1M")).as("T1M の read-batch").isEqualTo(live.size());
            assertSingleReadNotFound(soft, AnnouncementScopeType.ORGANIZATION, draft, "OM");
            soft.assertAll();
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-1138-7 主体の網羅（R）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("AC-1138-7 主体の網羅")
    class Principals {

        @Test
        @DisplayName("R AC-1138-7 削除済みスレッドの PUBLIC 組織告知は、組織 ADMIN（作者）・SYSTEM_ADMIN のみ・非所属・GUEST・SUPPORTER・"
                + "宛先チームの MEMBER・組織の MEMBER の誰にも、一覧に出ず、プレビュー・単件の既読は不在の ID と同一応答。"
                + "ADMIN のピン留め・削除の入口も不在と同一")
        void ac7_主体の網羅() throws Exception {
            Long live = orgFeed(orgThread().getId(), AnnouncementVisibility.PUBLIC, null, null);
            Long deleted = orgFeed(orgThread().getId(), AnnouncementVisibility.PUBLIC, null, null);
            formalDelete(AnnouncementScopeType.ORGANIZATION, sourceOf(deleted), "OA");
            long missing = missingFeedId();

            SoftAssertions soft = new SoftAssertions();
            for (String who : List.of("OA", "SA", "OUT", "G1", "S1", "OS", "T1M", "OM")) {
                List<Long> listed = orgList(who).ids();
                soft.assertThat(listed).as("%s の組織一覧に削除済みが無い", who).doesNotContain(deleted);
                soft.assertThat(preview(AnnouncementScopeType.ORGANIZATION, deleted, who))
                        .as("%s のプレビューは不在の ID と同一", who)
                        .isEqualTo(preview(AnnouncementScopeType.ORGANIZATION, missing, who));
                soft.assertThat(singleRead(AnnouncementScopeType.ORGANIZATION, deleted, who))
                        .as("%s の単件の既読は不在の ID と同一", who)
                        .isEqualTo(singleRead(AnnouncementScopeType.ORGANIZATION, missing, who));
                soft.assertThat(countRead(deleted, who)).as("%s の既読行", who).isZero();
                System.out.println("AC-1138-7 RECORD " + who + " 生きている PUBLIC 告知の一覧掲載=" + listed.contains(live));
            }
            soft.assertThat(pin(AnnouncementScopeType.ORGANIZATION, deleted, "OA"))
                    .as("OA のピン留めは不在と同一").isEqualTo(pin(AnnouncementScopeType.ORGANIZATION, missing, "OA"));
            soft.assertThat(deleteFeed(AnnouncementScopeType.ORGANIZATION, deleted, "OA"))
                    .as("OA の告知の削除は不在と同一").isEqualTo(deleteFeed(AnnouncementScopeType.ORGANIZATION, missing, "OA"));
            soft.assertAll();
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-1138-8・8b ピン留めの上限（組織・チームの HTTP 入口。assertPinnable と togglePin の両方を通る）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("AC-1138-8・8b ピン留めの上限（有効なピンの件数）")
    class Pin {

        @ParameterizedTest(name = "{0}")
        @EnumSource(value = AnnouncementScopeType.class, names = {"ORGANIZATION", "TEAM"})
        @DisplayName("G AC-1138-8 (1) 有効なピン5件で6件目は今と同じく 409 ANNOUNCE_004")
        void ac8_有効5件で6件目は409(AnnouncementScopeType scope) throws Exception {
            for (int i = 0; i < 5; i++) {
                assertThat(pin(scope, liveFeed(scope), admin(scope)).status()).as("%d 件目", i + 1).isEqualTo(200);
            }
            Response sixth = pin(scope, liveFeed(scope), admin(scope));
            assertThat(sixth.status()).isEqualTo(409);
            assertThat(sixth.code()).isEqualTo("ANNOUNCE_004");
        }

        @ParameterizedTest(name = "{0}")
        @EnumSource(value = AnnouncementScopeType.class, names = {"ORGANIZATION", "TEAM"})
        @DisplayName("R AC-1138-8 (2)(3) ピン留め中の告知の元スレッドを消すと1件補充でき（ピン行6・有効5）、削除と補充を3回繰り返しても毎回1件だけ"
                + "補充でき（ピン行8・有効5）、有効5件の状態で次は 409")
        void ac8_削除と補充を3回繰り返す(AnnouncementScopeType scope) throws Exception {
            List<Long> pinned = new ArrayList<>();
            for (int i = 0; i < 5; i++) {
                Long feed = liveFeed(scope);
                assertThat(pin(scope, feed, admin(scope)).status()).isEqualTo(200);
                pinned.add(feed);
            }
            for (int round = 1; round <= 3; round++) {
                formalDelete(scope, sourceOf(pinned.remove(0)), admin(scope));
                Long refill = liveFeed(scope);
                Response r = pin(scope, refill, admin(scope));
                assertThat(r.status()).as("%d 回目: 元を消した分の1件を補充できる（今は旧集計が削除済みを数えて %s）", round, r)
                        .isEqualTo(200);
                pinned.add(refill);
                assertThat(pinnedRows(scope)).as("%d 回目: DB のピン行", round).isEqualTo(5 + round);
                Response over = pin(scope, liveFeed(scope), admin(scope));
                assertThat(over.status()).as("%d 回目: 有効5件なので次は 409", round).isEqualTo(409);
                assertThat(over.code()).isEqualTo("ANNOUNCE_004");
            }
            assertThat(pinnedRows(scope)).as("最終: DB のピン行8・有効5").isEqualTo(8);
        }

        @ParameterizedTest(name = "{0}")
        @EnumSource(value = AnnouncementScopeType.class, names = {"ORGANIZATION", "TEAM"})
        @DisplayName("G AC-1138-8 (4) 期限切れのピンは今と同じく数える（有効4件＋期限切れ1件で次は 409）")
        void ac8_期限切れのピンは今と同じく数える(AnnouncementScopeType scope) throws Exception {
            for (int i = 0; i < 4; i++) {
                assertThat(pin(scope, liveFeed(scope), admin(scope)).status()).isEqualTo(200);
            }
            Long expiring = liveFeed(scope);
            assertThat(pin(scope, expiring, admin(scope)).status()).isEqualTo(200);
            markExpired(expiring);
            Response next = pin(scope, liveFeed(scope), admin(scope));
            assertThat(next.status()).isEqualTo(409);
            assertThat(next.code()).isEqualTo("ANNOUNCE_004");
        }

        @ParameterizedTest(name = "{0}")
        @EnumSource(value = AnnouncementScopeType.class, names = {"ORGANIZATION", "TEAM"})
        @DisplayName("R AC-1138-8b ピン留め中のアンケート専用スレッドの親を下書きに戻すと1件補充でき、親を再公開すると有効6件になり、"
                + "新しいピン留めは 409・ピンを外すのは 200")
        void ac8b_再公開に至る前の補充(AnnouncementScopeType scope) throws Exception {
            Long surveyThread = surveyThread(scope, SurveyStatus.PUBLISHED);
            Long surveyFeed = scope == AnnouncementScopeType.TEAM
                    ? teamFeed(surveyThread, AnnouncementVisibility.MEMBERS_AND_ABOVE)
                    : orgFeed(surveyThread, AnnouncementVisibility.MEMBERS_AND_ABOVE, null, null);
            assertThat(pin(scope, surveyFeed, admin(scope)).status()).isEqualTo(200);
            List<Long> pinned = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                Long feed = liveFeed(scope);
                assertThat(pin(scope, feed, admin(scope)).status()).isEqualTo(200);
                pinned.add(feed);
            }
            setSurveyStatusOfThread(surveyThread, SurveyStatus.DRAFT);
            Long refill = liveFeed(scope);
            Response r = pin(scope, refill, admin(scope));
            assertThat(r.status()).as("親が下書きの専用スレッドのピンは有効でないので補充できる（今は %s）", r).isEqualTo(200);

            setSurveyStatusOfThread(surveyThread, SurveyStatus.PUBLISHED);
            Response over = pin(scope, liveFeed(scope), admin(scope));
            assertThat(over.status()).as("再公開で有効6件: 新しいピン留めは 409").isEqualTo(409);
            assertThat(over.code()).isEqualTo("ANNOUNCE_004");
            assertThat(pin(scope, pinned.get(0), admin(scope)).status()).as("有効6件でもピンを外すのは 200").isEqualTo(200);
        }

        @ParameterizedTest(name = "{0}")
        @EnumSource(value = AnnouncementScopeType.class, names = {"ORGANIZATION", "TEAM"})
        @DisplayName("G AC-1138-8b 有効なピンが6件の状態（上限を超えた既存の行）から、新しいピン留めは 409・ピンを外すのは 200（既存の行を外さない）")
        void ac8b_有効6件から追加は409_解除は200(AnnouncementScopeType scope) throws Exception {
            List<Long> pinned = new ArrayList<>();
            for (int i = 0; i < 6; i++) {
                Long feed = liveFeed(scope);
                pinBySql(feed);
                pinned.add(feed);
            }
            Response over = pin(scope, liveFeed(scope), admin(scope));
            assertThat(over.status()).isEqualTo(409);
            assertThat(over.code()).isEqualTo("ANNOUNCE_004");
            assertThat(pin(scope, pinned.get(0), admin(scope)).status()).isEqualTo(200);
            assertThat(pinnedRows(scope)).as("外した1件だけ減る").isEqualTo(5);
        }

        private Long liveFeed(AnnouncementScopeType scope) {
            return scope == AnnouncementScopeType.TEAM
                    ? teamFeed(teamThread().getId(), AnnouncementVisibility.MEMBERS_AND_ABOVE)
                    : orgFeed(orgThread().getId(), AnnouncementVisibility.MEMBERS_AND_ABOVE, null, null);
        }

        private String admin(AnnouncementScopeType scope) {
            return scope == AnnouncementScopeType.TEAM ? "T1A" : "OA";
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-1138-9・10 read-all と一覧の一致・既存の既読行
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("AC-1138-9・10 read-all")
    class ReadAll {

        @Test
        @DisplayName("R AC-1138-10 処理開始時のチーム一覧のうち未読だったもの ＝ read-all が新しく書いた既読行の告知 ID"
                + "（生存の未読・生存の既読済み・削除済みの未読・削除済みの既読済みを混ぜる）")
        void ac10_一覧の未読とreadAllが書いた行が一致() throws Exception {
            Long liveUnread = teamFeed(teamThread().getId(), AnnouncementVisibility.MEMBERS_AND_ABOVE);
            Long liveRead = teamFeed(teamThread().getId(), AnnouncementVisibility.MEMBERS_AND_ABOVE);
            Long deletedUnread = teamFeed(teamThread().getId(), AnnouncementVisibility.MEMBERS_AND_ABOVE);
            Long deletedRead = teamFeed(teamThread().getId(), AnnouncementVisibility.MEMBERS_AND_ABOVE);
            assertThat(singleRead(AnnouncementScopeType.TEAM, liveRead, "T1M").status()).isEqualTo(200);
            assertThat(singleRead(AnnouncementScopeType.TEAM, deletedRead, "T1M").status())
                    .as("削除前に既読にする").isEqualTo(200);
            formalDelete(AnnouncementScopeType.TEAM, sourceOf(deletedUnread), "T1A");
            formalDelete(AnnouncementScopeType.TEAM, sourceOf(deletedRead), "T1A");

            TeamList before = teamList("T1M");
            Set<Long> unreadInList = before.items().entrySet().stream().filter(e -> !e.getValue())
                    .map(Map.Entry::getKey).collect(Collectors.toSet());
            Set<Long> rowsBefore = new HashSet<>(readFeedIds("T1M"));
            readAll(AnnouncementScopeType.TEAM, "T1M");
            Set<Long> written = new HashSet<>(readFeedIds("T1M"));
            written.removeAll(rowsBefore);

            SoftAssertions soft = new SoftAssertions();
            soft.assertThat(before.items().keySet()).as("処理開始時の一覧（前提: 生存2件は出る）").contains(liveUnread, liveRead);
            soft.assertThat(before.items().keySet()).as("処理開始時の一覧に削除済みは出ない")
                    .doesNotContain(deletedUnread, deletedRead);
            soft.assertThat(written).as("read-all が新しく書いた既読行 ＝ 一覧の未読").isEqualTo(unreadInList);
            soft.assertThat(written).as("新しく書いたのは生存の未読だけ").containsExactly(liveUnread);
            soft.assertThat(countRead(liveRead, "T1M")).as("生存の既読済みの行は残る").isEqualTo(1);
            soft.assertThat(countRead(deletedRead, "T1M")).as("削除済みの既読済みの行は残る（消さない）").isEqualTo(1);
            soft.assertAll();
        }

        @Test
        @DisplayName("G AC-1138-9 削除前に書いた既読行は消えず、read-all を再び送っても既読行は増えず消えない。告知の行も物理削除しない")
        void ac9_既存の既読行は残り再送で増えない() throws Exception {
            Long liveUnread = teamFeed(teamThread().getId(), AnnouncementVisibility.MEMBERS_AND_ABOVE);
            Long deletedRead = teamFeed(teamThread().getId(), AnnouncementVisibility.MEMBERS_AND_ABOVE);
            assertThat(singleRead(AnnouncementScopeType.TEAM, deletedRead, "T1M").status()).isEqualTo(200);
            formalDelete(AnnouncementScopeType.TEAM, sourceOf(deletedRead), "T1A");

            readAll(AnnouncementScopeType.TEAM, "T1M");
            List<Long> afterFirst = readFeedIds("T1M");
            int second = readAll(AnnouncementScopeType.TEAM, "T1M");
            List<Long> afterSecond = readFeedIds("T1M");

            assertThat(afterFirst).as("1回目の後").contains(liveUnread, deletedRead);
            assertThat(second).as("2回目の markedCount").isZero();
            assertThat(afterSecond).as("2回目で増えも消えもしない").containsExactlyInAnyOrderElementsOf(afterFirst);
            assertThat(feedRowExists(deletedRead)).as("告知の行は残る").isTrue();
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-1138-10 Guard（AnnouncementSourcePublicationGuard）の表: 単件 isPublished と一括 retainPublished で同じ行
    // ═════════════════════════════════════════════════════════════════════

    /** Guard の表の行。期待は S3-C の定義（生存スレッドが存在し、専用スレッドなら親が公開済み）。 */
    enum GuardRow {
        /** G: 通常の生存スレッド → 公開。 */
        LIVE_PLAIN(true),
        /** G: 公開済みの親を持つ生存の専用スレッド → 公開。 */
        LIVE_SURVEY_PUBLISHED_PARENT(true),
        /** G: 下書きの親を持つ生存の専用スレッド → 非公開（ALIC-1）。 */
        LIVE_SURVEY_DRAFT_PARENT(false),
        /** R: deleteThread で消した通常スレッド → 非公開（今は公開扱い）。 */
        DELETED_PLAIN(false),
        /** R: deleteThread で消した、公開済みの親を持つ専用スレッド → 非公開（今は公開扱い）。 */
        DELETED_SURVEY_PUBLISHED_PARENT(false),
        /** R: deleteThread で消した、下書きの親を持つ専用スレッド → 非公開（今は親が見えず公開扱い）。 */
        DELETED_SURVEY_DRAFT_PARENT(false),
        /** R: スレッド行が無い（孤児）→ 非公開（今は公開扱い）。 */
        ORPHAN(false),
        /** R: スレッド ID が null → 非公開（今は公開扱い。既存の試験はソース種別の null だけを見ている）。 */
        NULL_THREAD_ID(false),
        /** G: ソース種別が null → 非公開（既存 nullTypeIsNotPublished と同じ）。 */
        NULL_TYPE(false);

        final boolean published;

        GuardRow(boolean published) {
            this.published = published;
        }
    }

    record GuardItem(GuardRow row, AnnouncementSourceType type, Long sourceId) { }

    @Nested
    @DisplayName("AC-1138-10 Guard の表（実 DB）")
    class GuardTable {

        @ParameterizedTest(name = "{0}")
        @EnumSource(GuardRow.class)
        @DisplayName("単件 isPublished と一括 retainPublished が同じ行で同じ結果（R: 削除済み・孤児・スレッド ID null／G: それ以外）")
        void 単件と一括が同じ(GuardRow row) {
            GuardItem item = guardItem(row);
            boolean single = publicationGuard.isPublished(item.type(), item.sourceId());
            List<GuardItem> batch = publicationGuard.retainPublished(List.of(item), GuardItem::type, GuardItem::sourceId);
            SoftAssertions soft = new SoftAssertions();
            soft.assertThat(single).as("%s 単件", row).isEqualTo(row.published);
            soft.assertThat(!batch.isEmpty()).as("%s 一括", row).isEqualTo(row.published);
            soft.assertAll();
        }

        @Test
        @DisplayName("R 一括: 全行を1回で渡すと公開の行だけが順序どおり残る")
        void 一括_全行を1回で() {
            List<GuardItem> items = new ArrayList<>();
            for (GuardRow row : GuardRow.values()) {
                items.add(guardItem(row));
            }
            List<GuardRow> kept = publicationGuard.retainPublished(items, GuardItem::type, GuardItem::sourceId).stream()
                    .map(GuardItem::row).toList();
            assertThat(kept).containsExactly(GuardRow.LIVE_PLAIN, GuardRow.LIVE_SURVEY_PUBLISHED_PARENT);
        }

        private GuardItem guardItem(GuardRow row) {
            AnnouncementSourceType bt = AnnouncementSourceType.BULLETIN_THREAD;
            return switch (row) {
                case LIVE_PLAIN -> new GuardItem(row, bt, orgThread().getId());
                case LIVE_SURVEY_PUBLISHED_PARENT ->
                        new GuardItem(row, bt, surveyThread(AnnouncementScopeType.ORGANIZATION, SurveyStatus.PUBLISHED));
                case LIVE_SURVEY_DRAFT_PARENT ->
                        new GuardItem(row, bt, surveyThread(AnnouncementScopeType.ORGANIZATION, SurveyStatus.DRAFT));
                case DELETED_PLAIN -> {
                    Long id = orgThread().getId();
                    formalDelete(AnnouncementScopeType.ORGANIZATION, id, "OA");
                    yield new GuardItem(row, bt, id);
                }
                case DELETED_SURVEY_PUBLISHED_PARENT -> {
                    Long id = surveyThread(AnnouncementScopeType.ORGANIZATION, SurveyStatus.PUBLISHED);
                    formalDelete(AnnouncementScopeType.ORGANIZATION, id, "OA");
                    yield new GuardItem(row, bt, id);
                }
                case DELETED_SURVEY_DRAFT_PARENT -> {
                    Long id = surveyThread(AnnouncementScopeType.ORGANIZATION, SurveyStatus.DRAFT);
                    formalDelete(AnnouncementScopeType.ORGANIZATION, id, "OA");
                    yield new GuardItem(row, bt, id);
                }
                case ORPHAN -> new GuardItem(row, bt, missingThreadId());
                case NULL_THREAD_ID -> new GuardItem(row, bt, null);
                case NULL_TYPE -> new GuardItem(row, null, orgThread().getId());
            };
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-1138-11 性能: 掲示板の元の照会は件数に比例しない
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("AC-1138-11 SQL 本数")
    class QueryCount {

        @Test
        @DisplayName("G AC-1138-11 Guard の一括判定: 掲示板の告知1件と20件で bulletin_threads への SQL 本数が同じ")
        void guardの一括判定は件数に比例しない() {
            countGuardBulletinSql(1);
            int one = countGuardBulletinSql(1);
            int twenty = countGuardBulletinSql(20);
            assertThat(twenty).as("1件: %d 本 / 20件: %d 本", one, twenty).isEqualTo(one);
        }

        @Test
        @DisplayName("G AC-1138-11 read-batch: 掲示板の組織告知1件と20件で SQL 本数（全体・bulletin_threads）が同じ")
        void readBatchは件数に比例しない() throws Exception {
            readBatch(List.of(orgFeed(orgThread().getId(), AnnouncementVisibility.MEMBERS_AND_ABOVE, null, null)), "OS");
            int[] one = countReadBatch(1);
            int[] twenty = countReadBatch(20);
            assertThat(twenty[0]).as("全体 1件: %d 本 / 20件: %d 本", one[0], twenty[0]).isEqualTo(one[0]);
            assertThat(twenty[1]).as("bulletin_threads 1件: %d 本 / 20件: %d 本", one[1], twenty[1]).isEqualTo(one[1]);
        }

        @Test
        @DisplayName("G AC-1138-11 受信箱の一覧取得: 同じスコープで掲示板の告知が1件と20件で SQL 本数（全体・bulletin_threads）が同じ")
        void 受信箱の一覧取得は件数に比例しない() {
            orgFeed(orgThread().getId(), AnnouncementVisibility.MEMBERS_AND_ABOVE, null, null);
            countInboxFetch("OM", 1);
            int[] one = countInboxFetch("OM", 1);
            for (int i = 0; i < 19; i++) {
                orgFeed(orgThread().getId(), AnnouncementVisibility.MEMBERS_AND_ABOVE, null, null);
            }
            int[] twenty = countInboxFetch("OM", 20);
            assertThat(twenty[0]).as("全体 1件: %d 本 / 20件: %d 本", one[0], twenty[0]).isEqualTo(one[0]);
            assertThat(twenty[1]).as("bulletin_threads 1件: %d 本 / 20件: %d 本", one[1], twenty[1]).isEqualTo(one[1]);
        }

        @Test
        @DisplayName("G AC-1138-11 受信箱の一覧取得（T1M・チーム所属のスコープ）: 掲示板のチーム告知が1件と20件で SQL 本数（全体・bulletin_threads）が同じ")
        void 受信箱の一覧取得はチーム所属でも件数に比例しない() {
            teamFeed(teamThread().getId(), AnnouncementVisibility.MEMBERS_AND_ABOVE);
            countInboxFetch("T1M", 1);
            int[] one = countInboxFetch("T1M", 1);
            for (int i = 0; i < 19; i++) {
                teamFeed(teamThread().getId(), AnnouncementVisibility.MEMBERS_AND_ABOVE);
            }
            int[] twenty = countInboxFetch("T1M", 20);
            assertThat(twenty[0]).as("全体 1件: %d 本 / 20件: %d 本", one[0], twenty[0]).isEqualTo(one[0]);
            assertThat(twenty[1]).as("bulletin_threads 1件: %d 本 / 20件: %d 本", one[1], twenty[1]).isEqualTo(one[1]);
        }

        /** 指定の閲覧者の受信箱を1回取得し、{全体, bulletin_threads} の本数を返す。 */
        private int[] countInboxFetch(String who, int expected) {
            flushAndClear();
            SqlIntentCounter.reset();
            // 2 段読み（CMP-270101-0901）: 判定用の行と、表示する中身の両方の本数を数える。
            List<Long> ids = inboxAdapter.fetchRows(people.get(who), 50).rows().stream()
                    .map(InboxItemRow::sourceId).toList();
            int size = inboxAdapter.fetchContents(people.get(who), ids).size();
            int total = SqlIntentCounter.totalCount();
            int bulletin = SqlIntentCounter.intentCount("bulletin_threads");
            assertThat(size).as("前提: 告知が全件受信箱に出る").isEqualTo(expected);
            return new int[] {total, bulletin};
        }

        private int countGuardBulletinSql(int n) {
            List<GuardItem> items = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                items.add(new GuardItem(GuardRow.LIVE_PLAIN, AnnouncementSourceType.BULLETIN_THREAD, orgThread().getId()));
            }
            flushAndClear();
            SqlIntentCounter.reset();
            List<GuardItem> kept = publicationGuard.retainPublished(items, GuardItem::type, GuardItem::sourceId);
            int count = SqlIntentCounter.intentCount("bulletin_threads");
            assertThat(kept).as("前提: 生存スレッドは全件残る").hasSize(n);
            return count;
        }

        /** 新しい閲覧者（T1 の MEMBER）で n 件の read-batch を1回送り、{全体, bulletin_threads} の本数を返す。 */
        private int[] countReadBatch(int n) throws Exception {
            String who = "T1-" + n;
            people.put(who, teamPerson("rb" + n, RoleKind.MEMBER));
            List<Long> feeds = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                feeds.add(orgFeed(orgThread().getId(), AnnouncementVisibility.MEMBERS_AND_ABOVE, null, null));
            }
            flushAndClear();
            SqlIntentCounter.reset();
            int marked = readBatch(feeds, who);
            int total = SqlIntentCounter.totalCount();
            int bulletin = SqlIntentCounter.intentCount("bulletin_threads");
            assertThat(marked).as("前提: 全件既読になる").isEqualTo(n);
            return new int[] {total, bulletin};
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 観測の共通部
    // ═════════════════════════════════════════════════════════════════════

    /**
     * 読む経路（ダッシュボード・一覧と未読件数・/me・プレビュー・F00 Resolver・受信箱）で、{@code live} が見えて
     * {@code hidden} が見えないことを soft に主張する。
     */
    private void assertHiddenOnReadRoutes(SoftAssertions soft, List<Long> live, List<Long> hidden,
                                          AnnouncementScopeType scope) throws Exception {
        assertHiddenOnReadRoutes(soft, live, hidden, scope, scope == AnnouncementScopeType.TEAM
                ? List.of("T1M", "T1A") : List.of("T1M", "OM", "OA"));
    }

    private void assertHiddenOnReadRoutes(SoftAssertions soft, List<Long> live, List<Long> hidden,
                                          AnnouncementScopeType scope, List<String> previewViewers) throws Exception {
        boolean team = scope == AnnouncementScopeType.TEAM;
        String tag = team ? "[チーム告知]" : "[組織告知]";
        // ダッシュボード: チーム（T1M）。組織告知は組織のダッシュボード（OM）も
        List<Long> teamDash = teamDashboardIds("T1M");
        // ダッシュボードは新しい順に最大5件（チームのダッシュボードは組織告知とチーム告知が同じ枠）。消した告知は生きている告知より
        // 後に作るので、漏れていれば上位に出る。前提は「この試験の告知が枠に載っている（空振りでない）」に留める（漏れた告知が枠を
        // 埋めて生きている告知を押し出すのは欠陥の症状なので、前提を欠陥に依存させない）
        soft.assertThat(teamDash).as("%s 前提: T1 のダッシュボードにこの試験の告知が載る", tag)
                .containsAnyElementsOf(concat(live, hidden));
        soft.assertThat(teamDash).as("%s T1 のダッシュボード（T1M）", tag).doesNotContainAnyElementsOf(hidden);
        if (!team) {
            List<Long> orgDash = orgDashboardIds("OM");
            soft.assertThat(orgDash).as("%s 前提: 組織のダッシュボードにこの試験の告知が載る", tag)
                    .containsAnyElementsOf(concat(live, hidden));
            soft.assertThat(orgDash).as("%s 組織のダッシュボード（OM）", tag).doesNotContainAnyElementsOf(hidden);
        }
        // 一覧・未読件数（組織一覧は直属の役割で読む。組織の直属なしの T1M には MEMBERS 告知が出ないので OM だけで見る）
        List<String> listViewers = team ? List.of("T1M") : List.of("OM");
        for (String who : listViewers) {
            FeedList list = team ? teamListAsFeedList(who) : orgList(who);
            soft.assertThat(list.ids()).as("%s 前提: %s の一覧に生きている告知が出る", tag, who).containsAll(live);
            soft.assertThat(list.ids()).as("%s %s の一覧", tag, who).doesNotContainAnyElementsOf(hidden);
            soft.assertThat(list.unreadCount()).as("%s %s の未読件数は生きている告知の件数だけ", tag, who)
                    .isEqualTo(live.size());
        }
        // 個人横断フィード（/me）
        String meViewer = team ? "T1M" : "OM";
        List<Long> me = meIds(meViewer);
        soft.assertThat(me).as("%s 前提: %s の /me に生きている告知が出る", tag, meViewer).containsAll(live);
        soft.assertThat(me).as("%s %s の /me", tag, meViewer).doesNotContainAnyElementsOf(hidden);
        // プレビュー
        for (String who : previewViewers) {
            soft.assertThat(preview(scope, live.get(0), who).status())
                    .as("%s 前提: %s のプレビューは生きている告知で 200", tag, who).isEqualTo(200);
            for (Long feed : hidden) {
                Response p = preview(scope, feed, who);
                soft.assertThat(p.status() + " " + p.code()).as("%s %s のプレビュー feed=%d", tag, who, feed)
                        .isEqualTo("404 ANNOUNCE_001");
            }
        }
        // F00 Resolver・受信箱
        Long viewer = people.get(meViewer);
        flushAndClear();
        soft.assertThat(visibilityResolver.filterAccessible(concat(live, hidden), viewer))
                .as("%s F00 Resolver の一括判定（%s）", tag, meViewer).containsExactlyInAnyOrderElementsOf(live);
        for (Long feed : hidden) {
            soft.assertThat(visibilityResolver.canView(feed, viewer)).as("%s F00 Resolver の単件 feed=%d", tag, feed)
                    .isFalse();
            soft.assertThat(inboxAdapter.isVisibleTo(viewer, feed)).as("%s 受信箱 feed=%d", tag, feed).isFalse();
        }
        soft.assertThat(inboxAdapter.isVisibleTo(viewer, live.get(0))).as("%s 前提: 受信箱で生きている告知は可視", tag).isTrue();
        soft.assertThat(inboxAdapter.fetchRows(viewer, 1000).rows()).extracting(InboxItemRow::sourceId)
                .as("%s 受信箱の一覧（判定用の行）", tag).contains(live.get(0)).doesNotContainAnyElementsOf(hidden);
        soft.assertThat(inboxAdapter.fetchContents(viewer, concat(live, hidden)).keySet())
                .as("%s 受信箱の一覧（中身）", tag).contains(live.get(0)).doesNotContainAnyElementsOf(hidden);
    }

    private void assertSingleReadNotFound(SoftAssertions soft, AnnouncementScopeType scope, Long feed, String who)
            throws Exception {
        Response r = singleRead(scope, feed, who);
        soft.assertThat(r.status() + " " + r.code()).as("%s の単件の既読 feed=%d", who, feed).isEqualTo("404 ANNOUNCE_001");
        soft.assertThat(countRead(feed, who)).as("%s の既読行 feed=%d", who, feed).isZero();
    }

    record Response(int status, String code, String message) {
        @Override
        public String toString() {
            return status + " " + code;
        }
    }

    record FeedList(List<Long> ids, long unreadCount) { }

    /** チーム一覧: 告知 ID → isRead（並び順のまま）。 */
    record TeamList(Map<Long, Boolean> items, long unreadCount) { }

    private FeedList orgList(String who) throws Exception {
        JsonNode root = okJson(who, get("/api/v1/organizations/{o}/announcements", orgX).param("limit", "50"));
        List<Long> ids = new ArrayList<>();
        root.path("data").forEach(n -> ids.add(n.path("id").asLong()));
        return new FeedList(ids, root.path("meta").path("unreadCount").asLong());
    }

    private TeamList teamList(String who) throws Exception {
        JsonNode root = okJson(who, get("/api/v1/teams/{t}/announcements", t1).param("limit", "50"));
        Map<Long, Boolean> items = new LinkedHashMap<>();
        root.path("data").forEach(n -> items.put(n.path("id").asLong(), n.path("isRead").asBoolean()));
        return new TeamList(items, root.path("meta").path("unreadCount").asLong());
    }

    private FeedList teamListAsFeedList(String who) throws Exception {
        TeamList list = teamList(who);
        return new FeedList(new ArrayList<>(list.items().keySet()), list.unreadCount());
    }

    private List<Long> meIds(String who) throws Exception {
        JsonNode root = okJson(who, get("/api/v1/announcements/me").param("limit", "50").param("include_read", "true"));
        List<Long> ids = new ArrayList<>();
        root.path("data").forEach(n -> ids.add(n.path("id").asLong()));
        return ids;
    }

    private List<Long> teamDashboardIds(String who) {
        flushAndClear();
        List<Map<String, Object>> notices = dashboardService.getTeamDashboard(people.get(who), t1, "WEEK").getTeamNotices();
        assertThat(notices).as("T1 のお知らせウィジェットが見えている").isNotNull();
        return notices.stream().map(n -> ((Number) n.get("id")).longValue()).toList();
    }

    private List<Long> orgDashboardIds(String who) {
        flushAndClear();
        List<Map<String, Object>> notices = dashboardService.getOrgDashboard(people.get(who), orgX, "WEEK").getOrgNotices();
        assertThat(notices).as("組織のお知らせウィジェットが見えている").isNotNull();
        return notices.stream().map(n -> ((Number) n.get("id")).longValue()).toList();
    }

    private Response preview(AnnouncementScopeType scope, Long feedId, String who) throws Exception {
        return perform(who, get(scopePath(scope) + "/" + feedId + "/preview"));
    }

    private Response singleRead(AnnouncementScopeType scope, Long feedId, String who) throws Exception {
        return perform(who, post(scopePath(scope) + "/" + feedId + "/read"));
    }

    private Response pin(AnnouncementScopeType scope, Long feedId, String who) throws Exception {
        return perform(who, patch(scopePath(scope) + "/" + feedId + "/pin")
                .contentType(MediaType.APPLICATION_JSON).content("{\"pinned\":true}"));
    }

    private Response deleteFeed(AnnouncementScopeType scope, Long feedId, String who) throws Exception {
        return perform(who, delete(scopePath(scope) + "/" + feedId));
    }

    private int readBatch(List<Long> feedIds, String who) throws Exception {
        String ids = feedIds.stream().map(String::valueOf).collect(Collectors.joining(","));
        JsonNode root = okJson(who, post(scopePath(AnnouncementScopeType.ORGANIZATION) + "/read-batch")
                .contentType(MediaType.APPLICATION_JSON).content("{\"feedIds\":[" + ids + "]}"));
        return root.path("data").path("markedCount").asInt();
    }

    private int readAll(AnnouncementScopeType scope, String who) throws Exception {
        return okJson(who, post(scopePath(scope) + "/read-all")).path("data").path("markedCount").asInt();
    }

    private String scopePath(AnnouncementScopeType scope) {
        return scope == AnnouncementScopeType.TEAM ? "/api/v1/teams/" + t1 + "/announcements"
                : "/api/v1/organizations/" + orgX + "/announcements";
    }

    private JsonNode okJson(String who, MockHttpServletRequestBuilder request) throws Exception {
        MvcResult result = raw(who, request);
        String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(result.getResponse().getStatus()).as("%s %s: %s", who, result.getRequest().getRequestURI(), body)
                .isEqualTo(200);
        return objectMapper.readTree(body);
    }

    private Response perform(String who, MockHttpServletRequestBuilder request) throws Exception {
        MvcResult result = raw(who, request);
        String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        JsonNode error = body.isBlank() ? objectMapper.createObjectNode() : objectMapper.readTree(body).path("error");
        return new Response(result.getResponse().getStatus(), error.path("code").asText(null),
                error.path("message").asText(null));
    }

    private MvcResult raw(String who, MockHttpServletRequestBuilder request) throws Exception {
        flushAndClear();
        MvcResult result = mockMvc.perform(request.with(user(people.get(who).toString())).header("Accept-Language", "ja"))
                .andReturn();
        em.flush();
        return result;
    }

    // ═════════════════════════════════════════════════════════════════════
    // フィクスチャ
    // ═════════════════════════════════════════════════════════════════════

    /** 生きている組織スレッドの組織告知を、全チーム・[t1]・東グループ宛ての3件作る。 */
    private List<Long> orgFeedsOnLiveThreads(String visibility) {
        return List.of(orgFeed(orgThread().getId(), visibility, null, null),
                orgFeed(orgThread().getId(), visibility, teams(t1), null),
                orgFeed(orgThread().getId(), visibility, null, groups(east)));
    }

    /** 組織スレッドの組織告知（全チーム・[t1]・東グループ宛て）を作り、元スレッドを作者 OA が deleteThread で消す。 */
    private List<Long> orgFeedsOnFormallyDeletedThreads(String visibility) {
        List<Long> feeds = orgFeedsOnLiveThreads(visibility);
        for (Long feed : feeds) {
            formalDelete(AnnouncementScopeType.ORGANIZATION, sourceOf(feed), "OA");
        }
        return feeds;
    }

    /**
     * 正規の削除操作: 掲示板の削除 API {@code DELETE /api/v1/{teams|organizations}/{id}/bulletin/threads/{threadId}}
     * （{@link BulletinThreadService#deleteThread} に委ねる）を作者・管理者として叩き 204 を確かめ、スレッドの deleted_at が
     * 立ったことを確かめる。Service を直接呼ばないのは、下書きアンケートの専用スレッドの可視判定が認証主体を見るため
     * （認証なしでは作成者にも不在になり、正規の操作を再現できない）。
     */
    private void formalDelete(AnnouncementScopeType scope, Long threadId, String who) {
        String path = (scope == AnnouncementScopeType.TEAM ? "/api/v1/teams/" + t1 : "/api/v1/organizations/" + orgX)
                + "/bulletin/threads/" + threadId;
        try {
            MvcResult result = raw(who, delete(path));
            assertThat(result.getResponse().getStatus()).as("掲示板の削除 API %s: %s", path,
                    result.getResponse().getContentAsString(StandardCharsets.UTF_8)).isEqualTo(204);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        flushAndClear();
        assertThat(em.createNativeQuery("SELECT deleted_at FROM bulletin_threads WHERE id = :id")
                .setParameter("id", threadId).getSingleResult()).as("正式の削除で deleted_at が立つ").isNotNull();
    }

    /** 過去に削除済みの既存データの再現（イベント・印なし）。 */
    private void sqlDeleteThread(Long threadId) {
        em.flush();
        em.createNativeQuery("UPDATE bulletin_threads SET deleted_at = NOW() - INTERVAL 30 DAY WHERE id = :id")
                .setParameter("id", threadId).executeUpdate();
        em.clear();
    }

    private BulletinThreadEntity orgThread() {
        BulletinThreadEntity thread = BulletinThreadEntity.builder()
                .scopeType(com.mannschaft.app.bulletin.ScopeType.ORGANIZATION).scopeId(orgX)
                .authorId(people.get("OA")).title("S3 組織スレッド " + key).body("本文").build();
        em.persist(thread);
        em.flush();
        return thread;
    }

    private BulletinThreadEntity teamThread() {
        BulletinThreadEntity thread = BulletinThreadEntity.builder()
                .scopeType(com.mannschaft.app.bulletin.ScopeType.TEAM).scopeId(t1)
                .authorId(people.get("T1A")).title("S3 チームスレッド " + key).body("本文").build();
        em.persist(thread);
        em.flush();
        return thread;
    }

    /** アンケートと、その専用スレッド（作成時の自動生成と同じ形: source_type=SURVEY・author なし）。スレッド ID を返す。 */
    private Long surveyThread(AnnouncementScopeType scope, SurveyStatus status) {
        Long scopeId = scope == AnnouncementScopeType.TEAM ? t1 : orgX;
        SurveyEntity survey = SurveyEntity.builder().scopeType(scope.name()).scopeId(scopeId)
                .title("S3 アンケート " + key).description("説明").status(status)
                .createdBy(people.get(scope == AnnouncementScopeType.TEAM ? "T1A" : "OA"))
                .publishedAt(status == SurveyStatus.DRAFT ? null : LocalDateTime.now().minusDays(1)).build();
        em.persist(survey);
        em.flush();
        BulletinThreadEntity thread = BulletinThreadEntity.builder()
                .scopeType(com.mannschaft.app.bulletin.ScopeType.valueOf(scope.name())).scopeId(scopeId).authorId(null)
                .title(survey.getTitle() + " — 掲示板").body("").sourceType("SURVEY").sourceId(survey.getId()).build();
        em.persist(thread);
        em.flush();
        return thread.getId();
    }

    private void setSurveyStatusOfThread(Long threadId, SurveyStatus status) {
        em.flush();
        em.createNativeQuery("UPDATE surveys SET status = :s WHERE id = "
                        + "(SELECT source_id FROM bulletin_threads WHERE id = :id)")
                .setParameter("s", status.name()).setParameter("id", threadId).executeUpdate();
        em.clear();
    }

    private Long orgFeed(Long threadId, String visibility, String targetTeams, String targetGroups) {
        AnnouncementFeedEntity feed = AnnouncementFeedEntity.builder().scopeType(AnnouncementScopeType.ORGANIZATION)
                .scopeId(orgX).sourceType(AnnouncementSourceType.BULLETIN_THREAD).sourceId(threadId)
                .authorId(people.get("OA")).titleCache("S3 組織告知 " + UUID.randomUUID().toString().substring(0, 6))
                .excerptCache("S3 抜粋").visibility(visibility).targetTeamIds(targetTeams).targetGroupIds(targetGroups)
                .build();
        em.persist(feed);
        em.flush();
        return feed.getId();
    }

    private Long teamFeed(Long threadId, String visibility) {
        AnnouncementFeedEntity feed = AnnouncementFeedEntity.builder().scopeType(AnnouncementScopeType.TEAM)
                .scopeId(t1).sourceType(AnnouncementSourceType.BULLETIN_THREAD).sourceId(threadId)
                .authorId(people.get("T1A")).titleCache("S3 チーム告知 " + UUID.randomUUID().toString().substring(0, 6))
                .excerptCache("S3 抜粋").visibility(visibility).build();
        em.persist(feed);
        em.flush();
        return feed.getId();
    }

    private Long sourceOf(Long feedId) {
        em.flush();
        return ((Number) em.createNativeQuery("SELECT source_id FROM announcement_feeds WHERE id = :id")
                .setParameter("id", feedId).getSingleResult()).longValue();
    }

    private Object sourceDeletedAt(Long feedId) {
        em.flush();
        return em.createNativeQuery("SELECT source_deleted_at FROM announcement_feeds WHERE id = :id")
                .setParameter("id", feedId).getSingleResult();
    }

    private void pinBySql(Long feedId) {
        em.flush();
        em.createNativeQuery("UPDATE announcement_feeds SET is_pinned = TRUE, pinned_at = NOW() WHERE id = :id")
                .setParameter("id", feedId).executeUpdate();
        em.clear();
    }

    private void markExpired(Long feedId) {
        em.flush();
        em.createNativeQuery("UPDATE announcement_feeds SET expires_at = NOW() - INTERVAL 1 DAY WHERE id = :id")
                .setParameter("id", feedId).executeUpdate();
        em.clear();
    }

    private long pinnedRows(AnnouncementScopeType scope) {
        em.flush();
        return ((Number) em.createNativeQuery("SELECT COUNT(*) FROM announcement_feeds WHERE scope_type = :t "
                        + "AND scope_id = :s AND is_pinned = TRUE")
                .setParameter("t", scope.name()).setParameter("s", scope == AnnouncementScopeType.TEAM ? t1 : orgX)
                .getSingleResult()).longValue();
    }

    private long countRead(Long feedId, String who) {
        em.flush();
        return ((Number) em.createNativeQuery("SELECT COUNT(*) FROM announcement_read_status "
                        + "WHERE announcement_feed_id = :f AND user_id = :u")
                .setParameter("f", feedId).setParameter("u", people.get(who)).getSingleResult()).longValue();
    }

    @SuppressWarnings("unchecked")
    private List<Long> readFeedIds(String who) {
        em.flush();
        return ((List<Number>) em.createNativeQuery(
                        "SELECT announcement_feed_id FROM announcement_read_status WHERE user_id = :u")
                .setParameter("u", people.get(who)).getResultList()).stream().map(Number::longValue).toList();
    }

    private boolean feedRowExists(Long feedId) {
        em.flush();
        return ((Number) em.createNativeQuery("SELECT COUNT(*) FROM announcement_feeds WHERE id = :id")
                .setParameter("id", feedId).getSingleResult()).longValue() == 1;
    }

    private long missingFeedId() {
        em.flush();
        return ((Number) em.createNativeQuery("SELECT COALESCE(MAX(id), 0) + 100000 FROM announcement_feeds")
                .getSingleResult()).longValue();
    }

    private Long missingThreadId() {
        em.flush();
        return ((Number) em.createNativeQuery("SELECT COALESCE(MAX(id), 0) + 100000 FROM bulletin_threads")
                .getSingleResult()).longValue();
    }

    private static String teams(Long... ids) {
        return java.util.Arrays.stream(ids).map(String::valueOf).collect(Collectors.joining(",", "[", "]"));
    }

    private static String groups(UUID... ids) {
        return java.util.Arrays.stream(ids).map(id -> "\"" + id + "\"").collect(Collectors.joining(",", "[", "]"));
    }

    private static List<Long> concat(List<Long> a, List<Long> b) {
        List<Long> all = new ArrayList<>(a);
        all.addAll(b);
        return all;
    }

    private UUID saveGroup(String name) {
        OrgTeamGroupEntity group = OrgTeamGroupEntity.builder().organizationId(orgX)
                .name(name + UUID.randomUUID().toString().substring(0, 8)).build();
        em.persist(group);
        return group.getId();
    }

    private void affiliate(Long teamId, UUID groupId) {
        em.persist(TeamOrgMembershipEntity.builder().teamId(teamId).organizationId(orgX)
                .status(TeamOrgMembershipEntity.Status.ACTIVE).groupId(groupId)
                .invitedAt(LocalDateTime.now().minusDays(2)).respondedAt(LocalDateTime.now().minusDays(1)).build());
    }

    private Long orgPerson(String name, RoleKind kind) {
        Long id = saveUser(name);
        MembershipTestHelper.insertMembership(em, id, ScopeType.ORGANIZATION, orgX, kind);
        return id;
    }

    private Long teamPerson(String name, RoleKind kind) {
        Long id = saveUser(name);
        MembershipTestHelper.insertMembership(em, id, ScopeType.TEAM, t1, kind);
        return id;
    }

    private Long saveUser(String name) {
        UserEntity entity = UserEntity.builder().email(name + "-" + key + "@s3-deleted.example.com")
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
