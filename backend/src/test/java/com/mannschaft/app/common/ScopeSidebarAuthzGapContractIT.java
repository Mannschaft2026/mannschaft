package com.mannschaft.app.common;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.service.AuthTokenService;
import com.mannschaft.app.auth.service.RoleClaimResolver;
import com.mannschaft.app.auth.service.StatusClaimResolver;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.payment.stripe.StripePaymentProvider;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import com.mannschaft.app.support.test.scopecontent.ScopeContentFixture;
import com.mannschaft.app.support.test.scopecontent.ScopeContentFixture.Actor;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.times;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * CMP-261020-1531 PR-A3: サイドバーの対象項目（掲示板カテゴリ・組織の支払い管理・広告主・サイネージ）の
 * BE 認可を、現行のまま固定する契約 IT（AC-1531-03 の確認通知以外）。
 *
 * <p>ロール: M・M+C（MANAGE_CONTENT 付き MEMBER）・M+N（SEND_NOTIFICATION 付き MEMBER）・D−（委任なしの副管理者）・
 * D+（MANAGE_CONTENT を委任された副管理者）・A・S・G・X（非所属）・他A（他スコープの ADMIN）・SA・未認証。
 * 実 Security フィルタを通し JWT で認証する。SA は「2xx にならない」ことだけを見る。</p>
 *
 * <p>既存 IT が覆う「操作 × 公開範囲 × ロール」は各テストの {@code skip} に列挙し、ここでは穴だけを固定する。
 * 拒否は、既存 IT が 403 のコード（COMMON_002 等）まで見ている組合せだけを委ね、ほかはここでコードまで固定する。
 * 参照先: {@code SignageScopeContractIT}・{@code SignageMembersOnlyTeamCeilingIT}・{@code BulletinScopeContractIT}・
 * {@code BulletinScopeContentAccessMatrixIT}（bulletin.yaml R-bulletin-4）・{@code PaymentB1bScopeContractIT}・
 * {@code PaymentScopeContractIT}・{@code OrganizationPaymentSummaryScopeContractIT}・
 * {@code TeamAdvertiserScopeContractIT}・{@code AdvertisingScopeContentAccessMatrixIT}（advertising.yaml）。</p>
 *
 * <p>期待表（陣立て書 §4.2）と現行が食い違う、または期待表に記載が無いため、ここでは固定していない組合せ:
 * 公開チームの G の掲示板カテゴリ一覧・サイネージ参照（現行 403）、組織の在籍サポーターの掲示板カテゴリ一覧と支払い参照
 * （現行 200）。仕様は台帳 CMP-261227-0044 で裁可する。</p>
 */
@Transactional
@MockitoBean(types = {StripePaymentProvider.class})
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261020-1531 サイドバー対象項目の BE 認可契約（穴の固定）")
class ScopeSidebarAuthzGapContractIT extends AbstractMySqlIntegrationTest {

    private static final String STRIPE_PAYMENT_INTENT = "pi_gap_test";
    private static final String PUBLIC = "PUBLIC";
    private static final String MEMBERS_ONLY = "MEMBERS_AND_ABOVE";

    /** 期待表の閲覧者区分。 */
    private enum Who { M, M_C, M_N, D_NONE, D_PLUS, A, S, G, X, OTHER_A, SA, ANON }

    private static final Set<Who> ADMINS = EnumSet.of(Who.A, Who.D_NONE, Who.D_PLUS);
    private static final Set<Who> CONTENT_MANAGERS = EnumSet.of(Who.A, Who.D_PLUS, Who.M_C);
    private static final Set<Who> REGULAR_MEMBERS =
            EnumSet.of(Who.M, Who.M_C, Who.M_N, Who.D_NONE, Who.D_PLUS, Who.A);

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private ObjectMapper objectMapper;
    @Autowired
    private AuthTokenService authTokenService;
    @Autowired
    private RoleClaimResolver roleClaimResolver;
    @Autowired
    private StatusClaimResolver statusClaimResolver;
    @Autowired
    private StripePaymentProvider stripePaymentProvider;

    @PersistenceContext
    private EntityManager em;

    private ScopeContentFixture fixture;
    private final Map<Who, Long> team = new EnumMap<>(Who.class);
    private final Map<Who, Long> org = new EnumMap<>(Who.class);
    private Long orgId;

    @BeforeEach
    void setUp() {
        fixture = ScopeContentFixture.create(em);
        team.put(Who.A, fixture.user(Actor.ADMIN));
        team.put(Who.D_NONE, fixture.user(Actor.DEPUTY_ADMIN));
        team.put(Who.M, fixture.user(Actor.MEMBER));
        team.put(Who.S, fixture.user(Actor.SUPPORTER));
        team.put(Who.G, fixture.user(Actor.GUEST));
        team.put(Who.X, fixture.user(Actor.OUTSIDER));
        team.put(Who.OTHER_A, fixture.user(Actor.OTHER_TEAM_MEMBER));
        team.put(Who.SA, fixture.user(Actor.SYSTEM_ADMIN));
        addDelegates(team, fixture.teamId, null);

        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        orgId = TeamOrgFixtureHelper.insertOrganization(em, "認可契約組織" + suffix, "sg-" + suffix);
        for (Who who : List.of(Who.A, Who.D_NONE, Who.M, Who.S, Who.G)) {
            org.put(who, newUser());
        }
        MembershipTestHelper.insertMembership(em, org.get(Who.A), ScopeType.ORGANIZATION, orgId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, org.get(Who.A), "ADMIN", null, orgId);
        MembershipTestHelper.insertMembership(em, org.get(Who.D_NONE), ScopeType.ORGANIZATION, orgId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, org.get(Who.D_NONE), "DEPUTY_ADMIN", null, orgId);
        MembershipTestHelper.insertMembership(em, org.get(Who.M), ScopeType.ORGANIZATION, orgId, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, org.get(Who.S), ScopeType.ORGANIZATION, orgId, RoleKind.SUPPORTER);
        MembershipTestHelper.insertUserRole(em, org.get(Who.G), "GUEST", null, orgId);
        org.put(Who.X, fixture.user(Actor.OUTSIDER));
        org.put(Who.OTHER_A, fixture.user(Actor.PARENT_ORG_ADMIN));
        org.put(Who.SA, fixture.user(Actor.SYSTEM_ADMIN));
        addDelegates(org, null, orgId);
        em.flush();
        em.clear();
    }

    // ═════════════════════════════════════════════════════════════
    // 掲示板カテゴリ（チーム・組織）
    // ═════════════════════════════════════════════════════════════

    @ParameterizedTest
    @ValueSource(strings = {PUBLIC, MEMBERS_ONLY})
    @DisplayName("掲示板カテゴリ一覧(チーム): 委任なしの副管理者を含む正式メンバー以上は 200、公開チームは在籍サポーターも 200")
    void チームのカテゴリ一覧(String visibility) throws Exception {
        setVisibility(visibility);
        boolean open = PUBLIC.equals(visibility);
        // 許可は BulletinScopeContractIT(AC-B37: 公開の M) / bulletin.yaml R-bulletin-4(非公開の A・D−・M)。
        // 公開チームの G（user_roles の GUEST のみ）は固定しない（仕様は CMP-261227-0044）
        Set<Who> skip = open ? EnumSet.of(Who.M, Who.G)
                : EnumSet.of(Who.A, Who.D_NONE, Who.M);
        Set<Who> allowed = EnumSet.copyOf(REGULAR_MEMBERS);
        if (open) {
            allowed.add(Who.S);
        }
        verify(team, allowed, 200, skip,
                who -> get("/api/v1/teams/{id}/bulletin/categories", fixture.teamId));
    }

    @ParameterizedTest
    @ValueSource(strings = {PUBLIC, MEMBERS_ONLY})
    @DisplayName("掲示板カテゴリ作成(チーム): A・MANAGE_CONTENT を持つ副管理者と会員だけ 201")
    void チームのカテゴリ作成(String visibility) throws Exception {
        setVisibility(visibility);
        verify(team, CONTENT_MANAGERS, 201, EnumSet.noneOf(Who.class),
                who -> json(post("/api/v1/teams/{id}/bulletin/categories", fixture.teamId),
                        Map.of("name", "作成" + who)));
    }

    @ParameterizedTest
    @ValueSource(strings = {PUBLIC, MEMBERS_ONLY})
    @DisplayName("掲示板カテゴリ更新・削除(チーム): A・MANAGE_CONTENT を持つ副管理者と会員だけ 200")
    void チームのカテゴリ更新削除(String visibility) throws Exception {
        setVisibility(visibility);
        // 公開チームの A の更新は BulletinScopeContractIT(AC-B36)
        verify(team, CONTENT_MANAGERS, 200,
                PUBLIC.equals(visibility) ? EnumSet.of(Who.A) : EnumSet.noneOf(Who.class),
                who -> json(put("/api/v1/teams/{id}/bulletin/categories/{c}", fixture.teamId,
                        newCategory("TEAM", fixture.teamId, team.get(Who.A))), Map.of("name", "更新" + who)));
        verify(team, CONTENT_MANAGERS, 200, EnumSet.noneOf(Who.class),
                who -> delete("/api/v1/teams/{id}/bulletin/categories/{c}", fixture.teamId,
                        newCategory("TEAM", fixture.teamId, team.get(Who.A))));
    }

    @Test
    @DisplayName("掲示板カテゴリ(組織): 一覧は正式メンバー以上 200、作成・更新・削除は A・MANAGE_CONTENT 保持者だけ")
    void 組織のカテゴリ() throws Exception {
        // 組織の在籍サポーターの一覧は期待表に記載が無いため固定しない（現行は 200）
        verify(org, REGULAR_MEMBERS, 200, EnumSet.of(Who.S),
                who -> get("/api/v1/organizations/{id}/bulletin/categories", orgId));
        verify(org, CONTENT_MANAGERS, 201, EnumSet.noneOf(Who.class),
                who -> json(post("/api/v1/organizations/{id}/bulletin/categories", orgId),
                        Map.of("name", "作成" + who)));
        verify(org, CONTENT_MANAGERS, 200, EnumSet.noneOf(Who.class),
                who -> json(put("/api/v1/organizations/{id}/bulletin/categories/{c}", orgId,
                        newCategory("ORGANIZATION", orgId, org.get(Who.A))), Map.of("name", "更新" + who)));
        verify(org, CONTENT_MANAGERS, 200, EnumSet.noneOf(Who.class),
                who -> delete("/api/v1/organizations/{id}/bulletin/categories/{c}", orgId,
                        newCategory("ORGANIZATION", orgId, org.get(Who.A))));
    }

    // ═════════════════════════════════════════════════════════════
    // 組織の支払い管理
    // ═════════════════════════════════════════════════════════════

    @Test
    @DisplayName("組織の支払い項目一覧・集計・支払い明細: 在籍の M・D・A は 200、非所属は 403")
    void 組織の支払いの参照() throws Exception {
        Long item = newItem();
        // 在籍サポーターの参照は期待表に記載が無いため固定しない（現行は 200。CMP-261227-0044）
        verify(org, REGULAR_MEMBERS, 200, EnumSet.of(Who.S, Who.M),
                who -> get("/api/v1/organizations/{id}/payment-items", orgId));
        verify(org, REGULAR_MEMBERS, 200, EnumSet.of(Who.S, Who.M),
                who -> get("/api/v1/organizations/{id}/payment-summary", orgId));
        verify(org, REGULAR_MEMBERS, 200, EnumSet.of(Who.S, Who.M, Who.A),
                who -> get("/api/v1/organizations/{id}/payment-items/{i}/payments", orgId, item));
    }

    @Test
    @DisplayName("組織の支払い項目の作成・更新・削除: A・D は成功、他は 403")
    void 組織の支払い項目の変更() throws Exception {
        // A の成功は PaymentB1bScopeContractIT
        Set<Who> skip = EnumSet.of(Who.A);
        verify(org, ADMINS, 201, skip, who -> json(post("/api/v1/organizations/{id}/payment-items", orgId),
                // TERM は Stripe Price を自動作成しないため、外部通信なしで作成できる
                Map.of("name", "項目" + who, "type", "TERM", "amount", 1000, "termEndsOn", "2030-03-31")));
        verify(org, ADMINS, 200, skip,
                who -> json(patch("/api/v1/organizations/{id}/payment-items/{i}", orgId, newItem()),
                        Map.of("name", "更新" + who)));
        verify(org, ADMINS, 204, skip,
                who -> delete("/api/v1/organizations/{id}/payment-items/{i}", orgId, newItem()));
    }

    @Test
    @DisplayName("組織の受益者設定の取得・更新: A・D だけ 200")
    void 組織の受益者設定() throws Exception {
        verify(org, ADMINS, 200, EnumSet.noneOf(Who.class),
                who -> get("/api/v1/organizations/{id}/payment-beneficiary-setting", orgId));
        verify(org, ADMINS, 200, EnumSet.noneOf(Who.class),
                who -> json(put("/api/v1/organizations/{id}/payment-beneficiary-setting", orgId),
                        Map.of("beneficiaryMemberOnly", true)));
    }

    @Test
    @DisplayName("組織の手動入金・修正・一括・取消・督促・CSV・返金: A・D は成功、他は 403")
    void 組織の支払いの変更() throws Exception {
        // A の成功は PaymentScopeContractIT
        Set<Who> skip = EnumSet.of(Who.A);
        String base = "/api/v1/organizations/{id}/payment-items/{i}";
        Long payee = org.get(Who.M);
        verify(org, ADMINS, 201, skip,
                who -> json(post(base + "/payments", orgId, newItem()), manualPayment(payee)));
        verify(org, ADMINS, 200, skip, who -> {
            Long item = newItem();
            return json(patch(base + "/payments/{p}", orgId, item, newPayment(item, payee)), Map.of("note", "修正"));
        });
        verify(org, ADMINS, 200, skip,
                who -> json(post(base + "/payments/bulk", orgId, newItem()),
                        Map.of("payments", List.of(manualPayment(payee)))));
        verify(org, ADMINS, 204, skip, who -> {
            Long item = newItem();
            return delete(base + "/payments/{p}", orgId, item, newPayment(item, payee));
        });
        verify(org, ADMINS, 200, skip, who -> post(base + "/remind", orgId, newItem()));
        verify(org, ADMINS, 200, skip, who -> get(base + "/payments/export", orgId, newItem()));
        // 返金: Stripe はモックし、D の返金が成功して返金 API が呼ばれることまで固定する
        given(stripePaymentProvider.createRefund(anyString(), anyLong(), anyLong())).willReturn("re_gap_test");
        Map<Who, Long> refundTargets = new EnumMap<>(Who.class);
        verify(org, ADMINS, 200, skip, who -> {
            Long item = newItem();
            Long payment = newStripePayment(item, payee);
            refundTargets.put(who, payment);
            return post(base + "/payments/{p}/refund", orgId, item, payment);
        });
        for (Who who : List.of(Who.D_NONE, Who.D_PLUS)) {
            Mockito.verify(stripePaymentProvider)
                    .createRefund(STRIPE_PAYMENT_INTENT, refundTargets.get(who), org.get(who));
        }
        // 許可されない者のリクエストでは返金 API が呼ばれない
        Mockito.verify(stripePaymentProvider, times(2))
                .createRefund(anyString(), anyLong(), anyLong());
    }

    // ═════════════════════════════════════════════════════════════
    // 広告主（チーム）
    // ═════════════════════════════════════════════════════════════

    @ParameterizedTest
    @ValueSource(strings = {PUBLIC, MEMBERS_ONLY})
    @DisplayName("広告主の account・overview 取得と account 更新: A・D だけ 200")
    void 広告主の参照と更新(String visibility) throws Exception {
        newAdvertiserAccount();
        setVisibility(visibility);
        boolean open = PUBLIC.equals(visibility);
        // 許可は advertising.yaml（非公開の A・D−）と TeamAdvertiserScopeContractIT（公開の A）
        Set<Who> yaml = EnumSet.of(Who.A, Who.D_NONE);
        verify(team, ADMINS, 200, open ? EnumSet.of(Who.A) : yaml,
                who -> get("/api/v1/teams/{id}/advertiser/account", fixture.teamId));
        verify(team, ADMINS, 200, open ? EnumSet.of(Who.A) : yaml,
                who -> get("/api/v1/teams/{id}/advertiser/overview", fixture.teamId));
        verify(team, ADMINS, 200, open ? EnumSet.of(Who.A) : EnumSet.noneOf(Who.class),
                who -> json(patch("/api/v1/teams/{id}/advertiser/account", fixture.teamId),
                        Map.of("companyName", "改称" + who)));
    }

    @ParameterizedTest
    @ValueSource(strings = {PUBLIC, MEMBERS_ONLY})
    @DisplayName("広告主が未登録: A・D の account・overview は 404 AD_005、権限の無い利用者は 403 のまま")
    void 広告主の未登録(String visibility) throws Exception {
        setVisibility(visibility);
        for (String path : List.of("account", "overview")) {
            verifyCode(team, ADMINS, "AD_005", EnumSet.noneOf(Who.class),
                    who -> get("/api/v1/teams/{id}/advertiser/" + path, fixture.teamId));
        }
    }

    // ═════════════════════════════════════════════════════════════
    // サイネージ（チーム）
    // ═════════════════════════════════════════════════════════════

    @ParameterizedTest
    @ValueSource(strings = {PUBLIC, MEMBERS_ONLY})
    @DisplayName("サイネージの画面一覧・画面詳細・スロット一覧: 閲覧資格のある者は 200（会員を含む）")
    void サイネージの参照(String visibility) throws Exception {
        Long screen = newScreen();
        setVisibility(visibility);
        boolean open = PUBLIC.equals(visibility);
        // 許可は SignageMembersOnlyTeamCeilingIT（非公開の A・D−・M）と SignageScopeContractIT（公開の M）。
        // 公開チームの G（user_roles の GUEST のみ）は固定しない（仕様は CMP-261227-0044）
        Set<Who> skip = open ? EnumSet.of(Who.M, Who.G) : EnumSet.of(Who.A, Who.D_NONE, Who.M);
        Set<Who> allowed = EnumSet.copyOf(REGULAR_MEMBERS);
        if (open) {
            allowed.add(Who.S);
        }
        verify(team, allowed, 200, skip,
                who -> get("/api/v1/signage/screens?scopeType=TEAM&scopeId={id}", fixture.teamId));
        verify(team, allowed, 200, skip, who -> get("/api/v1/signage/screens/{id}", screen));
        verify(team, allowed, 200, skip, who -> get("/api/v1/signage/screens/{id}/slots", screen));
    }

    @ParameterizedTest
    @ValueSource(strings = {PUBLIC, MEMBERS_ONLY})
    @DisplayName("サイネージの画面作成・更新・削除: A・D だけ成功")
    void サイネージの画面の変更(String visibility) throws Exception {
        setVisibility(visibility);
        boolean open = PUBLIC.equals(visibility);
        // 公開の A の作成は SignageScopeContractIT、非公開の A の作成は SignageMembersOnlyTeamCeilingIT（準備操作）
        verify(team, ADMINS, 201, EnumSet.of(Who.A),
                who -> json(post("/api/v1/signage/screens"),
                        Map.of("scopeType", "TEAM", "scopeId", fixture.teamId, "name", "作成" + who)));
        verify(team, ADMINS, 200, EnumSet.noneOf(Who.class),
                who -> json(put("/api/v1/signage/screens/{id}", newScreen()), Map.of("name", "更新" + who)));
        verify(team, ADMINS, 204, EnumSet.noneOf(Who.class),
                who -> delete("/api/v1/signage/screens/{id}", newScreen()));
    }

    @ParameterizedTest
    @ValueSource(strings = {PUBLIC, MEMBERS_ONLY})
    @DisplayName("サイネージのスロット追加・削除と緊急メッセージ配信: A・D だけ成功")
    void サイネージのスロットと緊急配信(String visibility) throws Exception {
        setVisibility(visibility);
        boolean open = PUBLIC.equals(visibility);
        // 非公開の A のスロット追加・緊急配信は SignageMembersOnlyTeamCeilingIT、公開の A の緊急配信は SignageScopeContractIT
        verify(team, ADMINS, 201, open ? EnumSet.noneOf(Who.class) : EnumSet.of(Who.A),
                who -> json(post("/api/v1/signage/screens/{id}/slots", newScreen()),
                        Map.of("slotType", "FREE_TEXT", "contentSourceId", "本文")));
        verify(team, ADMINS, 204, EnumSet.noneOf(Who.class), who -> {
            Long screen = newScreen();
            return delete("/api/v1/signage/screens/{id}/slots/{slot}", screen, newSlot(screen));
        });
        verify(team, ADMINS, 200, EnumSet.of(Who.A),
                who -> json(post("/api/v1/signage/screens/{id}/emergency", newScreen()),
                        Map.of("message", "緊急連絡")));
    }

    @ParameterizedTest
    @ValueSource(strings = {PUBLIC, MEMBERS_ONLY})
    @DisplayName("サイネージのトークン一覧・無効化・発行: 一覧と無効化は A・D、発行は公開チームの A・D（非公開の D は SIGNAGE_009）")
    void サイネージのトークン(String visibility) throws Exception {
        setVisibility(visibility);
        boolean open = PUBLIC.equals(visibility);
        // 公開の A の成功と未認証の 401 は SignageScopeContractIT
        Set<Who> scopeIt = EnumSet.of(Who.A, Who.ANON);
        Set<Who> skip = open ? scopeIt : EnumSet.noneOf(Who.class);
        verify(team, ADMINS, 200, skip, who -> get("/api/v1/signage/screens/{id}/tokens", newScreen()));
        verify(team, ADMINS, 204, skip,
                who -> delete("/api/v1/signage/screens/tokens/{t}", newToken(newScreen())));
        // 発行。非公開チームは管理者でも SIGNAGE_009（SignageMembersOnlyTeamCeilingIT が A・M を固定）。
        Set<Who> issueSkip = open ? scopeIt
                : EnumSet.of(Who.A, Who.M, Who.D_NONE, Who.D_PLUS);
        verify(team, ADMINS, 201, issueSkip,
                who -> json(post("/api/v1/signage/screens/{id}/tokens", newScreen()), Map.of("name", "発行" + who)));
        if (!open) {
            // 非公開チームは D も認可の通過後に公開範囲で拒否される
            verifyEach(team, EnumSet.of(Who.D_NONE, Who.D_PLUS),
                    EnumSet.complementOf(EnumSet.of(Who.D_NONE, Who.D_PLUS)),
                    who -> json(post("/api/v1/signage/screens/{id}/tokens", newScreen()),
                            Map.of("name", "発行" + who)),
                    (soft, label, status, code) -> {
                        soft.assertThat(status).as(label).isEqualTo(403);
                        soft.assertThat(code).as(label).isEqualTo("SIGNAGE_009");
                    });
        }
    }

    // ═════════════════════════════════════════════════════════════
    // 判定
    // ═════════════════════════════════════════════════════════════

    private interface RequestFactory {
        MockHttpServletRequestBuilder build(Who who) throws Exception;
    }

    /** 許可は {@code okStatus}、未認証は 401、SA は 2xx 以外、他は 403 COMMON_002。 */
    private void verify(Map<Who, Long> users, Set<Who> allowed, int okStatus, Set<Who> skip,
                        RequestFactory factory) throws Exception {
        verifyEach(users, allowed, skip, factory,
                (soft, label, status, code) -> soft.assertThat(status).as(label).isEqualTo(okStatus));
    }

    /** 許可された者は認可を通り、ドメインのエラーコード {@code okCode} になる。 */
    private void verifyCode(Map<Who, Long> users, Set<Who> allowed, String okCode, Set<Who> skip,
                            RequestFactory factory) throws Exception {
        verifyEach(users, allowed, skip, factory, (soft, label, status, code) -> {
            soft.assertThat(code).as(label).isEqualTo(okCode);
            soft.assertThat(status).as(label).isNotIn(401, 403);
            if ("AD_005".equals(okCode)) {
                soft.assertThat(status).as(label).isEqualTo(404);
            }
        });
    }

    private interface AllowedAssertion {
        void check(SoftAssertions soft, String label, int status, String code);
    }

    private void verifyEach(Map<Who, Long> users, Set<Who> allowed, Set<Who> skip, RequestFactory factory,
                            AllowedAssertion onAllowed) throws Exception {
        SoftAssertions soft = new SoftAssertions();
        for (Who who : Who.values()) {
            if (skip.contains(who)) {
                continue;
            }
            MockHttpServletRequestBuilder builder = factory.build(who);
            em.flush();
            em.clear();
            if (who != Who.ANON) {
                builder.header("Authorization", bearer(users.get(who)));
            }
            MvcResult result = mockMvc.perform(builder).andReturn();
            em.clear();
            int status = result.getResponse().getStatus();
            String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
            JsonNode codeNode = body.startsWith("{") ? objectMapper.readTree(body).path("error").path("code") : null;
            String code = codeNode == null || codeNode.isMissingNode() ? null : codeNode.asText();
            String label = who + " " + result.getRequest().getMethod() + " " + result.getRequest().getRequestURI()
                    + " body=" + body;
            if (who == Who.ANON) {
                soft.assertThat(status).as(label).isEqualTo(401);
            } else if (who == Who.SA) {
                soft.assertThat(status / 100).as(label).isNotEqualTo(2);
            } else if (allowed.contains(who)) {
                onAllowed.check(soft, label, status, code);
            } else {
                soft.assertThat(status).as(label).isEqualTo(403);
                soft.assertThat(code).as(label).isEqualTo("COMMON_002");
            }
        }
        soft.assertAll();
    }

    private String bearer(Long userId) {
        return "Bearer " + authTokenService.issueAccessToken(userId, roleClaimResolver.resolveRoles(userId),
                statusClaimResolver.isPendingParentalConsent(userId));
    }

    private MockHttpServletRequestBuilder json(MockHttpServletRequestBuilder builder, Object body) throws Exception {
        return builder.contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(body));
    }

    // ═════════════════════════════════════════════════════════════
    // フィクスチャ
    // ═════════════════════════════════════════════════════════════

    private void addDelegates(Map<Who, Long> users, Long teamId, Long organizationId) {
        ScopeType scope = teamId != null ? ScopeType.TEAM : ScopeType.ORGANIZATION;
        Long scopeId = teamId != null ? teamId : organizationId;
        for (Who who : List.of(Who.M_C, Who.M_N, Who.D_PLUS)) {
            Long id = newUser();
            users.put(who, id);
            MembershipTestHelper.insertMembership(em, id, scope, scopeId, RoleKind.MEMBER);
        }
        MembershipTestHelper.insertUserRole(em, users.get(Who.D_PLUS), "DEPUTY_ADMIN", teamId, organizationId);
        MembershipTestHelper.assignPermissionGroup(em, users.get(Who.M_C), teamId, organizationId,
                "MEMBER", "MANAGE_CONTENT");
        MembershipTestHelper.assignPermissionGroup(em, users.get(Who.M_N), teamId, organizationId,
                "MEMBER", "SEND_NOTIFICATION");
        MembershipTestHelper.assignPermissionGroup(em, users.get(Who.D_PLUS), teamId, organizationId,
                "DEPUTY_ADMIN", "MANAGE_CONTENT");
    }

    private Long newUser() {
        Long id = 7_531_000_000L + ThreadLocalRandom.current().nextLong(0, 900_000_000L);
        MembershipTestHelper.insertActiveUser(em, id);
        return id;
    }

    private void setVisibility(String visibility) {
        ScopeContentFixture.setTeamVisibility(em, fixture.teamId, visibility);
        em.flush();
        em.clear();
    }

    private Long lastId() {
        return ((Number) em.createNativeQuery("SELECT LAST_INSERT_ID()").getSingleResult()).longValue();
    }

    private Long newCategory(String scopeType, Long scopeId, Long createdBy) {
        em.createNativeQuery("INSERT INTO bulletin_categories (scope_type, scope_id, name, display_order, "
                        + "post_min_role, created_by, created_at, updated_at) "
                        + "VALUES (:st, :sid, :name, 0, 'MEMBER', :by, NOW(), NOW())")
                .setParameter("st", scopeType).setParameter("sid", scopeId)
                .setParameter("name", "既存" + UUID.randomUUID().toString().substring(0, 8))
                .setParameter("by", createdBy).executeUpdate();
        return lastId();
    }

    private Long newItem() {
        em.createNativeQuery("INSERT INTO payment_items (organization_id, name, type, amount, currency, is_active, "
                        + "display_order, grace_period_days, is_recurring, created_at, updated_at) "
                        + "VALUES (:oid, '認可契約の項目', 'ITEM', 1000, 'JPY', TRUE, 0, 0, FALSE, NOW(), NOW())")
                .setParameter("oid", orgId).executeUpdate();
        return lastId();
    }

    private Long newPayment(Long itemId, Long userId) {
        em.createNativeQuery("INSERT INTO member_payments (user_id, payment_item_id, amount_paid, currency, "
                        + "payment_method, status, paid_at, created_at, updated_at) "
                        + "VALUES (:uid, :item, 1000, 'JPY', 'CASH', 'PAID', NOW(), NOW(), NOW())")
                .setParameter("uid", userId).setParameter("item", itemId).executeUpdate();
        return lastId();
    }

    private Long newStripePayment(Long itemId, Long userId) {
        em.createNativeQuery("INSERT INTO member_payments (user_id, payment_item_id, amount_paid, currency, "
                        + "payment_method, status, stripe_payment_intent_id, paid_at, created_at, updated_at) "
                        + "VALUES (:uid, :item, 1000, 'JPY', 'STRIPE', 'PAID', :pi, NOW(), NOW(), NOW())")
                .setParameter("uid", userId).setParameter("item", itemId)
                .setParameter("pi", STRIPE_PAYMENT_INTENT).executeUpdate();
        return lastId();
    }

    private Map<String, Object> manualPayment(Long userId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("userId", userId);
        body.put("amountPaid", 1000);
        body.put("paidAt", "2026-04-01T10:00:00");
        return body;
    }

    private void newAdvertiserAccount() {
        em.createNativeQuery("INSERT INTO advertiser_accounts (scope_type, scope_id, status, company_name, "
                        + "contact_email, billing_method, credit_limit, created_at, updated_at) "
                        + "VALUES ('TEAM', :sid, 'ACTIVE', '認可契約広告主', 'ads@example.com', 'STRIPE', 100000, "
                        + "NOW(), NOW())")
                .setParameter("sid", fixture.teamId).executeUpdate();
    }

    /** 画面は10件/スコープの上限があるため、直前までの画面を無効化してから作る。 */
    private Long newScreen() throws Exception {
        em.createNativeQuery("UPDATE signage_screens SET is_active = FALSE WHERE scope_type = 'TEAM' "
                        + "AND scope_id = :sid")
                .setParameter("sid", fixture.teamId).executeUpdate();
        return createAsAdmin("/api/v1/signage/screens",
                Map.of("scopeType", "TEAM", "scopeId", fixture.teamId, "name", "認可契約画面"));
    }

    private Long newSlot(Long screenId) throws Exception {
        return createAsAdmin("/api/v1/signage/screens/" + screenId + "/slots",
                Map.of("slotType", "FREE_TEXT", "contentSourceId", "本文"));
    }

    /** 非公開チームでは発行できないため、公開にして発行してから公開範囲を戻す。 */
    private Long newToken(Long screenId) throws Exception {
        Object visibility = em.createNativeQuery("SELECT visibility FROM teams WHERE id = :id")
                .setParameter("id", fixture.teamId).getSingleResult();
        setVisibility(PUBLIC);
        Long id = createAsAdmin("/api/v1/signage/screens/" + screenId + "/tokens", Map.of("name", "既存"));
        setVisibility(visibility.toString());
        return id;
    }

    private Long createAsAdmin(String path, Object body) throws Exception {
        em.flush();
        em.clear();
        MvcResult result = mockMvc.perform(json(post(path), body)
                .header("Authorization", bearer(team.get(Who.A)))).andReturn();
        String response = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(result.getResponse().getStatus()).as("準備の作成: %s %s", path, response).isEqualTo(201);
        return objectMapper.readTree(response).path("data").path("id").asLong();
    }
}
