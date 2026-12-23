package com.mannschaft.app.payment;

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

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * CMP-261125-2120 範囲B: 課金ゲート判定 API（{@code GET /api/v1/content-gates/check}）が、記事／お知らせの
 * 所有スコープ（チーム／組織）の状態・可視性を見て、詳細では 404 のコンテンツの存在を漏らさないことの受け入れテスト（試練）。
 *
 * <p>金型: {@link ContentGatePayableContractIT}（同じ注釈にそろえてコンテキストキーを増やさない）。
 * 実 MySQL + 手動 SecurityContext + {@link MembershipTestHelper}。</p>
 *
 * <p>ロール: U1=非所属（他テナントのチームの MEMBER）、U2s=スコープの SUPPORTER、U2=スコープの MEMBER、
 * U3=スコープの ADMIN、U4=SYSTEM_ADMIN。未ログインはすべて 401 COMMON_000。
 * 404 はすべて不在 ID の応答（404・PAYMENT_015・「指定されたコンテンツが見つかりません」）と完全一致すること
 * （絶対値と、不在 ID 応答との等価比較の両方で固定する）。</p>
 *
 * <p>期待値の書式: ロール順（U1, U2s, U2, U3, U4）に {@code "404"}（不在と同一の 404）、{@code "200T"}（200・accessible=true）、
 * {@code "200F"}（200・accessible=false・titleHidden=false・requiredItems 1 件以上）。</p>
 *
 * <p>戦役 Z-A PR4（docs/security/03 §3.6）: 可視性判定の SYSTEM_ADMIN 短絡を撤去したため、非所属の SYSTEM_ADMIN（U4）は
 * スコープの門・可視性では非所属（U1）と同じ扱いになる。U4 の期待が U1 と同じ行は、U4 の応答が U1 の応答と
 * status・本文まで完全一致することも確かめる（{@link #assertMatrix}）。アーカイブ済みスコープは、PR4 のマスター決定
 * （2026-11-27）どおりスコープの DEPUTY_ADMIN 以上（U3）だけが見られる。公開スコープの鍵付き記事（P2・P15・N12）で
 * U4 が 200 true になるのは課金ゲートの管理者素通し（{@code ContentGateAccessService#isStrictAdmin}）で、
 * 基準線に載った後続陣の撤去対象のため本 IT では現状を固定する。</p>
 */
@AutoConfigureMockMvc(addFilters = false)
@Transactional
@MockitoBean(types = {StripePaymentProvider.class})
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("課金ゲート判定 API のスコープ存在オラクル（CMP-261125-2120 範囲B）")
class ContentGateCheckScopeOracleIT extends AbstractMySqlIntegrationTest {

    private static final String NOT_FOUND_CODE = "PAYMENT_015";
    private static final String NOT_FOUND_MESSAGE = "指定されたコンテンツが見つかりません";
    private static final long ABSENT_ID = 987_654_321_012L;
    private static final String[] ROLE_NAMES = {"U1", "U2s", "U2", "U3", "U4"};

    private static final String[] ALL_404 = {"404", "404", "404", "404", "404"};
    private static final String[] ALL_200T = {"200T", "200T", "200T", "200T", "200T"};
    /** アーカイブ済みスコープ: スコープの DEPUTY_ADMIN 以上（U3）だけ。非所属の SYSTEM_ADMIN（U4）は U1 と同一（§3.6）。 */
    private static final String[] SCOPE_ADMIN_ONLY = {"404", "404", "404", "200T", "404"};
    /** 所属者だけ。非所属の SYSTEM_ADMIN（U4）は U1 と同一（§3.6）。 */
    private static final String[] AFFILIATED = {"404", "200T", "200T", "200T", "404"};
    /** MEMBER 以上だけ。非所属の SYSTEM_ADMIN（U4）は U1 と同一（§3.6）。 */
    private static final String[] MEMBERS_UP = {"404", "404", "200T", "200T", "404"};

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
    // 記事（POST）
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("[P0] 不在 ID の記事は全ロール 404 PAYMENT_015")
    void p0_不在記事() throws Exception {
        assertMatrix("POST", ABSENT_ID, ALL_404);
    }

    @Test
    @DisplayName("[P1] ACTIVE・PUBLIC のチーム／組織の PUBLIC 記事（ゲートなし）は全ロール 200 accessible=true")
    void p1_公開スコープの公開記事() throws Exception {
        assertMatrix("POST", teamPost(insertScopedTeam("PUBLIC", "ACTIVE", false, false), PostStatus.PUBLISHED), ALL_200T);
        assertMatrix("POST", orgPost(insertScopedOrg("PUBLIC", "ACTIVE", false, false), PostStatus.PUBLISHED), ALL_200T);
    }

    @Test
    @DisplayName("[P2] P1 に titleHidden=false のゲート（未課金）: U1/U2s/U2 は 200 accessible=false（requiredItems あり）、U3/U4 は 200 true")
    void p2_鍵付きタイトル表示() throws Exception {
        Long team = insertScopedTeam("PUBLIC", "ACTIVE", false, false);
        long post = teamPost(team, PostStatus.PUBLISHED);
        insertGate(team, null, "POST", post, false);
        assertMatrix("POST", post, new String[] {"200F", "200F", "200F", "200T", "200T"});
    }

    @Test
    @DisplayName("[P3] PROVISIONED のチーム／組織の記事は全ロール 404（不在と同一）")
    void p3_PROVISIONEDスコープ() throws Exception {
        assertMatrix("POST", teamPost(insertScopedTeam("PUBLIC", "PROVISIONED", false, false), PostStatus.PUBLISHED), ALL_404);
        assertMatrix("POST", orgPost(insertScopedOrg("PUBLIC", "PROVISIONED", false, false), PostStatus.PUBLISHED), ALL_404);
    }

    @Test
    @DisplayName("[P5] アーカイブ済みのチーム／組織の記事はスコープ ADMIN の U3 だけ 200、他は 404（非所属の SYSTEM_ADMIN の U4 は U1 と同一応答＝§3.6）")
    void p5_アーカイブ済みスコープ() throws Exception {
        assertMatrix("POST", teamPost(insertScopedTeam("PUBLIC", "ACTIVE", true, false), PostStatus.PUBLISHED), SCOPE_ADMIN_ONLY);
        assertMatrix("POST", orgPost(insertScopedOrg("PUBLIC", "ACTIVE", true, false), PostStatus.PUBLISHED), SCOPE_ADMIN_ONLY);
    }

    @Test
    @DisplayName("[P6] 論理削除済みのチーム／組織の記事は全ロール 404")
    void p6_論理削除スコープ() throws Exception {
        assertMatrix("POST", teamPost(insertScopedTeam("PUBLIC", "ACTIVE", false, true), PostStatus.PUBLISHED), ALL_404);
        assertMatrix("POST", orgPost(insertScopedOrg("PUBLIC", "ACTIVE", false, true), PostStatus.PUBLISHED), ALL_404);
    }

    @Test
    @DisplayName("[P7] SUPPORTERS_AND_ABOVE のチームの PUBLIC 記事: U1 は 404、所属する U2s 以上は 200、非所属の SYSTEM_ADMIN の U4 は U1 と同一応答（§3.6）")
    void p7_サポーター以上のチーム() throws Exception {
        assertMatrix("POST", teamPost(insertScopedTeam("SUPPORTERS_AND_ABOVE", "ACTIVE", false, false),
                PostStatus.PUBLISHED), AFFILIATED);
    }

    @Test
    @DisplayName("[P8] GUESTS_AND_ABOVE のチームの PUBLIC 記事: U1 は 404、所属する U2s 以上は 200、非所属の SYSTEM_ADMIN の U4 は U1 と同一応答（§3.6）")
    void p8_ゲスト以上のチーム() throws Exception {
        assertMatrix("POST", teamPost(insertScopedTeam("GUESTS_AND_ABOVE", "ACTIVE", false, false),
                PostStatus.PUBLISHED), AFFILIATED);
    }

    @Test
    @DisplayName("[P9] MEMBERS_AND_ABOVE のチームの PUBLIC 記事: U1・U2s は 404、所属する U2 以上は 200、非所属の SYSTEM_ADMIN の U4 は U1 と同一応答（§3.6）")
    void p9_メンバー以上のチーム() throws Exception {
        assertMatrix("POST", teamPost(insertScopedTeam("MEMBERS_AND_ABOVE", "ACTIVE", false, false),
                PostStatus.PUBLISHED), MEMBERS_UP);
    }

    @Test
    @DisplayName("[P10] PRIVATE の組織の PUBLIC 記事: U1 は 404、所属する U2s 以上は 200、非所属の SYSTEM_ADMIN の U4 は U1 と同一応答（§3.6）")
    void p10_非公開組織() throws Exception {
        assertMatrix("POST", orgPost(insertScopedOrg("PRIVATE", "ACTIVE", false, false), PostStatus.PUBLISHED), AFFILIATED);
    }

    @Test
    @DisplayName("[P15] 組織の PUBLIC 記事に titleHidden=false のゲート（未課金）: U1/U2s/U2 は 200 accessible=false、組織 ADMIN の U3 と U4 は 200 true")
    void p15_組織スコープの鍵付きタイトル表示() throws Exception {
        Long org = insertScopedOrg("PUBLIC", "ACTIVE", false, false);
        long post = orgPost(org, PostStatus.PUBLISHED);
        insertGate(null, org, "POST", post, false);
        assertMatrix("POST", post, new String[] {"200F", "200F", "200F", "200T", "200T"});
    }

    @Test
    @DisplayName("[P12] titleHidden=true のゲート（未課金）: U1/U2s/U2 は 404、スコープ ADMIN の U3 は 200 true、非所属の SYSTEM_ADMIN の U4 は U1 と同一応答（§3.6）")
    void p12_タイトル非表示ゲート() throws Exception {
        Long team = insertScopedTeam("PUBLIC", "ACTIVE", false, false);
        long post = teamPost(team, PostStatus.PUBLISHED);
        insertGate(team, null, "POST", post, true);
        assertMatrix("POST", post, SCOPE_ADMIN_ONLY);
    }

    @Test
    @DisplayName("[P13] 下書き記事（作者以外）: 全ロール 404（非所属の SYSTEM_ADMIN の U4 も U1 と同一応答＝§3.6）")
    void p13_下書き記事() throws Exception {
        assertMatrix("POST", teamPost(insertScopedTeam("PUBLIC", "ACTIVE", false, false), PostStatus.DRAFT), ALL_404);
    }

    @Test
    @DisplayName("[P14] 個人記事（チーム・組織なし）は全ロール 404")
    void p14_個人記事() throws Exception {
        BlogPostEntity post = basePost(PostStatus.PUBLISHED).userId(author).build();
        em.persist(post);
        em.flush();
        assertMatrix("POST", post.getId(), ALL_404);
    }

    // ═════════════════════════════════════════════════════════════════════
    // お知らせ（ANNOUNCEMENT）
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("[N0] 不在 ID のお知らせは全ロール 404 PAYMENT_015")
    void n0_不在お知らせ() throws Exception {
        assertMatrix("ANNOUNCEMENT", ABSENT_ID, ALL_404);
    }

    @Test
    @DisplayName("[N1] ACTIVE・PUBLIC のチーム／組織の PUBLIC お知らせ（ゲートなし）は全ロール 200 accessible=true")
    void n1_公開スコープのお知らせ() throws Exception {
        assertMatrix("ANNOUNCEMENT", teamFeed(insertScopedTeam("PUBLIC", "ACTIVE", false, false)), ALL_200T);
        assertMatrix("ANNOUNCEMENT", orgFeed(insertScopedOrg("PUBLIC", "ACTIVE", false, false)), ALL_200T);
    }

    @Test
    @DisplayName("[N2] PROVISIONED のチーム／組織のお知らせは全ロール 404")
    void n2_PROVISIONEDスコープ() throws Exception {
        assertMatrix("ANNOUNCEMENT", teamFeed(insertScopedTeam("PUBLIC", "PROVISIONED", false, false)), ALL_404);
        assertMatrix("ANNOUNCEMENT", orgFeed(insertScopedOrg("PUBLIC", "PROVISIONED", false, false)), ALL_404);
    }

    @Test
    @DisplayName("[N3] 論理削除済みのチーム／組織のお知らせは全ロール 404")
    void n3_論理削除スコープ() throws Exception {
        assertMatrix("ANNOUNCEMENT", teamFeed(insertScopedTeam("PUBLIC", "ACTIVE", false, true)), ALL_404);
        assertMatrix("ANNOUNCEMENT", orgFeed(insertScopedOrg("PUBLIC", "ACTIVE", false, true)), ALL_404);
    }

    @Test
    @DisplayName("[N4] アーカイブ済みのチーム／組織のお知らせはスコープ ADMIN の U3 だけ 200、他は 404（非所属の SYSTEM_ADMIN の U4 は U1 と同一応答＝§3.6）")
    void n4_アーカイブ済みスコープ() throws Exception {
        assertMatrix("ANNOUNCEMENT", teamFeed(insertScopedTeam("PUBLIC", "ACTIVE", true, false)), SCOPE_ADMIN_ONLY);
        assertMatrix("ANNOUNCEMENT", orgFeed(insertScopedOrg("PUBLIC", "ACTIVE", true, false)), SCOPE_ADMIN_ONLY);
    }

    @Test
    @DisplayName("[N5] SUPPORTERS_AND_ABOVE のチームの PUBLIC お知らせ: U1 は 404、所属する U2s 以上は 200、非所属の SYSTEM_ADMIN の U4 は U1 と同一応答（§3.6）")
    void n5_サポーター以上のチーム() throws Exception {
        assertMatrix("ANNOUNCEMENT", teamFeed(insertScopedTeam("SUPPORTERS_AND_ABOVE", "ACTIVE", false, false)),
                AFFILIATED);
    }

    @Test
    @DisplayName("[N6] PRIVATE の組織の PUBLIC お知らせ: U1 は 404、所属する U2s 以上は 200、非所属の SYSTEM_ADMIN の U4 は U1 と同一応答（§3.6）")
    void n6_非公開組織() throws Exception {
        assertMatrix("ANNOUNCEMENT", orgFeed(insertScopedOrg("PRIVATE", "ACTIVE", false, false)), AFFILIATED);
    }

    @Test
    @DisplayName("[N10] MEMBERS_AND_ABOVE のチームの PUBLIC お知らせ: U1・U2s は 404、所属する U2 以上は 200、非所属の SYSTEM_ADMIN の U4 は U1 と同一応答（§3.6）")
    void n10_メンバー以上のチーム() throws Exception {
        assertMatrix("ANNOUNCEMENT", teamFeed(insertScopedTeam("MEMBERS_AND_ABOVE", "ACTIVE", false, false)),
                MEMBERS_UP);
    }

    @Test
    @DisplayName("[N11] GUESTS_AND_ABOVE のチームの PUBLIC お知らせ: U1 は 404、所属する U2s 以上は 200、非所属の SYSTEM_ADMIN の U4 は U1 と同一応答（§3.6）")
    void n11_ゲスト以上のチーム() throws Exception {
        assertMatrix("ANNOUNCEMENT", teamFeed(insertScopedTeam("GUESTS_AND_ABOVE", "ACTIVE", false, false)),
                AFFILIATED);
    }

    @Test
    @DisplayName("[N12] 組織の PUBLIC お知らせに titleHidden=false のゲート（未課金）: U1/U2s/U2 は 200 accessible=false、組織 ADMIN の U3 と U4 は 200 true")
    void n12_組織スコープの鍵付きタイトル表示() throws Exception {
        Long org = insertScopedOrg("PUBLIC", "ACTIVE", false, false);
        long feed = orgFeed(org);
        insertGate(null, org, "ANNOUNCEMENT", feed, false);
        assertMatrix("ANNOUNCEMENT", feed, new String[] {"200F", "200F", "200F", "200T", "200T"});
    }

    @Test
    @DisplayName("[N7] 掲載開始前（startsAt が未来）のお知らせは全ロール 404")
    void n7_掲載開始前() throws Exception {
        Long team = insertScopedTeam("PUBLIC", "ACTIVE", false, false);
        long blog = teamPost(team, PostStatus.PUBLISHED);
        assertMatrix("ANNOUNCEMENT", insertFeed("TEAM", team, blog, LocalDateTime.now().plusDays(1), null), ALL_404);
    }

    @Test
    @DisplayName("[N8] 掲載期限切れ（expiresAt が過去）のお知らせは全ロール 404")
    void n8_掲載期限切れ() throws Exception {
        Long team = insertScopedTeam("PUBLIC", "ACTIVE", false, false);
        long blog = teamPost(team, PostStatus.PUBLISHED);
        assertMatrix("ANNOUNCEMENT", insertFeed("TEAM", team, blog, null, LocalDateTime.now().minusDays(1)), ALL_404);
    }

    @Test
    @DisplayName("[N9] 元ブログが下書きのお知らせは全ロール 404")
    void n9_元ブログ下書き() throws Exception {
        Long team = insertScopedTeam("PUBLIC", "ACTIVE", false, false);
        long blog = teamPost(team, PostStatus.DRAFT);
        assertMatrix("ANNOUNCEMENT", insertFeed("TEAM", team, blog, null, null), ALL_404);
    }

    // ═════════════════════════════════════════════════════════════════════
    // 種別（明示表）
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("[F] FILE/SCHEDULE/未知/小文字/空の種別は、実在する記事 ID でも全ロール 404")
    void f_表外の種別() throws Exception {
        long post = teamPost(insertScopedTeam("PUBLIC", "ACTIVE", false, false), PostStatus.PUBLISHED);
        for (String type : List.of("FILE", "SCHEDULE", "UNKNOWN", "post", "")) {
            assertMatrix(type, post, ALL_404);
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 判定ヘルパー
    // ═════════════════════════════════════════════════════════════════════

    /**
     * 全ロール＋未ログインを判定し、食い違いをまとめて報告する。U4（非所属の SYSTEM_ADMIN）の期待が U1（非所属）と
     * 同じときは、U4 の応答が U1 の応答と status・本文まで完全一致することも確かめる（§3.6: 非所属と同一応答）。
     */
    private void assertMatrix(String contentType, long contentId, String[] expected) throws Exception {
        Long[] viewers = {u1, u2s, u2, u3, u4};
        List<String> failures = new ArrayList<>();
        for (int i = 0; i < viewers.length; i++) {
            String failure = judge(contentType, contentId, viewers[i], expected[i]);
            if (failure != null) {
                failures.add(ROLE_NAMES[i] + ": " + failure);
            }
        }
        if (expected[4].equals(expected[0])) {
            MockHttpServletResponse outsider = perform(contentType, contentId, u1);
            MockHttpServletResponse sysAdmin = perform(contentType, contentId, u4);
            if (sysAdmin.getStatus() != outsider.getStatus()
                    || !sysAdmin.getContentAsString().equals(outsider.getContentAsString())) {
                failures.add("U4: U1（非所属）の応答と完全一致しない（§3.6）: U4=" + sysAdmin.getStatus() + " "
                        + sysAdmin.getContentAsString() + " U1=" + outsider.getStatus() + " " + outsider.getContentAsString());
            }
        }
        MockHttpServletResponse anonymous = perform(contentType, contentId, null);
        JsonNode anonymousError = objectMapper.readTree(anonymous.getContentAsString()).at("/error");
        if (anonymous.getStatus() != 401 || !"COMMON_000".equals(anonymousError.at("/code").asText())) {
            failures.add("未ログイン: 401 COMMON_000 を期待したが " + anonymous.getStatus() + " "
                    + anonymous.getContentAsString());
        }
        assertThat(failures)
                .as("contentType=%s contentId=%d の期待 %s", contentType, contentId, String.join(",", expected))
                .isEmpty();
    }

    /** 期待どおりなら null、食い違えば説明を返す。 */
    private String judge(String contentType, long contentId, Long viewer, String expected) throws Exception {
        MockHttpServletResponse actual = perform(contentType, contentId, viewer);
        String body = actual.getContentAsString();
        if ("404".equals(expected)) {
            JsonNode error = objectMapper.readTree(body).at("/error");
            if (actual.getStatus() != 404
                    || !NOT_FOUND_CODE.equals(error.at("/code").asText())
                    || !NOT_FOUND_MESSAGE.equals(error.at("/message").asText())) {
                return "404 " + NOT_FOUND_CODE + " を期待したが " + actual.getStatus() + " " + body;
            }
            // 不在 ID の応答と status・error.code・error.message が完全一致すること（存在オラクルにしない）
            String absentType = "ANNOUNCEMENT".equals(contentType) ? "ANNOUNCEMENT" : "POST";
            MockHttpServletResponse absent = perform(absentType, ABSENT_ID, viewer);
            JsonNode absentError = objectMapper.readTree(absent.getContentAsString()).at("/error");
            if (absent.getStatus() != actual.getStatus()
                    || !absentError.at("/code").equals(error.at("/code"))
                    || !absentError.at("/message").equals(error.at("/message"))) {
                return "不在 ID の応答と一致しない: actual=" + actual.getStatus() + " " + body
                        + " absent=" + absent.getStatus() + " " + absent.getContentAsString();
            }
            return null;
        }
        if (actual.getStatus() != 200) {
            return expected + " を期待したが " + actual.getStatus() + " " + body;
        }
        JsonNode data = objectMapper.readTree(body).at("/data");
        boolean accessible = data.at("/accessible").asBoolean();
        boolean titleHidden = data.at("/titleHidden").asBoolean();
        int items = data.at("/requiredItems").size();
        boolean ok = "200T".equals(expected)
                ? accessible && !titleHidden
                : !accessible && !titleHidden && items >= 1;
        return ok ? null : expected + " を期待したが " + body;
    }

    private MockHttpServletResponse perform(String contentType, long contentId, Long viewer) throws Exception {
        if (viewer == null) {
            SecurityContextHolder.clearContext();
        } else {
            SecurityContextHolder.getContext().setAuthentication(
                    new UsernamePasswordAuthenticationToken(viewer.toString(), null, List.of()));
        }
        return mockMvc.perform(get("/api/v1/content-gates/check")
                        .param("contentType", contentType)
                        .param("contentId", String.valueOf(contentId)))
                .andReturn().getResponse();
    }

    // ═════════════════════════════════════════════════════════════════════
    // 準備データ（seed は ContentGatePayableContractIT と同じ書き方）
    // ═════════════════════════════════════════════════════════════════════

    /** チームを作り、U2s=SUPPORTER・U2=MEMBER・U3=MEMBER+ADMIN・作者=MEMBER を所属させる。 */
    private Long insertScopedTeam(String visibility, String lifecycle, boolean archived, boolean deleted) {
        Long teamId = insertTeam(visibility, lifecycle, archived, deleted);
        MembershipTestHelper.insertMembership(em, u2s, ScopeType.TEAM, teamId, RoleKind.SUPPORTER);
        MembershipTestHelper.insertMembership(em, u2, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, u3, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, u3, "ADMIN", teamId, null);
        MembershipTestHelper.insertMembership(em, author, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        em.flush();
        return teamId;
    }

    /** 組織を作り、U2s=SUPPORTER・U2=MEMBER・U3=MEMBER+ADMIN・作者=MEMBER を所属させる。 */
    private Long insertScopedOrg(String visibility, String lifecycle, boolean archived, boolean deleted) {
        Long orgId = insertOrganization(visibility, lifecycle, archived, deleted);
        MembershipTestHelper.insertMembership(em, u2s, ScopeType.ORGANIZATION, orgId, RoleKind.SUPPORTER);
        MembershipTestHelper.insertMembership(em, u2, ScopeType.ORGANIZATION, orgId, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, u3, ScopeType.ORGANIZATION, orgId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, u3, "ADMIN", null, orgId);
        MembershipTestHelper.insertMembership(em, author, ScopeType.ORGANIZATION, orgId, RoleKind.MEMBER);
        em.flush();
        return orgId;
    }

    private BlogPostEntity.BlogPostEntityBuilder basePost(PostStatus status) {
        return BlogPostEntity.builder().authorId(author)
                .title("CGSO 記事 " + tag).slug("cgso-" + UUID.randomUUID()).body("本文")
                .postType(PostType.BLOG).visibility(Visibility.PUBLIC).status(status)
                .publishedAt(status == PostStatus.PUBLISHED ? LocalDateTime.now().minusDays(1) : null);
    }

    private long teamPost(Long teamId, PostStatus status) {
        BlogPostEntity post = basePost(status).teamId(teamId).build();
        em.persist(post);
        em.flush();
        return post.getId();
    }

    private long orgPost(Long orgId, PostStatus status) {
        BlogPostEntity post = basePost(status).organizationId(orgId).build();
        em.persist(post);
        em.flush();
        return post.getId();
    }

    /** 同じチームの公開済み PUBLIC 記事を元にした PUBLIC お知らせ。 */
    private long teamFeed(Long teamId) {
        return insertFeed("TEAM", teamId, teamPost(teamId, PostStatus.PUBLISHED), null, null);
    }

    /** 同じ組織の公開済み PUBLIC 記事を元にした PUBLIC お知らせ。 */
    private long orgFeed(Long orgId) {
        return insertFeed("ORGANIZATION", orgId, orgPost(orgId, PostStatus.PUBLISHED), null, null);
    }

    private long insertFeed(String scopeType, Long scopeId, long blogId,
                            LocalDateTime startsAt, LocalDateTime expiresAt) {
        em.createNativeQuery("INSERT INTO announcement_feeds (scope_type, scope_id, source_type, source_id, "
                        + "author_id, title_cache, priority, is_pinned, visibility, include_unassigned, "
                        + "is_advertisement, starts_at, expires_at, created_at, updated_at) "
                        + "VALUES (:st, :sid, 'BLOG_POST', :blog, :author, :title, 'NORMAL', 0, 'PUBLIC', 0, 0, "
                        + ":startsAt, :expiresAt, NOW(), NOW())")
                .setParameter("st", scopeType).setParameter("sid", scopeId).setParameter("blog", blogId)
                .setParameter("author", author).setParameter("title", "CGSO お知らせ " + tag)
                .setParameter("startsAt", startsAt).setParameter("expiresAt", expiresAt)
                .executeUpdate();
        em.flush();
        return ((Number) em.createNativeQuery("SELECT id FROM announcement_feeds "
                        + "WHERE source_type = 'BLOG_POST' AND source_id = :blog")
                .setParameter("blog", blogId).getSingleResult()).longValue();
    }

    private void insertGate(Long teamId, Long orgId, String contentType, long contentId, boolean titleHidden) {
        String itemName = "CGSO 会費 " + UUID.randomUUID().toString().substring(0, 8);
        em.createNativeQuery("INSERT INTO payment_items (team_id, organization_id, name, type, amount, currency, "
                        + "is_active, display_order, grace_period_days, is_recurring, created_at, updated_at) "
                        + "VALUES (:tid, :oid, :name, 'MONTHLY_FEE', 1000.00, 'JPY', 1, 0, 0, 1, NOW(), NOW())")
                .setParameter("tid", teamId).setParameter("oid", orgId).setParameter("name", itemName)
                .executeUpdate();
        Long itemId = ((Number) em.createNativeQuery("SELECT id FROM payment_items WHERE name = :name")
                .setParameter("name", itemName).getSingleResult()).longValue();
        em.createNativeQuery("INSERT INTO content_payment_gates (payment_item_id, content_type, content_id, "
                        + "is_title_hidden, created_by, created_at) VALUES (:item, :type, :cid, :hidden, :author, NOW())")
                .setParameter("item", itemId).setParameter("type", contentType).setParameter("cid", contentId)
                .setParameter("hidden", titleHidden).setParameter("author", author)
                .executeUpdate();
        em.flush();
    }

    private Long insertUser(String role) {
        String email = "cgso-" + role + "-" + tag + "@example.com";
        var emailColumns = MembershipTestHelper.userEmailColumns(em, email);
        em.createNativeQuery(
                        "INSERT INTO users ("
                                + "email_ciphertext, email_lookup, last_name, first_name, display_name, status, "
                                + "is_searchable, handle_searchable, contact_approval_required, "
                                + "online_visibility, dm_receive_from, encryption_key_version, "
                                + "locale, timezone, reporting_restricted, follow_list_visibility, "
                                + "care_notification_enabled, offline_only, "
                                + "created_at, updated_at) "
                                + "VALUES (:email, :emailLookup, 'CGSO', 'テスト', 'CGSO テスト', 'ACTIVE', "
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

    /** slug は VARCHAR(30) のため {@code t-} + 16 桁に収める。 */
    private Long insertTeam(String visibility, String lifecycle, boolean archived, boolean deleted) {
        String slug = "t-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        em.createNativeQuery(
                        "INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, "
                                + "lifecycle_status, archived_at, deleted_at, created_at, updated_at) "
                                + "VALUES (:name, :vis, 1, 0, 0, :slug, :lifecycle, "
                                + (archived ? "NOW()" : "NULL") + ", " + (deleted ? "NOW()" : "NULL")
                                + ", NOW(), NOW())")
                .setParameter("name", "CGSO チーム " + slug)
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
                .setParameter("name", "CGSO 組織 " + slug)
                .setParameter("vis", visibility)
                .setParameter("slug", slug)
                .setParameter("lifecycle", lifecycle)
                .executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM organizations WHERE slug = :slug")
                .setParameter("slug", slug)
                .getSingleResult()).longValue();
    }
}
