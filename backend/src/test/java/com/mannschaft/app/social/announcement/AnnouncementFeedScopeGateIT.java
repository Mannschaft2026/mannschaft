package com.mannschaft.app.social.announcement;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.cms.PostStatus;
import com.mannschaft.app.cms.PostType;
import com.mannschaft.app.cms.Visibility;
import com.mannschaft.app.cms.entity.BlogPostEntity;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.payment.stripe.StripePaymentProvider;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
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
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * CMP-261206-1822: お知らせ一覧 API（{@code GET /api/v1/teams/{teamId}/announcements}・
 * {@code GET /api/v1/organizations/{orgId}/announcements}）が、スコープ（チーム／組織）の状態・可視性を門で確かめ、
 * 見えないスコープの存在を漏らさないことの受け入れテスト（試練）。
 *
 * <p>金型: PR #5400 の {@code ContentGateCheckScopeOracleIT}（本 IT の作成時点で未マージ。main にはまだ無い）。
 * 同じ注釈にそろえてコンテキストキーを増やさない（main にある {@code ContentGatePayableContractIT} と同一構成）。実 MySQL + 手動 SecurityContext + {@link MembershipTestHelper}。</p>
 *
 * <p>ロール: U1=非所属（他テナントのチームの MEMBER）、U2s=スコープの SUPPORTER、U2=スコープの MEMBER、
 * U3=スコープの ADMIN、U4=SYSTEM_ADMIN。U0（未ログイン）は本 IT では扱わない: {@code addFilters=false} では
 * Controller の {@code @PreAuthorize("isAuthenticated()")} が認証情報なしの例外を投げ、本番のフィルタの 401 を再現できないため。
 * U0 はフィルタ有効の {@link AnnouncementFeedUnauthenticatedIT} で 401 を確かめる。</p>
 *
 * <p>すべての判定を<b>数値 ID と slug の両方</b>で行い、同じ結果であることを確かめる。
 * 404 はすべて COMMON_005「リソースが見つかりません」で、不在 slug・不在数値 ID の応答と status・error.code・
 * error.message が完全一致すること（絶対値と等価比較の両方で固定する）。</p>
 *
 * <p>200 の内容（チーム）: U1 は PUBLIC のみ、U2s は PUBLIC＋SUPPORTERS_AND_ABOVE、U2・U3 は 3 種すべて。
 * 課金ゲートの titleHidden（HIDDEN）付き告知は全員の一覧から除外する（現行どおり）。</p>
 *
 * <p>戦役 Z-A PR4（docs/security/03 §3.6）: 可視性判定の SYSTEM_ADMIN 短絡を撤去したため、非所属の SYSTEM_ADMIN（U4）は
 * 非所属（U1）と同じ扱い（見えないスコープは不在と同一の 404、見えるスコープは U1 と同じ一覧）になる。{@link #assertMatrix} は
 * U4 の応答が U1 の応答と status・本文まで完全一致することも確かめる。アーカイブ済みのスコープは、PR4 のマスター決定
 * （2026-11-27）どおりスコープの DEPUTY_ADMIN 以上（U3）だけが見られる。</p>
 */
@AutoConfigureMockMvc(addFilters = false)
@Transactional
@MockitoBean(types = {StripePaymentProvider.class})
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("お知らせ一覧のスコープ門（CMP-261206-1822）")
class AnnouncementFeedScopeGateIT extends AbstractMySqlIntegrationTest {

    private static final String NOT_FOUND_CODE = "COMMON_005";
    private static final String NOT_FOUND_MESSAGE = "リソースが見つかりません";
    private static final long ABSENT_ID = 987_654_321_012L;
    private static final String[] ROLE_NAMES = {"U1", "U2s", "U2", "U3", "U4"};

    private static final String[] ALL_404 = {"404", "404", "404", "404", "404"};
    private static final String[] ALL_200 = {"200", "200", "200", "200", "200"};
    /** アーカイブ済みスコープ: スコープの DEPUTY_ADMIN 以上（U3）だけ。非所属の SYSTEM_ADMIN（U4）は U1 と同一（§3.6）。 */
    private static final String[] SCOPE_ADMIN_ONLY = {"404", "404", "404", "200", "404"};
    /** 所属者だけ。非所属の SYSTEM_ADMIN（U4）は U1 と同一（§3.6）。 */
    private static final String[] AFFILIATED = {"404", "200", "200", "200", "404"};
    /** MEMBER 以上だけ。非所属の SYSTEM_ADMIN（U4）は U1 と同一（§3.6）。 */
    private static final String[] MEMBERS_UP = {"404", "404", "200", "200", "404"};

    private static final String PUB = "PUBLIC";
    private static final String SUP = "SUPPORTERS_AND_ABOVE";
    private static final String MEM = "MEMBERS_AND_ABOVE";
    private static final String HIDDEN = "HIDDEN";

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @PersistenceContext private EntityManager em;

    private Long u1;
    private Long u2s;
    private Long u2;
    private Long u3;
    private Long u4;
    private Long author;
    private String tag;

    /** 判定対象のスコープ（種別・数値 ID・slug・可視性ごとの告知 ID）。 */
    private record Scope(boolean team, Long id, String slug, Map<String, Long> feeds) {
        String base() {
            return team ? "/api/v1/teams/" : "/api/v1/organizations/";
        }
    }

    @BeforeEach
    void setUp() {
        tag = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        u1 = insertUser("u1");
        u2s = insertUser("u2s");
        u2 = insertUser("u2");
        u3 = insertUser("u3");
        u4 = insertUser("u4");
        author = insertUser("author");
        MembershipTestHelper.insertUserRole(em, u4, "SYSTEM_ADMIN", null, null);
        // U1 は他テナント（別チーム）の MEMBER。対象スコープには所属しない。
        Long otherTenant = insertTeam("PUBLIC", "ACTIVE", false, false);
        MembershipTestHelper.insertMembership(em, u1, ScopeType.TEAM, otherTenant, RoleKind.MEMBER);
        em.flush();
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    // ═════════════════════════════════════════════════════════════════════
    // チーム
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("[T1] ACTIVE・PUBLIC のチーム: U1〜U4 は 200（U1=PUBLIC のみ／U2s=+SUPPORTERS／U2・U3=全部／非所属の SYSTEM_ADMIN の U4 は U1 と同一＝§3.6／HIDDEN は全員除外）。数値 ID と slug で同じ")
    void t1_公開チーム() throws Exception {
        assertMatrix(scopedTeam("PUBLIC", "ACTIVE", false, false), ALL_200);
    }

    @Test
    @DisplayName("[T2] GUESTS_AND_ABOVE のチーム: U1 は 404（不在と同一）、所属する U2s 以上は 200、非所属の SYSTEM_ADMIN の U4 は U1 と同一（§3.6）。数値 ID と slug で同じ")
    void t2_ゲスト以上のチーム() throws Exception {
        assertMatrix(scopedTeam("GUESTS_AND_ABOVE", "ACTIVE", false, false), AFFILIATED);
    }

    @Test
    @DisplayName("[T3] SUPPORTERS_AND_ABOVE のチーム: U1 は 404（不在と同一）、所属する U2s 以上は 200、非所属の SYSTEM_ADMIN の U4 は U1 と同一（§3.6）。数値 ID と slug で同じ")
    void t3_サポーター以上のチーム() throws Exception {
        assertMatrix(scopedTeam("SUPPORTERS_AND_ABOVE", "ACTIVE", false, false), AFFILIATED);
    }

    @Test
    @DisplayName("[T4] MEMBERS_AND_ABOVE のチーム: U1・U2s は 404（不在と同一）、所属する U2 以上は 200、非所属の SYSTEM_ADMIN の U4 は U1 と同一（§3.6）。数値 ID と slug で同じ")
    void t4_メンバー以上のチーム() throws Exception {
        assertMatrix(scopedTeam("MEMBERS_AND_ABOVE", "ACTIVE", false, false), MEMBERS_UP);
    }

    @Test
    @DisplayName("[T5] アーカイブ済み（PUBLIC）のチーム: チーム ADMIN の U3 だけ 200、U1・U2s・U2 は 404（不在と同一）、非所属の SYSTEM_ADMIN の U4 は U1 と同一（§3.6）。数値 ID と slug で同じ")
    void t5_アーカイブ済みチーム() throws Exception {
        assertMatrix(scopedTeam("PUBLIC", "ACTIVE", true, false), SCOPE_ADMIN_ONLY);
    }

    @Test
    @DisplayName("[T6] PROVISIONED のチーム: U4 を含む全員 404（不在と同一。SYSTEM_ADMIN の短絡は門より後）。数値 ID と slug で同じ")
    void t6_PROVISIONEDチーム() throws Exception {
        assertMatrix(scopedTeam("PUBLIC", "PROVISIONED", false, false), ALL_404);
    }

    @Test
    @DisplayName("[T7] 論理削除済みのチーム: 全員 404（不在と同一）。数値 ID と slug で同じ")
    void t7_論理削除チーム() throws Exception {
        assertMatrix(scopedTeam("PUBLIC", "ACTIVE", false, true), ALL_404);
    }

    @Test
    @DisplayName("[T8] 不在のチーム ID／不在 slug: 全員 404 COMMON_005「リソースが見つかりません」（数値 ID と slug で完全一致）")
    void t8_不在チーム() throws Exception {
        assertAbsentIsNotFound(true);
    }

    @Test
    @DisplayName("[T9] 見えないチーム（MEMBERS_AND_ABOVE の U1、PROVISIONED の U4）に cursor を付けても 404（不在と同一）")
    void t9_見えないチームにcursor() throws Exception {
        Scope members = scopedTeam("MEMBERS_AND_ABOVE", "ACTIVE", false, false);
        Scope provisioned = scopedTeam("PUBLIC", "PROVISIONED", false, false);
        List<String> failures = new ArrayList<>();
        for (String path : paths(members)) {
            collect(failures, "U1 " + path, expectNotFound(get(path).param("cursor", "-1"), members.base(), u1));
        }
        for (String path : paths(provisioned)) {
            collect(failures, "U4 " + path, expectNotFound(get(path).param("cursor", "-1"), provisioned.base(), u4));
        }
        assertThat(failures).isEmpty();
    }

    @Test
    @DisplayName("[T10] 見えないチーム（MEMBERS_AND_ABOVE の U1、PROVISIONED の U4）に非数値の cursor／limit を付けても 404（不在と同一。解釈は門の後）。不在 ID・不在 slug に付けても同じ 404。数値 ID と slug で同じ")
    void t10_見えないチームに非数値のcursorとlimit() throws Exception {
        assertNonNumericIsNotFound(scopedTeam("MEMBERS_AND_ABOVE", "ACTIVE", false, false),
                scopedTeam("PUBLIC", "PROVISIONED", false, false));
    }

    @Test
    @DisplayName("[T11] 見えるチーム（MEMBERS_AND_ABOVE の U2）に非数値の cursor／limit を付けたときは 400 COMMON_001（門を通った後の検査）。数値 ID と slug で同じ")
    void t11_見えるチームに非数値は400() throws Exception {
        assertNonNumericIsBadRequest(scopedTeam("MEMBERS_AND_ABOVE", "ACTIVE", false, false));
    }

    // ═════════════════════════════════════════════════════════════════════
    // 組織
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("[O1] ACTIVE・PUBLIC の組織: U1〜U4 は 200（非所属の SYSTEM_ADMIN の U4 は U1 と同一＝§3.6）。数値 ID と slug で同じ")
    void o1_公開組織() throws Exception {
        assertMatrix(scopedOrg("PUBLIC", "ACTIVE", false, false), ALL_200);
    }

    @Test
    @DisplayName("[O2] PRIVATE の組織: U1 は 404（不在と同一）、組織に所属する U2s/U2/U3 は 200、非所属の SYSTEM_ADMIN の U4 は U1 と同一（§3.6）。数値 ID と slug で同じ")
    void o2_非公開組織() throws Exception {
        assertMatrix(scopedOrg("PRIVATE", "ACTIVE", false, false), AFFILIATED);
    }

    @Test
    @DisplayName("[O3] アーカイブ済みの組織: 組織 ADMIN の U3 だけ 200、U1・U2s・U2 は 404（不在と同一）、非所属の SYSTEM_ADMIN の U4 は U1 と同一（§3.6）。数値 ID と slug で同じ")
    void o3_アーカイブ済み組織() throws Exception {
        assertMatrix(scopedOrg("PUBLIC", "ACTIVE", true, false), SCOPE_ADMIN_ONLY);
    }

    @Test
    @DisplayName("[O4] PROVISIONED の組織: U4 を含む全員 404（不在と同一）。数値 ID と slug で同じ")
    void o4_PROVISIONED組織() throws Exception {
        assertMatrix(scopedOrg("PUBLIC", "PROVISIONED", false, false), ALL_404);
    }

    @Test
    @DisplayName("[O5] 論理削除済みの組織: 全員 404（不在と同一）。数値 ID と slug で同じ")
    void o5_論理削除組織() throws Exception {
        assertMatrix(scopedOrg("PUBLIC", "ACTIVE", false, true), ALL_404);
    }

    @Test
    @DisplayName("[O6] 不在の組織 ID／不在 slug: 全員 404 COMMON_005「リソースが見つかりません」（数値 ID と slug で完全一致）")
    void o6_不在組織() throws Exception {
        assertAbsentIsNotFound(false);
    }

    @Test
    @DisplayName("[O7] PRIVATE の組織に所属せず、加盟チーム（宛先チーム）のメンバーだけの者（Qa）は 404（不在と同一）。数値 ID と slug で同じ")
    void o7_非公開組織の宛先チームメンバー() throws Exception {
        Scope org = scopedOrg("PRIVATE", "ACTIVE", false, false);
        Long team = insertTeam("PUBLIC", "ACTIVE", false, false);
        TeamOrgFixtureHelper.insertTeamOrgMembership(em, team, org.id(), "ACTIVE", LocalDateTime.now().minusDays(1));
        Long qa = insertUser("qa");
        MembershipTestHelper.insertMembership(em, qa, ScopeType.TEAM, team, RoleKind.MEMBER);
        em.flush();

        List<String> failures = new ArrayList<>();
        for (String path : paths(org)) {
            collect(failures, "Qa " + path, expectNotFound(get(path).param("limit", "50"), org.base(), qa));
        }
        assertThat(failures).isEmpty();
    }

    @Test
    @DisplayName("[O8] 見えない組織（PRIVATE の U1、PROVISIONED の U4）に不正 cursor を付けても 404（400 にならない。cursor 検査は門より後）")
    void o8_見えない組織に不正cursor() throws Exception {
        Scope privateOrg = scopedOrg("PRIVATE", "ACTIVE", false, false);
        Scope provisioned = scopedOrg("PUBLIC", "PROVISIONED", false, false);
        List<String> failures = new ArrayList<>();
        for (String path : paths(privateOrg)) {
            collect(failures, "U1 " + path, expectNotFound(get(path).param("cursor", "0"), privateOrg.base(), u1));
        }
        for (String path : paths(provisioned)) {
            collect(failures, "U4 " + path, expectNotFound(get(path).param("cursor", "0"), provisioned.base(), u4));
        }
        assertThat(failures).isEmpty();
    }

    @Test
    @DisplayName("[O9] 見える組織（PRIVATE の U2）に不正 cursor を付けたときは現行どおり 400 COMMON_001（門を通った後の cursor 検査）")
    void o9_見える組織に不正cursorは400() throws Exception {
        Scope privateOrg = scopedOrg("PRIVATE", "ACTIVE", false, false);
        for (String path : paths(privateOrg)) {
            MockHttpServletResponse response = perform(get(path).param("cursor", "0"), u2);
            assertThat(response.getStatus()).as(path + " " + response.getContentAsString()).isEqualTo(400);
            assertThat(errorOf(response).at("/code").asText()).isEqualTo("COMMON_001");
        }
    }

    @Test
    @DisplayName("[O10] 見えない組織（PRIVATE の U1、PROVISIONED の U4）に非数値の cursor／limit を付けても 404（不在と同一。解釈は門の後）。不在 ID・不在 slug に付けても同じ 404。数値 ID と slug で同じ")
    void o10_見えない組織に非数値のcursorとlimit() throws Exception {
        assertNonNumericIsNotFound(scopedOrg("PRIVATE", "ACTIVE", false, false),
                scopedOrg("PUBLIC", "PROVISIONED", false, false));
    }

    @Test
    @DisplayName("[O11] 見える組織（PRIVATE の U2）に非数値の cursor／limit を付けたときは 400 COMMON_001（門を通った後の検査）。数値 ID と slug で同じ")
    void o11_見える組織に非数値は400() throws Exception {
        assertNonNumericIsBadRequest(scopedOrg("PRIVATE", "ACTIVE", false, false));
    }

    // ═════════════════════════════════════════════════════════════════════
    // 判定ヘルパー
    // ═════════════════════════════════════════════════════════════════════

    /** 非数値の cursor／limit の組（cursor だけ・limit だけ・両方）。 */
    private static final List<Map<String, String>> NON_NUMERIC_PARAMS = List.of(
            Map.of("cursor", "abc"), Map.of("limit", "abc"), Map.of("cursor", "abc", "limit", "xyz"));

    private static MockHttpServletRequestBuilder withParams(String path, Map<String, String> params) {
        MockHttpServletRequestBuilder request = get(path);
        params.forEach(request::param);
        return request;
    }

    /**
     * 見えないスコープ（members は U1 に不可視、provisioned は U4 にも不可視）と不在 ID・不在 slug に非数値の
     * cursor／limit を付けても、すべて 404 COMMON_005 で不在と完全一致すること（slug 経路の実在オラクルが無い）。
     */
    private void assertNonNumericIsNotFound(Scope hiddenFromU1, Scope provisioned) throws Exception {
        String base = hiddenFromU1.base();
        List<String> failures = new ArrayList<>();
        for (Map<String, String> params : NON_NUMERIC_PARAMS) {
            for (String path : paths(hiddenFromU1)) {
                collect(failures, "U1 " + path + " " + params,
                        expectNotFound(withParams(path, params), base, u1));
            }
            for (String path : paths(provisioned)) {
                collect(failures, "U4 " + path + " " + params,
                        expectNotFound(withParams(path, params), base, u4));
            }
            for (String path : List.of(base + ABSENT_ID + "/announcements", base + absentSlug() + "/announcements")) {
                collect(failures, "U1 " + path + " " + params, expectNotFound(withParams(path, params), base, u1));
            }
        }
        assertThat(failures).isEmpty();
    }

    /** 見えるスコープ（U2）に非数値の cursor／limit を付けると、数値 ID・slug のどちらでも 400 COMMON_001 になること。 */
    private void assertNonNumericIsBadRequest(Scope scope) throws Exception {
        List<String> failures = new ArrayList<>();
        for (Map<String, String> params : NON_NUMERIC_PARAMS) {
            for (String path : paths(scope)) {
                MockHttpServletResponse response = perform(withParams(path, params), u2);
                JsonNode error = errorOf(response);
                if (response.getStatus() != 400
                        || !"COMMON_001".equals(error.at("/code").asText())
                        || !"入力内容に不備があります".equals(error.at("/message").asText())) {
                    failures.add("U2 " + path + " " + params + ": 400 COMMON_001 を期待したが "
                            + response.getStatus() + " " + response.getContentAsString());
                }
            }
        }
        assertThat(failures).isEmpty();
    }

    /**
     * U1〜U4（数値 ID・slug）を判定し、食い違いをまとめて報告する（U0 は {@link AnnouncementFeedUnauthenticatedIT}）。
     * あわせて、非所属の SYSTEM_ADMIN（U4）の応答が非所属（U1）の応答と status・本文まで完全一致することを確かめる（§3.6）。
     */
    private void assertMatrix(Scope scope, String[] expected) throws Exception {
        Long[] viewers = {u1, u2s, u2, u3, u4};
        List<String> failures = new ArrayList<>();
        for (int i = 0; i < viewers.length; i++) {
            Set<Long> byId = null;
            for (String path : paths(scope)) {
                String label = ROLE_NAMES[i] + " " + path;
                MockHttpServletRequestBuilder request = get(path).param("limit", "50");
                if ("404".equals(expected[i])) {
                    collect(failures, label, expectNotFound(request, scope.base(), viewers[i]));
                    continue;
                }
                MockHttpServletResponse response = perform(request, viewers[i]);
                if (response.getStatus() != 200) {
                    failures.add(label + ": 200 を期待したが " + response.getStatus() + " " + response.getContentAsString());
                    continue;
                }
                Set<Long> listed = listedIds(response);
                if (scope.team()) {
                    Set<Long> want = expectedFeeds(scope, ROLE_NAMES[i]);
                    if (!listed.equals(want)) {
                        failures.add(label + ": 一覧 " + listed + " を得たが " + want + " を期待（" + scope.feeds() + "）");
                    }
                }
                if (byId == null) {
                    byId = listed;
                } else if (!byId.equals(listed)) {
                    failures.add(label + ": 数値 ID の一覧 " + byId + " と slug の一覧 " + listed + " が異なる");
                }
            }
        }
        for (String path : paths(scope)) {
            MockHttpServletResponse outsider = perform(get(path).param("limit", "50"), u1);
            MockHttpServletResponse sysAdmin = perform(get(path).param("limit", "50"), u4);
            if (sysAdmin.getStatus() != outsider.getStatus()
                    || !sysAdmin.getContentAsString().equals(outsider.getContentAsString())) {
                failures.add("U4 " + path + ": U1（非所属）の応答と完全一致しない（§3.6）: U4=" + sysAdmin.getStatus() + " "
                        + sysAdmin.getContentAsString() + " U1=" + outsider.getStatus() + " " + outsider.getContentAsString());
            }
        }
        assertThat(failures)
                .as("scope=%s id=%d slug=%s の期待 %s", scope.team() ? "TEAM" : "ORGANIZATION", scope.id(), scope.slug(),
                        String.join(",", expected))
                .isEmpty();
    }

    /** 不在 ID・不在 slug が全ロールで 404 COMMON_005 になり、互いに完全一致すること。 */
    private void assertAbsentIsNotFound(boolean team) throws Exception {
        String base = team ? "/api/v1/teams/" : "/api/v1/organizations/";
        Long[] viewers = {u1, u2s, u2, u3, u4};
        List<String> failures = new ArrayList<>();
        for (int i = 0; i < viewers.length; i++) {
            for (String path : List.of(base + ABSENT_ID + "/announcements", base + absentSlug() + "/announcements")) {
                collect(failures, ROLE_NAMES[i] + " " + path, expectNotFound(get(path), base, viewers[i]));
            }
        }
        assertThat(failures).isEmpty();
    }

    /**
     * 404 COMMON_005「リソースが見つかりません」であり、かつ同じ閲覧者の不在 slug・不在数値 ID の応答と
     * status・error.code・error.message が完全一致すること。期待どおりなら null、食い違えば説明を返す。
     */
    private String expectNotFound(MockHttpServletRequestBuilder request, String base, Long viewer) throws Exception {
        MockHttpServletResponse actual = perform(request, viewer);
        String body = actual.getContentAsString();
        JsonNode error = errorOf(actual);
        if (actual.getStatus() != 404
                || !NOT_FOUND_CODE.equals(error.at("/code").asText())
                || !NOT_FOUND_MESSAGE.equals(error.at("/message").asText())) {
            return "404 " + NOT_FOUND_CODE + "「" + NOT_FOUND_MESSAGE + "」を期待したが " + actual.getStatus() + " " + body;
        }
        for (String absentPath : List.of(base + absentSlug() + "/announcements", base + ABSENT_ID + "/announcements")) {
            MockHttpServletResponse absent = perform(get(absentPath), viewer);
            JsonNode absentError = errorOf(absent);
            if (absent.getStatus() != actual.getStatus()
                    || !absentError.at("/code").equals(error.at("/code"))
                    || !absentError.at("/message").equals(error.at("/message"))) {
                return "不在（" + absentPath + "）の応答と一致しない: actual=" + actual.getStatus() + " " + body
                        + " absent=" + absent.getStatus() + " " + absent.getContentAsString();
            }
        }
        return null;
    }

    private static void collect(List<String> failures, String label, String failure) {
        if (failure != null) {
            failures.add(label + ": " + failure);
        }
    }

    /** ロールごとに一覧に出るべき告知（HIDDEN は全員除外。非所属の SYSTEM_ADMIN の U4 は非所属の U1 と同じ＝§3.6）。 */
    private static Set<Long> expectedFeeds(Scope scope, String role) {
        Set<Long> want = new TreeSet<>();
        want.add(scope.feeds().get(PUB));
        if ("U4".equals(role)) {
            return want;
        }
        if (!"U1".equals(role)) {
            want.add(scope.feeds().get(SUP));
        }
        if (!"U1".equals(role) && !"U2s".equals(role)) {
            want.add(scope.feeds().get(MEM));
        }
        return want;
    }

    private Set<Long> listedIds(MockHttpServletResponse response) throws Exception {
        Set<Long> ids = new TreeSet<>();
        for (JsonNode item : objectMapper.readTree(response.getContentAsString()).at("/data")) {
            ids.add(item.at("/id").asLong());
        }
        return ids;
    }

    private JsonNode errorOf(MockHttpServletResponse response) throws Exception {
        String body = response.getContentAsString();
        return body.isBlank() ? objectMapper.createObjectNode() : objectMapper.readTree(body).at("/error");
    }

    private static List<String> paths(Scope scope) {
        return List.of(scope.base() + scope.id() + "/announcements", scope.base() + scope.slug() + "/announcements");
    }

    private String absentSlug() {
        return "absent-" + tag;
    }

    private MockHttpServletResponse perform(MockHttpServletRequestBuilder request, Long viewer) throws Exception {
        if (viewer == null) {
            SecurityContextHolder.clearContext();
        } else {
            SecurityContextHolder.getContext().setAuthentication(
                    new UsernamePasswordAuthenticationToken(viewer.toString(), null, List.of()));
        }
        return mockMvc.perform(request).andReturn().getResponse();
    }

    // ═════════════════════════════════════════════════════════════════════
    // 準備データ（seed は PR #5400〔未マージ〕の ContentGateCheckScopeOracleIT と同じ書き方）
    // ═════════════════════════════════════════════════════════════════════

    /** チームを作り、U2s=SUPPORTER・U2=MEMBER・U3=MEMBER+ADMIN・作者=MEMBER を所属させ、告知 4 件を置く。 */
    private Scope scopedTeam(String visibility, String lifecycle, boolean archived, boolean deleted) {
        Long teamId = insertTeam(visibility, lifecycle, archived, deleted);
        MembershipTestHelper.insertMembership(em, u2s, ScopeType.TEAM, teamId, RoleKind.SUPPORTER);
        MembershipTestHelper.insertMembership(em, u2, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, u3, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, u3, "ADMIN", teamId, null);
        MembershipTestHelper.insertMembership(em, author, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        em.flush();
        return new Scope(true, teamId, teamSlug(teamId), feeds("TEAM", teamId));
    }

    /** 組織を作り、U2s=SUPPORTER・U2=MEMBER・U3=MEMBER+ADMIN・作者=MEMBER を所属させ、告知 4 件を置く。 */
    private Scope scopedOrg(String visibility, String lifecycle, boolean archived, boolean deleted) {
        Long orgId = insertOrganization(visibility, lifecycle, archived, deleted);
        MembershipTestHelper.insertMembership(em, u2s, ScopeType.ORGANIZATION, orgId, RoleKind.SUPPORTER);
        MembershipTestHelper.insertMembership(em, u2, ScopeType.ORGANIZATION, orgId, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, u3, ScopeType.ORGANIZATION, orgId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, u3, "ADMIN", null, orgId);
        MembershipTestHelper.insertMembership(em, author, ScopeType.ORGANIZATION, orgId, RoleKind.MEMBER);
        em.flush();
        String slug = (String) em.createNativeQuery("SELECT slug FROM organizations WHERE id = :id")
                .setParameter("id", orgId).getSingleResult();
        return new Scope(false, orgId, slug, feeds("ORGANIZATION", orgId));
    }

    /** PUBLIC・SUPPORTERS_AND_ABOVE・MEMBERS_AND_ABOVE の告知と、titleHidden 課金ゲート付きの PUBLIC 告知（HIDDEN）。 */
    private Map<String, Long> feeds(String scopeType, Long scopeId) {
        Map<String, Long> feeds = new LinkedHashMap<>();
        for (String visibility : List.of(PUB, SUP, MEM)) {
            feeds.put(visibility, insertFeed(scopeType, scopeId, visibility));
        }
        long hidden = insertFeed(scopeType, scopeId, PUB);
        boolean team = "TEAM".equals(scopeType);
        insertHiddenGate(team ? scopeId : null, team ? null : scopeId, hidden);
        feeds.put(HIDDEN, hidden);
        return feeds;
    }

    private long insertFeed(String scopeType, Long scopeId, String visibility) {
        BlogPostEntity.BlogPostEntityBuilder builder = BlogPostEntity.builder().authorId(author)
                .title("AFSG 記事 " + tag).slug("afsg-" + UUID.randomUUID()).body("本文")
                .postType(PostType.BLOG).visibility(Visibility.PUBLIC).status(PostStatus.PUBLISHED)
                .publishedAt(LocalDateTime.now().minusDays(1));
        BlogPostEntity post = "TEAM".equals(scopeType)
                ? builder.teamId(scopeId).build() : builder.organizationId(scopeId).build();
        em.persist(post);
        em.flush();
        em.createNativeQuery("INSERT INTO announcement_feeds (scope_type, scope_id, source_type, source_id, "
                        + "author_id, title_cache, priority, is_pinned, visibility, include_unassigned, "
                        + "is_advertisement, created_at, updated_at) "
                        + "VALUES (:st, :sid, 'BLOG_POST', :blog, :author, :title, 'NORMAL', 0, :vis, 0, 0, NOW(), NOW())")
                .setParameter("st", scopeType).setParameter("sid", scopeId).setParameter("blog", post.getId())
                .setParameter("author", author).setParameter("title", "AFSG お知らせ " + visibility + " " + tag)
                .setParameter("vis", visibility)
                .executeUpdate();
        em.flush();
        return ((Number) em.createNativeQuery("SELECT id FROM announcement_feeds "
                        + "WHERE source_type = 'BLOG_POST' AND source_id = :blog")
                .setParameter("blog", post.getId()).getSingleResult()).longValue();
    }

    private void insertHiddenGate(Long teamId, Long orgId, long feedId) {
        String itemName = "AFSG 会費 " + UUID.randomUUID().toString().substring(0, 8);
        em.createNativeQuery("INSERT INTO payment_items (team_id, organization_id, name, type, amount, currency, "
                        + "is_active, display_order, grace_period_days, is_recurring, created_at, updated_at) "
                        + "VALUES (:tid, :oid, :name, 'MONTHLY_FEE', 1000.00, 'JPY', 1, 0, 0, 1, NOW(), NOW())")
                .setParameter("tid", teamId).setParameter("oid", orgId).setParameter("name", itemName)
                .executeUpdate();
        Long itemId = ((Number) em.createNativeQuery("SELECT id FROM payment_items WHERE name = :name")
                .setParameter("name", itemName).getSingleResult()).longValue();
        em.createNativeQuery("INSERT INTO content_payment_gates (payment_item_id, content_type, content_id, "
                        + "is_title_hidden, created_by, created_at) VALUES (:item, 'ANNOUNCEMENT', :cid, 1, :author, NOW())")
                .setParameter("item", itemId).setParameter("cid", feedId).setParameter("author", author)
                .executeUpdate();
        em.flush();
    }

    private Long insertUser(String role) {
        String email = "afsg-" + role + "-" + tag + "@example.com";
        var emailColumns = MembershipTestHelper.userEmailColumns(em, email);
        em.createNativeQuery(
                        "INSERT INTO users ("
                                + "email_ciphertext, email_lookup, last_name, first_name, display_name, status, "
                                + "is_searchable, handle_searchable, contact_approval_required, "
                                + "online_visibility, dm_receive_from, encryption_key_version, "
                                + "locale, timezone, reporting_restricted, follow_list_visibility, "
                                + "care_notification_enabled, offline_only, "
                                + "created_at, updated_at) "
                                + "VALUES (:email, :emailLookup, 'AFSG', 'テスト', 'AFSG テスト', 'ACTIVE', "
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

    private String teamSlug(Long teamId) {
        return (String) em.createNativeQuery("SELECT slug FROM teams WHERE id = :id")
                .setParameter("id", teamId).getSingleResult();
    }

    /** slug は VARCHAR(30) のため {@code t-} + 16 桁に収める。 */
    private Long insertTeam(String visibility, String lifecycle, boolean archived, boolean deleted) {
        String slug = "t-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        em.createNativeQuery(
                        "INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, "
                                + "lifecycle_status, archived_at, deleted_at, created_at, updated_at) "
                                + "VALUES (:name, :vis, 1, 0, 0, :slug, :lifecycle, "
                                + (archived ? "NOW()" : "NULL") + ", " + (deleted ? "NOW()" : "NULL")
                                + ", NOW(), NOW())")
                .setParameter("name", "AFSG チーム " + slug)
                .setParameter("vis", visibility)
                .setParameter("slug", slug)
                .setParameter("lifecycle", lifecycle)
                .executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM teams WHERE slug = :slug")
                .setParameter("slug", slug)
                .getSingleResult()).longValue();
    }

    /** slug は VARCHAR(30) のため {@code o-} + 16 桁に収める。 */
    private Long insertOrganization(String visibility, String lifecycle, boolean archived, boolean deleted) {
        String slug = "o-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        em.createNativeQuery(
                        "INSERT INTO organizations (name, org_type, visibility, hierarchy_visibility, "
                                + "supporter_enabled, version, slug, lifecycle_status, archived_at, deleted_at, "
                                + "created_at, updated_at) "
                                + "VALUES (:name, 'OTHER', :vis, 'NONE', 1, 0, :slug, :lifecycle, "
                                + (archived ? "NOW()" : "NULL") + ", " + (deleted ? "NOW()" : "NULL")
                                + ", NOW(), NOW())")
                .setParameter("name", "AFSG 組織 " + slug)
                .setParameter("vis", visibility)
                .setParameter("slug", slug)
                .setParameter("lifecycle", lifecycle)
                .executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM organizations WHERE slug = :slug")
                .setParameter("slug", slug)
                .getSingleResult()).longValue();
    }
}
