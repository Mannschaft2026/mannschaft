package com.mannschaft.app.social.announcement;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.bulletin.entity.BulletinThreadEntity;
import com.mannschaft.app.cms.PostStatus;
import com.mannschaft.app.cms.PostType;
import com.mannschaft.app.cms.Visibility;
import com.mannschaft.app.cms.entity.BlogPostEntity;
import com.mannschaft.app.dashboard.dto.OrgDashboardResponse;
import com.mannschaft.app.dashboard.dto.TeamDashboardResponse;
import com.mannschaft.app.dashboard.service.DashboardService;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.payment.PayerRelationship;
import com.mannschaft.app.payment.PaymentItemType;
import com.mannschaft.app.payment.PaymentMethod;
import com.mannschaft.app.payment.PaymentStatus;
import com.mannschaft.app.payment.entity.ContentPaymentGateEntity;
import com.mannschaft.app.payment.entity.MemberPaymentEntity;
import com.mannschaft.app.payment.entity.PaymentItemEntity;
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
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * CMP-261231-1620（S7）試練: ダッシュボードのお知らせが、元コンテンツ（ブログ・掲示板）の資格（F00・元ブログの課金）を
 * 本文プレビューと同じく評価すること（陣立て書 gungi-1620-1138 第7版 §4-1 の AC-1620-1〜16。マスター裁可「推奨11点」）。
 *
 * <p><b>範囲（裁可事項1・2・4・9・10・11）</b>: チームのダッシュボードの組織告知・チーム告知、組織のダッシュボード、
 * 組織一覧の元ブログ LOCKED の抜粋。対象種別はブログ・掲示板に限る。最終結果が「出さない」（DENIED）の告知は項目ごと
 * 出さない（題名も出さない）。元ブログ LOCKED は告知 LOCKED と同じ形（{@code title_cache} だけ）。開始前の告知は比較の
 * 対象外（ここでは作らない）。SYSTEM_ADMIN だけの主体は比較から外し、入口で拒否されることだけを見る（AC-1620-11）。</p>
 *
 * <p><b>fixture</b>: 組織 X に T1 が ACTIVE 加盟（グループなし）。組織告知の宛先は全チーム（宛先の記録なし。T1 は今も一致する）。
 * 元ブログ・元スレッドは告知の所有スコープ（組織告知は X、チーム告知は T1）のもの。不一致の対照（{@code BULLETIN_FOREIGN}）だけ
 * 他組織 Y のスレッドを指す。主体: T1M・T1A（T1 MEMBER＋チーム ADMIN）・T1S・T1G（user_roles の GUEST だけ）・OM・OA
 * （X 直属 MEMBER＋組織 ADMIN）・OD（X 直属 MEMBER＋組織 DEPUTY_ADMIN）・OS・OSM（X 直属 SUPPORTER 兼 T1 MEMBER＝D9 相当）・
 * OAM（X の ADMIN 兼 T1 MEMBER。記事の所有スコープの ADMIN をチームのダッシュボードで見る陽性対照）・N（非所属）・
 * SA（SYSTEM_ADMIN だけ）。告知の作者は X の ADMIN（主体とは別人）。</p>
 *
 * <p>返却項目は「キーなし」「null」「空」「非空」「値:…」で区別して記録し（{@link #fields}）、主張の前に
 * {@code AC-1620 RECORD} 行を標準出力へ書く。ダッシュボードは {@link DashboardService} を直接呼んで Map のキーの有無を見る
 * （JSON 化でキーの有無と null を区別できなくなるのを避けるため。入口の応答だけは MockMvc で見る）。</p>
 *
 * <h2>試練の3区分（陣立て書 §6-1）</h2>
 * <ul>
 *   <li><b>R（今の欠陥の再現。main で赤、出陣で緑にする）</b>: {@link #赤の表}（AC-1620-1・2・3・4・6・8、AC-1620-9 のうち
 *       最終結果が「出さない」・元 LOCKED による LOCKED の行、AC-1620-13 の DEPUTY_ADMIN・宛先チームの ADMIN が LOCKED）、
 *       {@link #上限の境界_DENIEDを含む}（AC-1620-10）、{@link #組織一覧の元ブログLOCKEDは抜粋を返さない}（AC-1620-15）。</li>
 *   <li><b>G（現契約の固定。初回から緑が正常。TEST_CONVENTION.md §3.1.1 の characterization test）</b>: {@link #緑の表}
 *       （AC-1620-5・6 の読める組み合わせ・7・8 の読める者、AC-1620-9 の最終 FULL・告知 LOCKED×元 FULL＝D8・告知 LOCKED×元 LOCKED・
 *       告知 HIDDEN×元 FULL、AC-1620-13 の所有スコープの ADMIN の素通し）、{@link #上限による非掲載はプレビューで読める}（AC-1620-9b）、
 *       {@link #上限の境界_DENIEDなし}（AC-1620-10 の DENIED なし）、{@link #入口の対照_チームのダッシュボード}・
 *       {@link #入口の対照_組織のダッシュボード}（AC-1620-11）、{@link #組織一覧の元ブログLOCKEDは件数と未読を変えない}（AC-1620-15 の集合）。</li>
 *   <li><b>S（実装後に評価。新しい部品・メソッドの存在を前提にするためコンパイルできない）</b>: 本クラスには書かない。
 *       骨子と期待は下の「S の骨子」に置き、出陣で別の試験として書く（コンパイルの失敗を振る舞いの赤と数えない）。</li>
 * </ul>
 *
 * <h2>S の骨子（出陣に渡す）</h2>
 * <ol>
 *   <li><b>AC-1620-9（元の判定の単体の表）</b>: 新しい部品 {@code AnnouncementSourceReadability}（仮）の戻り値（元の判定
 *       FULL／LOCKED／DENIED／NOT_APPLICABLE）を、本クラスの {@link #赤の表}・{@link #緑の表} と同じ行（主体×元×告知の課金）で
 *       期待の表と比べる。告知自身の課金は含めない（D8 の行は元の判定 FULL・最終結果 LOCKED）。合成の規則（告知 HIDDEN または元
 *       DENIED→出さない、どちらか LOCKED→LOCKED、両方 FULL／NOT_APPLICABLE→FULL）は静的メソッド1か所の単体の表で見る。</li>
 *   <li><b>AC-1620-12（途中失敗）</b>: 元ブログの課金の一括判定（{@code PaymentGateService#checkAccessBatchForPreview}）が null を返したら
 *       元がブログの告知だけを出さない（掲示板の告知・他のウィジェットは残る）。F00 が既知の拒否以外の例外を投げたらダッシュボードは
 *       500 で、黙って空にしない。部品の呼び出しに失敗を注入する（構成キーを増やさないため、既存の MockitoSpyBean 構成
 *       ＝{@code OrgAnnouncementDelegatedPreviewIT} と同じ上書きの組に載せる）。</li>
 *   <li><b>AC-1620-13（性能）</b>: (a) チーム告知 1件と10件、(b) 組織のダッシュボード 1件と10件、(c) チーム側の組織告知 1件と20件、
 *       (d) 部品の単体（直属だけ／委任だけ／混在）、(e) 組織の数 1・3（同じチームが組織ごとに別グループに属する場合の照合の一致を含む）、
 *       (f) 所有スコープの混在（チーム・組織 A・組織 B、同じ記事 ID を別の期待所有スコープの告知が参照、D9 相当の直属拒否→委任許可）、
 *       (g1) 新しい管理者判定の追加の {@code isSystemAdmin}・{@code existsSystemAdminByUserId}（部品から直接）・{@code getRoleName} が0回、
 *       (g2) F00 の内部の照会は評価の組数（最大3組）に応じた定数本、(g3) 件数を増やしても main との SQL の増分が変わらない。
 *       ページ取得の SQL と部品の SQL を分けて数え、部品に実際に件数が渡ったことも主張する。陽性対照の数値は本クラスの
 *       {@link #緑の表} の OA・OAM の行（所有スコープの ADMIN は FULL）、DEPUTY_ADMIN・宛先チームの ADMIN の LOCKED は {@link #赤の表}。</li>
 *   <li><b>AC-1620-14（構造）</b>: {@code AnnouncementDelegatedAccessGuardArchTest} の F02（許可リスト不変・新しい経路の正例と負例）・
 *       F04（部品は tx なし、呼び出し元も tx なし、{@code OrgAnnouncementFeedReadability}→{@code OrgAnnouncementAudienceAccess} の辺を保つ）、
 *       合成の規則が1か所、{@code SysAdminBypassGuardTest} が基準線を増やさず緑。</li>
 *   <li><b>AC-1620-16（文書）</b>: F02.8 §10.3・F02.6 §4・{@code docs/security/README.md} §4.4 の同期（開始前を除く・上限で出ない告知がある・
 *       対象はブログと掲示板・slug のあるデータに限る、と限定を書く）。</li>
 * </ol>
 *
 * <h2>陣立て書と違えた点</h2>
 * <ul>
 *   <li>AC-1620-6 の「元スレッドを読めない組み合わせ」は、T1 の主体では委任で読めてしまう（掲示板の F00 は所属固定の
 *       SCOPE_AFFILIATED。宛先チームの MEMBER・SUPPORTER は委任で読める＝{@code OrgAnnouncementDelegatedPreviewIT} の A02・A04）ため、
 *       所有スコープの不一致（他組織 Y のスレッドを指す組織告知）で再現する（プレビューは {@code assertScope} で 404）。</li>
 *   <li>AC-1620-7 の「アンケート・回覧板・タイムライン・委員会等」は、元の公開判定（N9）を持たない {@code TODO} で代表させる
 *       （アンケート・回覧板・タイムラインは実在の元が要り、元の F00 を見ない点は同じ）。</li>
 * </ul>
 */
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261231-1620 ダッシュボードの告知の元コンテンツの資格（主体×元×告知の課金）")
class DashboardAnnouncementSourceEligibilityIT extends AbstractMySqlIntegrationTest {

    private static final String ABSENT = "なし";

    @Autowired private MockMvc mockMvc;
    @Autowired private DashboardService dashboardService;
    @Autowired private ObjectMapper objectMapper;
    @PersistenceContext private EntityManager em;

    private String key;
    private Long orgX;
    private Long orgY;
    private String orgXSlug;
    private Long t1;
    private String t1Slug;
    private Long author;
    private Long authorY;
    private Map<String, Long> people;

    @BeforeEach
    void setUp() {
        key = UUID.randomUUID().toString().substring(0, 8);
        orgXSlug = "s7-x-" + key;
        orgX = TeamOrgFixtureHelper.insertOrganization(em, "S7の組織X", orgXSlug);
        orgY = TeamOrgFixtureHelper.insertOrganization(em, "S7の他組織Y", "s7-y-" + key);
        t1Slug = "s7-t1-" + key;
        t1 = TeamOrgFixtureHelper.insertTeam(em, "S7のT1", t1Slug);
        affiliate(t1, orgX);

        author = saveUser("author-" + key);
        MembershipTestHelper.insertMembership(em, author, ScopeType.ORGANIZATION, orgX, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, author, "ADMIN", null, orgX);
        authorY = saveUser("author-y-" + key);
        MembershipTestHelper.insertMembership(em, authorY, ScopeType.ORGANIZATION, orgY, RoleKind.MEMBER);

        people = new LinkedHashMap<>();
        people.put("T1M", teamPerson("t1m", t1, RoleKind.MEMBER));
        Long t1a = teamPerson("t1a", t1, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, t1a, "ADMIN", t1, null);
        people.put("T1A", t1a);
        people.put("T1S", teamPerson("t1s", t1, RoleKind.SUPPORTER));
        Long t1g = saveUser("t1g-" + key);
        MembershipTestHelper.insertUserRole(em, t1g, "GUEST", t1, null);
        people.put("T1G", t1g);
        people.put("OM", orgPerson("om", RoleKind.MEMBER));
        Long oa = orgPerson("oa", RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, oa, "ADMIN", null, orgX);
        people.put("OA", oa);
        Long od = orgPerson("od", RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, od, "DEPUTY_ADMIN", null, orgX);
        people.put("OD", od);
        people.put("OS", orgPerson("os", RoleKind.SUPPORTER));
        Long osm = teamPerson("osm", t1, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, osm, ScopeType.ORGANIZATION, orgX, RoleKind.SUPPORTER);
        people.put("OSM", osm);
        Long oam = teamPerson("oam", t1, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, oam, ScopeType.ORGANIZATION, orgX, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, oam, "ADMIN", null, orgX);
        people.put("OAM", oam);
        people.put("N", saveUser("n-" + key));
        Long sa = saveUser("sa-" + key);
        MembershipTestHelper.insertUserRole(em, sa, "SYSTEM_ADMIN", null, null);
        people.put("SA", sa);
        em.flush();
    }

    // ═════════════════════ 主体×元×告知の課金の表（AC-1620-1〜9・13） ═════════════════════

    /**
     * R: 今は元の資格を見ずに FULL で source_type・source_id・excerpt_cache を返す（main で赤）。期待は修正後の値。
     * 列: AC, 経路（TEAM_ORG＝チームのダッシュボードの組織告知／TEAM_TEAM＝同チーム告知／ORG＝組織のダッシュボード）,
     * 告知の可視性, 告知の課金, 元, 主体, 期待の掲載（なし／LOCKED／FULL）, 期待のプレビュー（404／LOCKED／FULL）。
     */
    @ParameterizedTest(name = "{0} {1} 告知={2}/{3} 元={4} 主体={5} → 掲載={6} プレビュー={7}")
    @CsvSource({
            // AC-1620-1 PUBLIC 告知×会員限定ブログ
            "AC-1620-1, TEAM_ORG, PUBLIC, FULL, BLOG_MEMBERS, T1S, なし, 404",
            "AC-1620-1, ORG, PUBLIC, FULL, BLOG_MEMBERS, OS, なし, 404",
            // AC-1620-2 PUBLIC 告知×PRIVATE／管理者限定ブログ（委任でもプレビュー 404）
            "AC-1620-2, TEAM_ORG, PUBLIC, FULL, BLOG_PRIVATE, T1M, なし, 404",
            "AC-1620-2, TEAM_ORG, PUBLIC, FULL, BLOG_PRIVATE, T1A, なし, 404",
            "AC-1620-2, TEAM_ORG, PUBLIC, FULL, BLOG_ADMINS, T1M, なし, 404",
            "AC-1620-2, TEAM_ORG, PUBLIC, FULL, BLOG_ADMINS, T1A, なし, 404",
            "AC-1620-2, ORG, PUBLIC, FULL, BLOG_PRIVATE, OM, なし, 404",
            "AC-1620-2, ORG, PUBLIC, FULL, BLOG_ADMINS, OM, なし, 404",
            // AC-1620-3 告知 FULL×元ブログ課金 HIDDEN（管理者も）
            "AC-1620-3, TEAM_ORG, MEMBERS, FULL, BLOG_HIDDEN, T1M, なし, 404",
            "AC-1620-3, ORG, MEMBERS, FULL, BLOG_HIDDEN, OM, なし, 404",
            "AC-1620-3, ORG, MEMBERS, FULL, BLOG_HIDDEN, OA, なし, 404",
            // AC-1620-4・9 告知 FULL×元ブログ課金 LOCKED（CUSTOM 未購入）→ 最終 LOCKED
            "AC-1620-4, TEAM_ORG, MEMBERS, FULL, BLOG_LOCKED, T1M, LOCKED, LOCKED",
            // AC-1620-4・13 宛先チームの ADMIN は組織の課金を素通ししない（C08）
            "AC-1620-4, TEAM_ORG, MEMBERS, FULL, BLOG_LOCKED, T1A, LOCKED, LOCKED",
            "AC-1620-4, ORG, MEMBERS, FULL, BLOG_LOCKED, OM, LOCKED, LOCKED",
            // AC-1620-13 DEPUTY_ADMIN は素通ししない
            "AC-1620-13, ORG, MEMBERS, FULL, BLOG_LOCKED, OD, LOCKED, LOCKED",
            // AC-1620-6 元が掲示板: 所有スコープの不一致（他組織のスレッド）はプレビュー 404
            "AC-1620-6, TEAM_ORG, MEMBERS, FULL, BULLETIN_FOREIGN, T1M, なし, 404",
            "AC-1620-6, ORG, MEMBERS, FULL, BULLETIN_FOREIGN, OM, なし, 404",
            // AC-1620-8 チーム告知（TEAM スコープ）
            "AC-1620-8, TEAM_TEAM, PUBLIC, FULL, BLOG_MEMBERS, T1S, なし, 404",
            "AC-1620-8, TEAM_TEAM, PUBLIC, FULL, BLOG_PRIVATE, T1M, なし, 404",
            "AC-1620-8, TEAM_TEAM, MEMBERS, FULL, BLOG_HIDDEN, T1M, なし, 404",
            "AC-1620-8, TEAM_TEAM, MEMBERS, FULL, BLOG_HIDDEN, T1A, なし, 404",
            "AC-1620-8, TEAM_TEAM, MEMBERS, FULL, BLOG_LOCKED, T1M, LOCKED, LOCKED",
    })
    @DisplayName("R 元を読めない・元ブログの課金が未充足の告知: ダッシュボードの掲載がプレビューと一致する（main は FULL で元の ID・抜粋を返す）")
    void 赤の表(String ac, String route, String feedVisibility, String feedGate, String source, String who,
              String expectedListing, String expectedPreview) throws Exception {
        verifyRow(ac, route, feedVisibility, feedGate, source, who, expectedListing, expectedPreview);
    }

    /** G: 今と修正後で同じ結果の行（現契約の固定。初回から緑が正常）。列は {@link #赤の表} と同じ。プレビュー「-」は対象外の種別。 */
    @ParameterizedTest(name = "{0} {1} 告知={2}/{3} 元={4} 主体={5} → 掲載={6} プレビュー={7}")
    @CsvSource({
            // AC-1620-5 元を読める者（陽性対照）
            "AC-1620-5, TEAM_ORG, MEMBERS, FULL, BLOG_MEMBERS, T1M, FULL, FULL",
            "AC-1620-5, TEAM_ORG, PUBLIC, FULL, BLOG_PUBLIC, T1S, FULL, FULL",
            "AC-1620-5, TEAM_ORG, SUPPORTERS, FULL, BLOG_MEMBERS, OSM, FULL, FULL",
            "AC-1620-5, TEAM_ORG, SUPPORTERS, FULL, BLOG_PUBLIC, OSM, FULL, FULL",
            "AC-1620-5, ORG, MEMBERS, FULL, BLOG_MEMBERS, OM, FULL, FULL",
            "AC-1620-5, TEAM_ORG, MEMBERS, FULL, BLOG_BOUGHT, T1M, FULL, FULL",
            "AC-1620-5, ORG, MEMBERS, FULL, BLOG_BOUGHT, OM, FULL, FULL",
            // AC-1620-6 元が掲示板で読める（委任・直属）
            "AC-1620-6, TEAM_ORG, SUPPORTERS, FULL, BULLETIN, T1S, FULL, FULL",
            "AC-1620-6, TEAM_ORG, MEMBERS, FULL, BULLETIN, T1M, FULL, FULL",
            "AC-1620-6, TEAM_ORG, SUPPORTERS, FULL, BULLETIN, OSM, FULL, FULL",
            "AC-1620-6, ORG, SUPPORTERS, FULL, BULLETIN, OS, FULL, FULL",
            // AC-1620-7 本文プレビューの対象外の種別は元の資格を見ない（NOT_APPLICABLE）
            "AC-1620-7, TEAM_ORG, MEMBERS, FULL, TODO, T1M, FULL, -",
            "AC-1620-7, ORG, MEMBERS, FULL, TODO, OM, FULL, -",
            // AC-1620-8 チーム告知で読める者・チームの所有スコープの ADMIN の素通し
            "AC-1620-8, TEAM_TEAM, MEMBERS, FULL, BLOG_MEMBERS, T1M, FULL, FULL",
            "AC-1620-8, TEAM_TEAM, MEMBERS, FULL, BULLETIN, T1M, FULL, FULL",
            "AC-1620-8, TEAM_TEAM, MEMBERS, FULL, BLOG_LOCKED, T1A, FULL, FULL",
            // AC-1620-9 告知の課金との合成: 告知 LOCKED×元 FULL（D8）・告知 LOCKED×元 LOCKED・告知 HIDDEN×元 FULL
            "AC-1620-9, TEAM_ORG, MEMBERS, LOCKED, BLOG_MEMBERS, T1M, LOCKED, LOCKED",
            "AC-1620-9, TEAM_ORG, MEMBERS, LOCKED, BLOG_MEMBERS, T1A, LOCKED, LOCKED",
            "AC-1620-9, TEAM_ORG, MEMBERS, LOCKED, BLOG_LOCKED, T1M, LOCKED, LOCKED",
            "AC-1620-9, TEAM_ORG, MEMBERS, HIDDEN, BLOG_MEMBERS, T1M, なし, 404",
            "AC-1620-9, ORG, MEMBERS, LOCKED, BLOG_MEMBERS, OM, LOCKED, LOCKED",
            "AC-1620-9, ORG, MEMBERS, LOCKED, BLOG_LOCKED, OM, LOCKED, LOCKED",
            "AC-1620-9, ORG, MEMBERS, HIDDEN, BLOG_MEMBERS, OM, なし, 404",
            // AC-1620-13 陽性対照: 記事の所有スコープ（組織 X）の ADMIN は元ブログの課金を素通しする
            "AC-1620-13, ORG, MEMBERS, FULL, BLOG_LOCKED, OA, FULL, FULL",
            "AC-1620-13, TEAM_ORG, MEMBERS, FULL, BLOG_LOCKED, OAM, FULL, FULL",
    })
    @DisplayName("G 元を読める・告知自身の課金で決まる告知: ダッシュボードの掲載がプレビューと一致する（現契約の固定）")
    void 緑の表(String ac, String route, String feedVisibility, String feedGate, String source, String who,
              String expectedListing, String expectedPreview) throws Exception {
        verifyRow(ac, route, feedVisibility, feedGate, source, who, expectedListing, expectedPreview);
    }

    /**
     * 1行を作って観測し、(1) プレビューが期待どおり（前提。今と同じ）、(2) ダッシュボードの掲載が期待どおり、
     * (3) 最終結果とプレビューの一致（AC-1620-9 の不変条件）、(4) 返却項目の形、を主張する。
     */
    private void verifyRow(String ac, String route, String feedVisibility, String feedGate, String source, String who,
                           String expectedListing, String expectedPreview) throws Exception {
        boolean teamScope = "TEAM_TEAM".equals(route);
        if ("BLOG_BOUGHT".equals(source)) {
            assertThat(who).as("購入者は表の主体本人").isNotBlank();
        }
        AnnouncementFeedEntity feed = makeFeed(teamScope, feedVisibility, source, people.get(who));
        if (!"FULL".equals(feedGate)) {
            addGate(teamScope, "ANNOUNCEMENT", feed.getId(), "HIDDEN".equals(feedGate));
        }

        String preview = "-".equals(expectedPreview) ? "-" : observePreview(feed, who, teamScope);
        Optional<Map<String, Object>> item = notice(route, who, feed.getId());
        Map<String, String> f = item.map(DashboardAnnouncementSourceEligibilityIT::fields)
                .orElseGet(() -> Map.of("掲載", ABSENT));
        String listing = item.map(i -> String.valueOf(i.get("access_state"))).orElse(ABSENT);
        System.out.println("AC-1620 RECORD " + ac + " " + route + " 告知=" + feedVisibility + "/" + feedGate
                + " 元=" + source + " 主体=" + who + " feed=" + feed.getId() + " プレビュー=" + preview
                + " ダッシュボード=" + f);

        String label = ac + " " + route + " 告知=" + feedVisibility + "/" + feedGate + " 元=" + source + " 主体=" + who;
        if (!"-".equals(expectedPreview)) {
            assertThat(normalizePreview(preview)).as(label + " のプレビュー（前提・今と同じ）").isEqualTo(expectedPreview);
        }
        assertThat(listing).as(label + " のダッシュボードの掲載").isEqualTo(expectedListing);
        if (!"-".equals(expectedPreview)) {
            assertThat(listing).as(label + " 最終結果⇔プレビュー（AC-1620-9）")
                    .isEqualTo("404".equals(normalizePreview(preview)) ? ABSENT : normalizePreview(preview));
        }
        switch (expectedListing) {
            case ABSENT -> assertNoTrace(route, who, feed);
            case "LOCKED" -> assertThat(f).as(label + " LOCKED の形（題名だけ）")
                    .containsEntry("title_cache", "非空")
                    .containsEntry("source_type", "キーなし")
                    .containsEntry("source_id", "キーなし")
                    .containsEntry("excerpt_cache", "キーなし")
                    .containsEntry("target_audience", "キーなし");
            default -> assertThat(f).as(label + " FULL の形")
                    .containsEntry("source_type", "値:" + feed.getSourceType().name())
                    .containsEntry("source_id", "値:" + feed.getSourceId())
                    .containsEntry("excerpt_cache", "非空");
        }
    }

    // ═════════════════════ AC-1620-9b 上限による非掲載（G） ═════════════════════

    @Test
    @DisplayName("G AC-1620-9b 最終 FULL の告知が6件: ダッシュボードは新しい順に5件で、6件目は出ないがプレビューは 200 FULL（判定による除外ではない）")
    void 上限による非掲載はプレビューで読める() throws Exception {
        List<AnnouncementFeedEntity> feeds = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            AnnouncementFeedEntity feed = makeFeed(false, "MEMBERS", "BLOG_MEMBERS", null);
            setCreatedAt(feed.getId(), 10 + i); // i=0 が最新
            feeds.add(feed);
        }
        List<Long> listed = noticeIds("TEAM_ORG", "T1M");
        System.out.println("AC-1620 RECORD 9b 全FULL6件 listed=" + listed);
        assertThat(listed).as("新しい順に5件").containsExactly(feeds.get(0).getId(), feeds.get(1).getId(),
                feeds.get(2).getId(), feeds.get(3).getId(), feeds.get(4).getId());
        assertThat(normalizePreview(observePreview(feeds.get(5), "T1M", false))).as("6件目のプレビュー").isEqualTo("FULL");
    }

    @Test
    @DisplayName("G AC-1620-9b 6件目が最終 LOCKED（告知の課金）: ダッシュボードには出ず、プレビューは 200 LOCKED")
    void 上限による非掲載はLOCKEDでもプレビューで読める() throws Exception {
        List<AnnouncementFeedEntity> feeds = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            AnnouncementFeedEntity feed = makeFeed(false, "MEMBERS", "BLOG_MEMBERS", null);
            setCreatedAt(feed.getId(), 10 + i);
            feeds.add(feed);
        }
        addGate(false, "ANNOUNCEMENT", feeds.get(5).getId(), false);
        List<Long> listed = noticeIds("TEAM_ORG", "T1M");
        System.out.println("AC-1620 RECORD 9b 6件目LOCKED listed=" + listed);
        assertThat(listed).hasSize(5).doesNotContain(feeds.get(5).getId());
        assertThat(normalizePreview(observePreview(feeds.get(5), "T1M", false))).as("6件目のプレビュー").isEqualTo("LOCKED");
    }

    // ═════════════════════ AC-1620-10 上限の境界 ═════════════════════

    @Test
    @DisplayName("R AC-1620-10 T1S: 候補6件で最新が DENIED なら5件（6件目が入る）、候補5件で1件 DENIED なら4件、全部 DENIED なら空配列")
    void 上限の境界_DENIEDを含む() throws Exception {
        // (a) 6件・最新が DENIED（PUBLIC 告知×会員限定ブログ）
        AnnouncementFeedEntity denied = makeFeed(false, "PUBLIC", "BLOG_MEMBERS", null);
        setCreatedAt(denied.getId(), 5);
        List<Long> readable = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            AnnouncementFeedEntity feed = makeFeed(false, "PUBLIC", "BLOG_PUBLIC", null);
            setCreatedAt(feed.getId(), 10 + i);
            readable.add(feed.getId());
        }
        assertThat(normalizePreview(observePreview(denied, "T1S", false))).as("前提: DENIED の告知はプレビュー 404").isEqualTo("404");
        List<Long> six = noticeIds("TEAM_ORG", "T1S");
        System.out.println("AC-1620 RECORD 10(a) 6件・最新DENIED listed=" + six + " denied=" + denied.getId());
        assertThat(six).as("(a) 5件が返り、6件目だった告知が入る").containsExactlyElementsOf(readable);

        // (b) 5件で1件 DENIED → 4件（最も古い読める告知を消す）
        em.flush();
        em.createNativeQuery("DELETE FROM announcement_feeds WHERE id = :id").setParameter("id", readable.get(4))
                .executeUpdate();
        List<Long> five = noticeIds("TEAM_ORG", "T1S");
        System.out.println("AC-1620 RECORD 10(b) 5件・1件DENIED listed=" + five);
        assertThat(five).as("(b) 4件").containsExactlyElementsOf(readable.subList(0, 4));

        // (c) 全部 DENIED → 空配列で 200
        em.flush();
        em.createNativeQuery("DELETE FROM announcement_feeds WHERE id IN (:ids)")
                .setParameter("ids", readable.subList(0, 4)).executeUpdate();
        makeFeed(false, "PUBLIC", "BLOG_PRIVATE", null);
        List<Map<String, Object>> none = notices("TEAM_ORG", "T1S");
        System.out.println("AC-1620 RECORD 10(c) 全部DENIED listed=" + none.stream().map(i -> i.get("id")).toList());
        assertThat(none).as("(c) 空配列（null ではない）").isNotNull().isEmpty();
    }

    @Test
    @DisplayName("G AC-1620-10 DENIED なし: 候補5件なら5件、6件なら新しい順に5件")
    void 上限の境界_DENIEDなし() throws Exception {
        List<Long> ids = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            AnnouncementFeedEntity feed = makeFeed(false, "PUBLIC", "BLOG_PUBLIC", null);
            setCreatedAt(feed.getId(), 10 + i);
            ids.add(feed.getId());
        }
        assertThat(noticeIds("TEAM_ORG", "T1S")).as("5件").containsExactlyElementsOf(ids);
        AnnouncementFeedEntity newest = makeFeed(false, "PUBLIC", "BLOG_PUBLIC", null);
        setCreatedAt(newest.getId(), 1);
        List<Long> expected = new ArrayList<>();
        expected.add(newest.getId());
        expected.addAll(ids.subList(0, 4));
        assertThat(noticeIds("TEAM_ORG", "T1S")).as("6件のうち新しい5件").containsExactlyElementsOf(expected);
    }

    // ═════════════════════ AC-1620-11 入口の対照（G） ═════════════════════

    @Test
    @DisplayName("G AC-1620-11 チームのダッシュボードの入口: T1G・N・SA は今と同じ応答（実測を固定）。T1M は 200")
    void 入口の対照_チームのダッシュボード() throws Exception {
        makeFeed(false, "PUBLIC", "BLOG_MEMBERS", null);
        String path = "/api/v1/dashboard/team/" + t1Slug;
        Map<String, String> actual = new LinkedHashMap<>();
        for (String who : List.of("T1G", "N", "SA", "T1M")) {
            actual.put(who, entry(path, who));
        }
        System.out.println("AC-1620 RECORD 11 チームのダッシュボードの入口 " + actual);
        assertThat(actual).containsEntry("T1G", "403 COMMON_002").containsEntry("N", "403 COMMON_002")
                .containsEntry("SA", "403 COMMON_002").containsEntry("T1M", "200");
    }

    @Test
    @DisplayName("G AC-1620-11 組織のダッシュボードの入口: N・SA は今と同じ応答（実測を固定）。OM は 200")
    void 入口の対照_組織のダッシュボード() throws Exception {
        makeFeed(false, "PUBLIC", "BLOG_MEMBERS", null);
        String path = "/api/v1/dashboard/organization/" + orgXSlug;
        Map<String, String> actual = new LinkedHashMap<>();
        for (String who : List.of("N", "SA", "OM")) {
            actual.put(who, entry(path, who));
        }
        System.out.println("AC-1620 RECORD 11 組織のダッシュボードの入口 " + actual);
        assertThat(actual).containsEntry("N", "403 COMMON_002").containsEntry("SA", "403 COMMON_002")
                .containsEntry("OM", "200");
    }

    // ═════════════════════ AC-1620-15 組織一覧の元ブログ LOCKED（事項2） ═════════════════════

    @Test
    @DisplayName("R AC-1620-15 組織一覧で元ブログ課金 LOCKED の行は、告知が FULL でも accessState=LOCKED で sourceType・sourceId・excerptCache・targetAudience が null（OM）。所有スコープの ADMIN（OA）は FULL のまま")
    void 組織一覧の元ブログLOCKEDは抜粋を返さない() throws Exception {
        AnnouncementFeedEntity feed = makeFeed(false, "MEMBERS", "BLOG_LOCKED", null);
        assertThat(normalizePreview(observePreview(feed, "OM", false))).as("前提: OM のプレビューは LOCKED").isEqualTo("LOCKED");
        JsonNode om = orgListItem("OM", feed.getId());
        JsonNode oa = orgListItem("OA", feed.getId());
        System.out.println("AC-1620 RECORD 15 組織一覧 OM=" + om + " OA=" + oa);
        assertThat(oa.path("accessState").asText()).as("OA（所有スコープの ADMIN）は FULL（陽性対照）").isEqualTo("FULL");
        assertThat(oa.path("sourceId").asLong()).as("OA の sourceId").isEqualTo(feed.getSourceId());
        assertThat(om.path("accessState").asText()).as("OM の accessState").isEqualTo("LOCKED");
        for (String k : List.of("sourceType", "sourceId", "excerptCache", "targetAudience")) {
            assertThat(om.path(k).isNull() || om.path(k).isMissingNode()).as("OM の " + k + " は null").isTrue();
        }
        assertThat(om.path("titleCache").asText()).as("題名は残す").isEqualTo(feed.getTitleCache());
    }

    @Test
    @DisplayName("G AC-1620-15 組織一覧の元ブログ LOCKED の行は一覧に残り、未読件数にも数える（件数・集合は今と同じ）")
    void 組織一覧の元ブログLOCKEDは件数と未読を変えない() throws Exception {
        AnnouncementFeedEntity locked = makeFeed(false, "MEMBERS", "BLOG_LOCKED", null);
        AnnouncementFeedEntity open = makeFeed(false, "MEMBERS", "BLOG_MEMBERS", null);
        OrgList list = orgList("OM");
        System.out.println("AC-1620 RECORD 15 組織一覧の集合 ids=" + list.ids() + " unread=" + list.unreadCount());
        assertThat(list.ids()).containsExactlyInAnyOrder(locked.getId(), open.getId());
        assertThat(list.unreadCount()).isEqualTo(2);
    }

    // ═════════════════════ 観測ヘルパー ═════════════════════

    private void assertNoTrace(String route, String who, AnnouncementFeedEntity feed) {
        List<Map<String, Object>> items = notices(route, who);
        assertThat(items).as(who + " の応答に題名・抜粋・元の ID が無い")
                .noneMatch(i -> feed.getTitleCache().equals(i.get("title_cache"))
                        || feed.getExcerptCache().equals(i.get("excerpt_cache"))
                        || (feed.getSourceId().equals(asLong(i.get("source_id")))
                            && feed.getSourceType().name().equals(i.get("source_type"))));
    }

    private Optional<Map<String, Object>> notice(String route, String who, Long feedId) {
        return notices(route, who).stream().filter(i -> ((Number) i.get("id")).longValue() == feedId).findFirst();
    }

    private List<Long> noticeIds(String route, String who) {
        return notices(route, who).stream().map(i -> ((Number) i.get("id")).longValue()).toList();
    }

    private List<Map<String, Object>> notices(String route, String who) {
        flushAndClear();
        Long viewer = people.get(who);
        if ("ORG".equals(route)) {
            OrgDashboardResponse response = dashboardService.getOrgDashboard(viewer, orgX, "WEEK");
            assertThat(response.getOrgNotices()).as(who + " の組織のお知らせウィジェットが見えている").isNotNull();
            return response.getOrgNotices();
        }
        TeamDashboardResponse response = dashboardService.getTeamDashboard(viewer, t1, "WEEK");
        assertThat(response.getTeamNotices()).as(who + " のチームのお知らせウィジェットが見えている").isNotNull();
        return response.getTeamNotices();
    }

    /** ダッシュボードの項目の返却状態を「キーなし」「null」「空」「非空」「値:…」で区別して記録する。 */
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

    /** プレビューを「404」「直」「委」「200(LOCKED 等)」「その他の状態」に要約する。 */
    private String observePreview(AnnouncementFeedEntity feed, String who, boolean teamScope) throws Exception {
        flushAndClear();
        String path = (teamScope ? "/api/v1/teams/" + t1 : "/api/v1/organizations/" + orgX)
                + "/announcements/" + feed.getId() + "/preview";
        MvcResult result = mockMvc.perform(get(path).servletPath(path).with(user(people.get(who).toString())))
                .andReturn();
        int code = result.getResponse().getStatus();
        JsonNode body = objectMapper.readTree(result.getResponse().getContentAsString());
        if (code == 404) {
            return "ANNOUNCE_001".equals(body.path("error").path("code").asText()) ? "404" : "404(" + body + ")";
        }
        if (code != 200) {
            return code + "(" + body.path("error").path("code").asText() + ")";
        }
        JsonNode data = body.path("data");
        if (!"FULL".equals(data.path("accessState").asText())) {
            return "200(" + data.path("accessState").asText() + ")";
        }
        boolean hasUrl = !data.path("sourceUrl").isNull() && !data.path("sourceUrl").isMissingNode();
        return hasUrl ? "直" : "委";
    }

    /** プレビューの要約を表の期待値（404／LOCKED／FULL）にそろえる。 */
    private static String normalizePreview(String summary) {
        return switch (summary) {
            case "直", "委" -> "FULL";
            case "200(LOCKED)" -> "LOCKED";
            default -> summary;
        };
    }

    private String entry(String path, String who) throws Exception {
        flushAndClear();
        MvcResult result = mockMvc.perform(get(path).servletPath(path).with(user(people.get(who).toString())))
                .andReturn();
        int code = result.getResponse().getStatus();
        if (code == 200) {
            return "200";
        }
        JsonNode body = objectMapper.readTree(result.getResponse().getContentAsString());
        return code + " " + body.path("error").path("code").asText();
    }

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

    private JsonNode orgListItem(String who, Long feedId) throws Exception {
        flushAndClear();
        String path = "/api/v1/organizations/" + orgX + "/announcements";
        MvcResult result = mockMvc.perform(get(path).servletPath(path).param("limit", "50")
                .with(user(people.get(who).toString()))).andReturn();
        assertThat(result.getResponse().getStatus()).as(who + " の組織一覧").isEqualTo(200);
        JsonNode root = objectMapper.readTree(result.getResponse().getContentAsString());
        for (JsonNode item : root.path("data")) {
            if (item.path("id").asLong() == feedId) {
                return item;
            }
        }
        throw new AssertionError(who + " の組織一覧に告知 " + feedId + " が無い: " + root);
    }

    private static Long asLong(Object v) {
        return v instanceof Number n ? n.longValue() : null;
    }

    // ═════════════════════ フィクスチャ ═════════════════════

    /**
     * 告知を1件作る。組織告知は全チーム宛て（T1 に一致）。元は告知の所有スコープのもの（FOREIGN だけ他組織 Y）。
     *
     * @param buyer BLOG_BOUGHT のときの購入者（それ以外は無視）
     */
    private AnnouncementFeedEntity makeFeed(boolean teamScope, String feedVisibility, String source, Long buyer) {
        AnnouncementSourceType type;
        Long sourceId;
        switch (source) {
            case "BLOG_PUBLIC" -> { type = AnnouncementSourceType.BLOG_POST; sourceId = saveBlog(teamScope, Visibility.PUBLIC); }
            case "BLOG_SUPPORTERS" -> {
                type = AnnouncementSourceType.BLOG_POST;
                sourceId = saveBlog(teamScope, Visibility.SUPPORTERS_AND_ABOVE);
            }
            case "BLOG_MEMBERS" -> {
                type = AnnouncementSourceType.BLOG_POST;
                sourceId = saveBlog(teamScope, Visibility.MEMBERS_AND_ABOVE);
            }
            case "BLOG_PRIVATE" -> { type = AnnouncementSourceType.BLOG_POST; sourceId = saveBlog(teamScope, Visibility.PRIVATE); }
            case "BLOG_ADMINS" -> {
                type = AnnouncementSourceType.BLOG_POST;
                sourceId = saveBlog(teamScope, Visibility.ADMINS_AND_ABOVE);
            }
            case "BLOG_HIDDEN" -> {
                type = AnnouncementSourceType.BLOG_POST;
                sourceId = saveBlog(teamScope, Visibility.MEMBERS_AND_ABOVE);
                addGate(teamScope, "POST", sourceId, true);
            }
            case "BLOG_LOCKED" -> {
                type = AnnouncementSourceType.BLOG_POST;
                sourceId = saveBlog(teamScope, Visibility.CUSTOM);
                addGate(teamScope, "POST", sourceId, false);
            }
            case "BLOG_BOUGHT" -> {
                type = AnnouncementSourceType.BLOG_POST;
                sourceId = saveBlog(teamScope, Visibility.CUSTOM);
                PaymentItemEntity item = addGate(teamScope, "POST", sourceId, false);
                pay(buyer, item);
            }
            case "BULLETIN" -> {
                type = AnnouncementSourceType.BULLETIN_THREAD;
                sourceId = saveThread(teamScope ? com.mannschaft.app.bulletin.ScopeType.TEAM
                        : com.mannschaft.app.bulletin.ScopeType.ORGANIZATION, teamScope ? t1 : orgX, author);
            }
            case "BULLETIN_FOREIGN" -> {
                type = AnnouncementSourceType.BULLETIN_THREAD;
                sourceId = saveThread(com.mannschaft.app.bulletin.ScopeType.ORGANIZATION, orgY, authorY);
            }
            case "TODO" -> { type = AnnouncementSourceType.TODO; sourceId = System.nanoTime() % 1_000_000_000L; }
            default -> throw new IllegalArgumentException(source);
        }
        String visibility = switch (feedVisibility) {
            case "PUBLIC" -> AnnouncementVisibility.PUBLIC;
            case "SUPPORTERS" -> AnnouncementVisibility.SUPPORTERS_AND_ABOVE;
            case "MEMBERS" -> AnnouncementVisibility.MEMBERS_AND_ABOVE;
            default -> throw new IllegalArgumentException(feedVisibility);
        };
        String tag = UUID.randomUUID().toString().substring(0, 6);
        AnnouncementFeedEntity feed = AnnouncementFeedEntity.builder()
                .scopeType(teamScope ? AnnouncementScopeType.TEAM : AnnouncementScopeType.ORGANIZATION)
                .scopeId(teamScope ? t1 : orgX).sourceType(type).sourceId(sourceId).authorId(author)
                .titleCache("S7の告知-" + tag).excerptCache("S7の要約-" + tag).visibility(visibility).build();
        em.persist(feed);
        em.flush();
        return feed;
    }

    private Long saveBlog(boolean teamScope, Visibility visibility) {
        BlogPostEntity.BlogPostEntityBuilder builder = BlogPostEntity.builder().authorId(author)
                .title("S7の記事").slug("s7-" + UUID.randomUUID()).body("S7の記事の本文").visibility(visibility)
                .status(PostStatus.PUBLISHED).postType(PostType.BLOG);
        BlogPostEntity post = (teamScope ? builder.teamId(t1) : builder.organizationId(orgX)).build();
        em.persist(post);
        return post.getId();
    }

    private Long saveThread(com.mannschaft.app.bulletin.ScopeType scopeType, Long scopeId, Long writer) {
        BulletinThreadEntity thread = BulletinThreadEntity.builder().scopeType(scopeType).scopeId(scopeId)
                .authorId(writer).title("S7の掲示板").body("S7の掲示板の本文").build();
        em.persist(thread);
        return thread.getId();
    }

    private PaymentItemEntity addGate(boolean teamScope, String contentType, Long contentId, boolean titleHidden) {
        PaymentItemEntity.PaymentItemEntityBuilder builder = PaymentItemEntity.builder().name("S7の本文購読")
                .type(PaymentItemType.MONTHLY_FEE).amount(BigDecimal.valueOf(100));
        PaymentItemEntity item = (teamScope ? builder.teamId(t1) : builder.organizationId(orgX)).build();
        em.persist(item);
        em.persist(ContentPaymentGateEntity.builder().paymentItemId(item.getId()).contentType(contentType)
                .contentId(contentId).isTitleHidden(titleHidden).createdBy(author).build());
        return item;
    }

    private void pay(Long buyer, PaymentItemEntity item) {
        em.persist(MemberPaymentEntity.builder().userId(buyer).paymentItemId(item.getId())
                .amountPaid(BigDecimal.valueOf(100)).paymentMethod(PaymentMethod.CASH)
                .status(PaymentStatus.PAID).payerUserId(buyer).payerRelationship(PayerRelationship.SELF)
                .validFrom(LocalDate.now().minusYears(1)).validUntil(LocalDate.now().plusYears(1))
                .paidAt(LocalDateTime.now()).recordedBy(author).build());
    }

    /** 作成日時を「DB の現在時刻の minutesAgo 分前」にする（並びを固定するため）。 */
    private void setCreatedAt(Long feedId, int minutesAgo) {
        em.flush();
        em.createNativeQuery("UPDATE announcement_feeds SET created_at = NOW() - INTERVAL :m MINUTE WHERE id = :id")
                .setParameter("m", minutesAgo).setParameter("id", feedId).executeUpdate();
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

    private Long orgPerson(String name, RoleKind kind) {
        Long id = saveUser(name + "-" + key);
        MembershipTestHelper.insertMembership(em, id, ScopeType.ORGANIZATION, orgX, kind);
        return id;
    }

    private Long saveUser(String name) {
        UserEntity entity = UserEntity.builder().email(name + "@s7-eligibility.example.com")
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
