package com.mannschaft.app.common.featuregate;

import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.ExtendedScopeClosed;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Arrays;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 個人→チーム/組織のフォロー・サポーター（応援者）の閉鎖（戦役 CMP-261201-2347 陣 A3-4）の実 HTTP 統合試験。
 *
 * <h2>受け入れ条件</h2>
 * <ul>
 *   <li>(AC1) 閉鎖中は、チーム・組織のサポーター登録・解除・状態・一覧・申請承認・設定、自分がフォローしているチーム一覧、
 *       サポーター氏名開示モードの切替・履歴が、権限あり（ADMIN）・権限なし（MEMBER・非所属）・他テナント ADMIN の
 *       誰が叩いても 403 {@code FEATURE_GATE_001}（業務の 403/404 より先）。</li>
 *   <li>(AC2) 閉鎖中も、チーム間フレンド（{@code /teams/{id}/friends} と {@code /pending}・{@code /incoming}、
 *       {@code GET /teams/{slug}/followers}）は閉じない（マスター裁可: 範囲内）。</li>
 *   <li>(AC3) 閉鎖中も、フォロー・サポーターと無関係な個人→ユーザーのフォロー系・チーム詳細は閉じない。</li>
 *   <li>(AC4) 開放中（フラグ ON）は従来どおり: 権限あり 200、MEMBER・非所属・他テナント ADMIN は業務の認可で拒否される（回帰）。</li>
 * </ul>
 */
@DisplayName("個人→チーム/組織のフォロー・サポーターの閉鎖（陣 A3-4）実 HTTP 統合試験")
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class FollowSupporterClosureIT extends AbstractMySqlIntegrationTest {

    private static final String GATE_CODE = "FEATURE_GATE_001";
    private static final String FIXTURE_SLUG_PREFIX = "a34c-";

    // 固定 ID の認証主体（他試験の自動採番と衝突しない高位の値）
    private static final long SCOPE_ADMIN_ID = 926_120_501L;
    private static final long SCOPE_MEMBER_ID = 926_120_502L;
    private static final long OUTSIDER_ID = 926_120_503L;
    private static final long OTHER_TENANT_ADMIN_ID = 926_120_504L;

    private static Fixture fixture;

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private PlatformTransactionManager transactionManager;
    @PersistenceContext
    private EntityManager em;

    @BeforeEach
    void ensureFixture() {
        if (fixture != null && rowExists("teams", fixture.teamId())) {
            return;
        }
        fixture = new TransactionTemplate(transactionManager).execute(tx -> createFixture());
    }

    /** 各試験が入れた follows 行を次の試験へ持ち越さない（USER 同士のフォロー成立などが順序依存にならないように）。 */
    @org.junit.jupiter.api.AfterEach
    void clearFollows() {
        String ids = Arrays.stream(Persona.values()).map(p -> Long.toString(p.userId))
                .reduce((a, b) -> a + "," + b).orElseThrow();
        new TransactionTemplate(transactionManager).executeWithoutResult(tx -> {
            em.createNativeQuery("DELETE FROM follows WHERE follower_id IN (" + ids + ") OR followed_id IN (" + ids + ")")
                    .executeUpdate();
            if (fixture != null) {
                em.createNativeQuery("DELETE FROM follows WHERE follower_id = :t OR followed_id = :t "
                                + "OR follower_id = :o OR followed_id = :o")
                        .setParameter("t", fixture.teamId()).setParameter("o", fixture.orgId()).executeUpdate();
            }
        });
    }

    @AfterAll
    static void cleanupFixture(@Autowired JdbcTemplate jdbc) {
        String ids = Arrays.stream(Persona.values()).map(p -> Long.toString(p.userId))
                .reduce((a, b) -> a + "," + b).orElseThrow();
        jdbc.update("DELETE FROM follows WHERE follower_id IN (" + ids + ") OR followed_id IN (" + ids + ")");
        jdbc.update("DELETE FROM user_roles WHERE user_id IN (" + ids + ")");
        jdbc.update("DELETE FROM memberships WHERE user_id IN (" + ids + ")");
        jdbc.update("DELETE FROM users WHERE id IN (" + ids + ")");
        jdbc.update("DELETE FROM teams WHERE slug LIKE '" + FIXTURE_SLUG_PREFIX + "%'");
        jdbc.update("DELETE FROM organizations WHERE slug LIKE '" + FIXTURE_SLUG_PREFIX + "%'");
        fixture = null;
    }

    // =====================================================================
    // AC1: 閉鎖中は誰が叩いても 403 FEATURE_GATE_001
    // =====================================================================

    @ParameterizedTest(name = "{0} × {1}")
    @MethodSource("closedCases")
    @ExtendedScopeClosed
    @DisplayName("(AC1) 閉鎖中はフォロー・サポーター系が権限あり・なし・他テナントのいずれでも403 FEATURE_GATE_001")
    void 閉鎖中はフォローとサポーターが閉じる(Endpoint endpoint, Persona persona) throws Exception {
        mockMvc.perform(build(endpoint).with(as(persona)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value(GATE_CODE));
    }

    static Stream<Arguments> closedCases() {
        return Arrays.stream(Endpoint.values())
                .filter(e -> e.closed)
                .flatMap(e -> Arrays.stream(Persona.values()).map(p -> Arguments.of(e, p)));
    }

    // =====================================================================
    // AC2・AC3: 閉鎖中も残す（チーム間フレンドの巻き込み防止）
    // =====================================================================

    @ParameterizedTest(name = "{0}")
    @MethodSource("keptCases")
    @ExtendedScopeClosed
    @DisplayName("(AC2)(AC3) 閉鎖中もチーム間フレンド系・チーム詳細は閉じず FEATURE_GATE_001 にならない（ADMIN で 200）")
    void 閉鎖中もフレンドは閉じない(Endpoint endpoint) throws Exception {
        var result = mockMvc.perform(build(endpoint).with(as(Persona.SCOPE_ADMIN))).andReturn().getResponse();
        assertThat(result.getContentAsString()).as("%s は閉鎖の門で拒否されない", endpoint).doesNotContain(GATE_CODE);
        if (endpoint.okExpected) {
            assertThat(result.getStatus()).as("%s", endpoint).isEqualTo(200);
        } else {
            // 実効権限（MANAGE_FRIEND_TEAMS）が要る EP は、試験の ADMIN では業務の認可で止まる。門に拒否されないことだけを固める。
            assertThat(result.getStatus()).as("%s は 5xx にならない", endpoint).isLessThan(500);
        }
    }

    static Stream<Arguments> keptCases() {
        return Arrays.stream(Endpoint.values()).filter(e -> !e.closed).map(Arguments::of);
    }

    @Test
    @ExtendedScopeClosed
    @DisplayName("(AC2) 閉鎖中のチーム間フォロー POST は FEATURE_GATE_001 の門で拒否されない（入力検証など業務の応答になる）")
    void 閉鎖中もチーム間フォローPOSTは門で拒否されない() throws Exception {
        // 本文なし → 400 など業務の応答。閉鎖の門が先に 403 FEATURE_GATE_001 を返さないことだけを固める。
        String body = mockMvc.perform(request(HttpMethod.POST, "/api/v1/teams/" + fixture.teamId() + "/friends/follow")
                        .contentType(MediaType.APPLICATION_JSON).content("{}").with(as(Persona.SCOPE_ADMIN)))
                .andReturn().getResponse().getContentAsString();
        assertThat(body).doesNotContain(GATE_CODE);
    }

    // =====================================================================
    // AC5: /social/follows の個人→チーム/組織だけ閉じ、個人→ユーザーは閉じない
    // =====================================================================

    @ParameterizedTest(name = "{0} × {1}")
    @MethodSource("socialFollowTeamOrgCases")
    @ExtendedScopeClosed
    @DisplayName("(AC5) 閉鎖中は /social/follows で個人→チーム・組織のフォロー・解除が403 FEATURE_GATE_001")
    void 閉鎖中は個人からチームと組織へのソーシャルフォローが閉じる(HttpMethod method, String type) throws Exception {
        long targetId = "TEAM".equals(type) ? fixture.teamId() : fixture.orgId();
        MockHttpServletRequestBuilder req = method == HttpMethod.POST
                ? request(method, "/api/v1/social/follows").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"followedType\":\"" + type + "\",\"followedId\":" + targetId + "}")
                : request(method, "/api/v1/social/follows?followedType=" + type + "&followedId=" + targetId);

        mockMvc.perform(req.with(as(Persona.OUTSIDER)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value(GATE_CODE));
    }

    static Stream<Arguments> socialFollowTeamOrgCases() {
        return Stream.of(HttpMethod.POST, HttpMethod.DELETE)
                .flatMap(m -> Stream.of("TEAM", "ORGANIZATION").map(t -> Arguments.of(m, t)));
    }

    @Test
    @ExtendedScopeClosed
    @DisplayName("(AC5) 閉鎖中も個人→ユーザーのフォローは閉じない")
    void 閉鎖中も個人からユーザーへのフォローは閉じない() throws Exception {
        mockMvc.perform(request(HttpMethod.POST, "/api/v1/social/follows").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"followedType\":\"USER\",\"followedId\":" + SCOPE_ADMIN_ID + "}")
                        .with(as(Persona.OUTSIDER)))
                .andExpect(status().isCreated());
    }

    @Test
    @DisplayName("(AC5) 開放中は /social/follows で個人→チームのフォローが従来どおり201")
    void 開放中は個人からチームへのソーシャルフォローが従来どおり() throws Exception {
        mockMvc.perform(request(HttpMethod.POST, "/api/v1/social/follows").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"followedType\":\"TEAM\",\"followedId\":" + fixture.teamId() + "}")
                        .with(as(Persona.SCOPE_MEMBER)))
                .andExpect(status().isCreated());
    }

    // =====================================================================
    // AC6: /social/follows の check・一覧は、閉鎖中は TEAM/ORGANIZATION 宛ての関係を返さない
    // =====================================================================

    @ParameterizedTest(name = "{0}")
    @org.junit.jupiter.params.provider.ValueSource(strings = {"TEAM", "ORGANIZATION"})
    @ExtendedScopeClosed
    @DisplayName("(AC6) 閉鎖中は /social/follows/check で TEAM・ORGANIZATION を問うと403 FEATURE_GATE_001")
    void 閉鎖中はチェックが閉じる(String type) throws Exception {
        long targetId = "TEAM".equals(type) ? fixture.teamId() : fixture.orgId();
        mockMvc.perform(request(HttpMethod.GET, "/api/v1/social/follows/check?followedType=" + type
                        + "&followedId=" + targetId).with(as(Persona.OUTSIDER)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value(GATE_CODE));
    }

    @Test
    @ExtendedScopeClosed
    @DisplayName("(AC6) 閉鎖中も USER 宛ての check は従来どおり200")
    void 閉鎖中もユーザー宛てのチェックは開いている() throws Exception {
        mockMvc.perform(request(HttpMethod.GET, "/api/v1/social/follows/check?followedType=USER&followedId="
                        + SCOPE_ADMIN_ID).with(as(Persona.OUTSIDER)))
                .andExpect(status().isOk());
    }

    @Test
    @ExtendedScopeClosed
    @DisplayName("(AC6) 閉鎖中の following 一覧は USER 宛てだけを返し、TEAM・ORGANIZATION 宛てを除く")
    void 閉鎖中のフォロー中一覧はユーザー宛てだけ() throws Exception {
        seedFollows();
        mockMvc.perform(request(HttpMethod.GET, "/api/v1/social/follows/following").with(as(Persona.OUTSIDER)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].followedType").value("USER"));
    }

    @Test
    @ExtendedScopeClosed
    @DisplayName("(AC6) 閉鎖中の followers 一覧は TEAM・ORGANIZATION を除き USER だけを返す")
    void 閉鎖中のフォロワー一覧はユーザーだけ() throws Exception {
        seedFollows();
        mockMvc.perform(request(HttpMethod.GET, "/api/v1/social/follows/followers").with(as(Persona.SCOPE_ADMIN)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].followerType").value("USER"));
    }

    @Test
    @DisplayName("(AC6) 開放中の following 一覧は USER・TEAM・ORGANIZATION 宛てをすべて返す（回帰）")
    void 開放中のフォロー中一覧は全部返す() throws Exception {
        seedFollows();
        mockMvc.perform(request(HttpMethod.GET, "/api/v1/social/follows/following").with(as(Persona.OUTSIDER)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(3));
    }

    @Test
    @ExtendedScopeClosed
    @DisplayName("(AC6) 閉鎖中は size=1 でも古い USER 宛てが落ちない（取得後の除外で 1 ページが欠ける不具合の根治）")
    void 閉鎖中は件数が欠けない() throws Exception {
        seedFollows();
        mockMvc.perform(request(HttpMethod.GET, "/api/v1/social/follows/following?size=1").with(as(Persona.OUTSIDER)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].followedType").value("USER"));
    }

    @Test
    @ExtendedScopeClosed
    @DisplayName("(AC6) 閉鎖中の他人の following 一覧（/users/{id}/following）も USER 宛てだけを size 分返す")
    void 閉鎖中の他人のフォロー中一覧はユーザー宛てだけ() throws Exception {
        seedFollows();
        mockMvc.perform(request(HttpMethod.GET, "/api/v1/users/" + OUTSIDER_ID + "/following?size=1")
                        .with(as(Persona.SCOPE_ADMIN)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].followedType").value("USER"));
    }

    @Test
    @ExtendedScopeClosed
    @DisplayName("(AC6) 閉鎖中の他人の followers 一覧（/users/{id}/followers）は発信が USER のものだけ")
    void 閉鎖中の他人のフォロワー一覧はユーザー発だけ() throws Exception {
        seedFollows();
        mockMvc.perform(request(HttpMethod.GET, "/api/v1/users/" + SCOPE_ADMIN_ID + "/followers")
                        .with(as(Persona.OUTSIDER)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].followerType").value("USER"));
    }

    @Test
    @DisplayName("(AC6) 開放中の他人の following / followers 一覧は TEAM・ORGANIZATION を含めて従来どおり（回帰）")
    void 開放中の他人の一覧は全部返す() throws Exception {
        seedFollows();
        mockMvc.perform(request(HttpMethod.GET, "/api/v1/users/" + OUTSIDER_ID + "/following")
                        .with(as(Persona.SCOPE_ADMIN)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.length()").value(3));
        mockMvc.perform(request(HttpMethod.GET, "/api/v1/users/" + SCOPE_ADMIN_ID + "/followers")
                        .with(as(Persona.OUTSIDER)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.length()").value(2));
    }

    // =====================================================================
    // AC8: チームの followers 一覧とサポーター数
    // =====================================================================

    @Test
    @ExtendedScopeClosed
    @DisplayName("(AC8) 閉鎖中の GET /teams/{slug}/followers は発信が TEAM（チーム間フレンド）だけ。USER 発は除く")
    void 閉鎖中のチームフォロワーはチーム発だけ() throws Exception {
        seedTeamFollowers();
        mockMvc.perform(build(Endpoint.TEAM_FOLLOWERS).with(as(Persona.SCOPE_ADMIN)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].followerType").value("TEAM"));
    }

    @Test
    @DisplayName("(AC8) 開放中の GET /teams/{slug}/followers は USER 発・TEAM 発とも返す（回帰）")
    void 開放中のチームフォロワーは全部返す() throws Exception {
        seedTeamFollowers();
        mockMvc.perform(build(Endpoint.TEAM_FOLLOWERS).with(as(Persona.SCOPE_ADMIN)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(2));
    }

    /** チームに USER 発（OUTSIDER）と TEAM 発（他テナントのチーム）のフォロワーを入れる。 */
    private void seedTeamFollowers() {
        new TransactionTemplate(transactionManager).executeWithoutResult(tx -> {
            em.createNativeQuery("DELETE FROM follows WHERE followed_type = 'TEAM' AND followed_id = :t")
                    .setParameter("t", fixture.teamId()).executeUpdate();
            insertFollow("USER", OUTSIDER_ID, "TEAM", fixture.teamId(), 2);
            insertFollow("TEAM", fixture.otherTeamId(), "TEAM", fixture.teamId(), 1);
        });
    }

    @Test
    @Order(1)
    @DisplayName("(AC8) 開放中: チーム・組織の詳細のサポーター数は実数（キャッシュを温める）")
    void 開放中のサポーター数は実数() throws Exception {
        seedSupporters();
        mockMvc.perform(build(Endpoint.TEAM_DETAIL).with(as(Persona.SCOPE_ADMIN)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.social.supporterCount").value(1));
        mockMvc.perform(request(HttpMethod.GET, "/api/v1/organizations/" + fixture.orgSlug())
                        .with(as(Persona.SCOPE_ADMIN)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.social.supporterCount").value(1));
    }

    @Test
    @Order(2)
    @ExtendedScopeClosed
    @DisplayName("(AC8) 閉鎖中: チーム・組織の詳細のサポーター数は 0（開放中に温めたキャッシュの値を返さない）")
    void 閉鎖中のサポーター数は0() throws Exception {
        seedSupporters();
        mockMvc.perform(build(Endpoint.TEAM_DETAIL).with(as(Persona.SCOPE_ADMIN)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.social.supporterCount").value(0));
        mockMvc.perform(request(HttpMethod.GET, "/api/v1/organizations/" + fixture.orgSlug())
                        .with(as(Persona.SCOPE_ADMIN)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.social.supporterCount").value(0));
    }

    /** OUTSIDER をチーム・組織の SUPPORTER として在籍させる（既存の在籍行は一度消す）。 */
    private void seedSupporters() {
        new TransactionTemplate(transactionManager).executeWithoutResult(tx -> {
            em.createNativeQuery("DELETE FROM memberships WHERE user_id = :u AND scope_id IN (:t, :o)")
                    .setParameter("u", OUTSIDER_ID).setParameter("t", fixture.teamId())
                    .setParameter("o", fixture.orgId()).executeUpdate();
            MembershipTestHelper.insertMembership(em, OUTSIDER_ID, ScopeType.TEAM, fixture.teamId(), RoleKind.SUPPORTER);
            MembershipTestHelper.insertMembership(em, OUTSIDER_ID, ScopeType.ORGANIZATION, fixture.orgId(),
                    RoleKind.SUPPORTER);
        });
    }

    /** OUTSIDER が ADMIN(USER)・チーム・組織をフォロー、チームが ADMIN をフォローする関係を直接入れる。 */
    private void seedFollows() {
        new TransactionTemplate(transactionManager).executeWithoutResult(tx -> {
            em.createNativeQuery("DELETE FROM follows WHERE follower_id IN (:u) OR followed_id IN (:u)")
                    .setParameter("u", java.util.List.of(OUTSIDER_ID, SCOPE_ADMIN_ID)).executeUpdate();
            // USER 宛てを最も古くする（新しい TEAM・ORGANIZATION が size を占めても USER が落ちないことを見る）
            insertFollow("USER", OUTSIDER_ID, "USER", SCOPE_ADMIN_ID, 3);
            insertFollow("USER", OUTSIDER_ID, "TEAM", fixture.teamId(), 2);
            insertFollow("USER", OUTSIDER_ID, "ORGANIZATION", fixture.orgId(), 1);
            insertFollow("TEAM", fixture.teamId(), "USER", SCOPE_ADMIN_ID, 0);
        });
    }

    private void insertFollow(String followerType, long followerId, String followedType, long followedId,
                              int minutesAgo) {
        em.createNativeQuery("INSERT INTO follows (follower_type, follower_id, followed_type, followed_id, created_at) "
                        + "VALUES (:ft, :fid, :tt, :tid, NOW() - INTERVAL :ago MINUTE)")
                .setParameter("ago", minutesAgo)
                .setParameter("ft", followerType).setParameter("fid", followerId)
                .setParameter("tt", followedType).setParameter("tid", followedId).executeUpdate();
    }

    // =====================================================================
    // AC7: 公開イベント（範囲外の event を読む経路）は閉鎖中 403 FEATURE_GATE_001
    // =====================================================================

    @ParameterizedTest(name = "{0} × {1}")
    @MethodSource("publicEventCases")
    @ExtendedScopeClosed
    @DisplayName("(AC7) 閉鎖中の公開イベント一覧は未ログイン・非所属・所属者のいずれでも403 FEATURE_GATE_001")
    void 閉鎖中の公開イベントは閉じる(String scope, String viewer) throws Exception {
        mockMvc.perform(publicEvents(scope, viewer)).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value(GATE_CODE));
    }

    @ParameterizedTest(name = "{0} × {1}")
    @MethodSource("publicEventCases")
    @DisplayName("(AC7) 開放中の公開イベント一覧は閉鎖の門に拒否されない（従来の応答。公開設定が無ければ404）")
    void 開放中の公開イベントは従来どおり(String scope, String viewer) throws Exception {
        var res = mockMvc.perform(publicEvents(scope, viewer)).andReturn().getResponse();
        assertThat(res.getContentAsString()).doesNotContain(GATE_CODE);
        assertThat(res.getStatus()).isIn(200, 404);
    }

    static Stream<Arguments> publicEventCases() {
        return Stream.of("TEAM", "ORG").flatMap(sc -> Stream.of("ANON", "OUTSIDER", "MEMBER")
                .map(v -> Arguments.of(sc, v)));
    }

    private MockHttpServletRequestBuilder publicEvents(String scope, String viewer) {
        String path = "TEAM".equals(scope) ? "/api/v1/public/teams/" + fixture.teamId() + "/events"
                : "/api/v1/public/organizations/" + fixture.orgSlug() + "/events";
        MockHttpServletRequestBuilder b = request(HttpMethod.GET, path);
        return switch (viewer) {
            case "OUTSIDER" -> b.with(as(Persona.OUTSIDER));
            case "MEMBER" -> b.with(as(Persona.SCOPE_MEMBER));
            default -> b;
        };
    }

    // =====================================================================
    // AC4: 開放中（フラグ ON。テスト既定）は従来どおり
    // =====================================================================

    @ParameterizedTest(name = "{0}")
    @MethodSource("closedEndpoints")
    @DisplayName("(AC4) 開放中は閉鎖対象の GET が権限ありで200（回帰）")
    void 開放中は権限ありで従来どおり(Endpoint endpoint) throws Exception {
        if (endpoint.method != HttpMethod.GET) {
            return;
        }
        mockMvc.perform(build(endpoint).with(as(Persona.SCOPE_ADMIN)))
                .andExpect(status().isOk());
    }

    static Stream<Arguments> closedEndpoints() {
        return Arrays.stream(Endpoint.values()).filter(e -> e.closed).map(Arguments::of);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("adminOnlyListEndpoints")
    @DisplayName("(AC4) 開放中は管理者向け一覧が MEMBER・非所属・他テナントADMINでは業務の認可で拒否される（FEATURE_GATE_001 ではない）")
    void 開放中は権限なしが業務認可で拒否される(Endpoint endpoint) throws Exception {
        for (Persona persona : new Persona[]{Persona.SCOPE_MEMBER, Persona.OUTSIDER, Persona.OTHER_TENANT_ADMIN}) {
            String body = mockMvc.perform(build(endpoint).with(as(persona)))
                    .andExpect(status().is4xxClientError())
                    .andReturn().getResponse().getContentAsString();
            assertThat(body).as("%s × %s", endpoint, persona).doesNotContain(GATE_CODE);
        }
    }

    static Stream<Arguments> adminOnlyListEndpoints() {
        return Stream.of(Endpoint.TEAM_SUPPORTERS, Endpoint.ORG_SUPPORTERS,
                Endpoint.TEAM_SUPPORTER_APPLICATIONS, Endpoint.ORG_SUPPORTER_APPLICATIONS).map(Arguments::of);
    }

    // =====================================================================
    // 対象 EP と認証主体
    // =====================================================================

    enum Persona {
        SCOPE_ADMIN(SCOPE_ADMIN_ID, "USER"),
        SCOPE_MEMBER(SCOPE_MEMBER_ID, "USER"),
        OUTSIDER(OUTSIDER_ID, "USER"),
        OTHER_TENANT_ADMIN(OTHER_TENANT_ADMIN_ID, "USER");

        final long userId;
        final String role;

        Persona(long userId, String role) {
            this.userId = userId;
            this.role = role;
        }
    }

    /** closed=true が閉鎖対象、false が閉鎖中も残す対象。 */
    enum Endpoint {
        TEAM_FOLLOW(HttpMethod.POST, "/api/v1/teams/{teamSlug}/follow", null, true),
        TEAM_UNFOLLOW(HttpMethod.DELETE, "/api/v1/teams/{teamSlug}/follow", null, true),
        TEAM_FOLLOW_STATUS(HttpMethod.GET, "/api/v1/teams/{teamSlug}/follow/status", null, true),
        TEAM_SUPPORTERS(HttpMethod.GET, "/api/v1/teams/{teamSlug}/supporters", null, true),
        TEAM_SUPPORTER_APPLICATIONS(HttpMethod.GET, "/api/v1/teams/{teamSlug}/supporter-applications", null, true),
        TEAM_SUPPORTER_APPROVE(HttpMethod.POST, "/api/v1/teams/{teamSlug}/supporter-applications/1/approve", null, true),
        TEAM_SUPPORTER_REJECT(HttpMethod.POST, "/api/v1/teams/{teamSlug}/supporter-applications/1/reject", null, true),
        TEAM_SUPPORTER_BULK_APPROVE(HttpMethod.POST, "/api/v1/teams/{teamSlug}/supporter-applications/bulk-approve",
                "{\"applicationIds\":[1]}", true),
        TEAM_SUPPORTER_SETTINGS_GET(HttpMethod.GET, "/api/v1/teams/{teamSlug}/supporter-settings", null, true),
        TEAM_SUPPORTER_SETTINGS_PUT(HttpMethod.PUT, "/api/v1/teams/{teamSlug}/supporter-settings",
                "{\"autoApprove\":true}", true),
        ORG_FOLLOW(HttpMethod.POST, "/api/v1/organizations/{orgSlug}/follow", null, true),
        ORG_UNFOLLOW(HttpMethod.DELETE, "/api/v1/organizations/{orgSlug}/follow", null, true),
        ORG_FOLLOW_STATUS(HttpMethod.GET, "/api/v1/organizations/{orgSlug}/follow/status", null, true),
        ORG_SUPPORTERS(HttpMethod.GET, "/api/v1/organizations/{orgSlug}/supporters", null, true),
        ORG_SUPPORTER_APPLICATIONS(HttpMethod.GET, "/api/v1/organizations/{orgSlug}/supporter-applications", null, true),
        ORG_SUPPORTER_APPROVE(HttpMethod.POST, "/api/v1/organizations/{orgSlug}/supporter-applications/1/approve", null, true),
        ORG_SUPPORTER_REJECT(HttpMethod.POST, "/api/v1/organizations/{orgSlug}/supporter-applications/1/reject", null, true),
        ORG_SUPPORTER_BULK_APPROVE(HttpMethod.POST, "/api/v1/organizations/{orgSlug}/supporter-applications/bulk-approve",
                "{\"applicationIds\":[1]}", true),
        ORG_SUPPORTER_SETTINGS_GET(HttpMethod.GET, "/api/v1/organizations/{orgSlug}/supporter-settings", null, true),
        ORG_SUPPORTER_SETTINGS_PUT(HttpMethod.PUT, "/api/v1/organizations/{orgSlug}/supporter-settings",
                "{\"autoApprove\":true}", true),
        ME_FOLLOWED_TEAMS(HttpMethod.GET, "/api/v1/users/me/followed-teams", null, true),
        TEAM_DISCLOSURE_PATCH(HttpMethod.PATCH, "/api/v1/admin/teams/{teamId}/supporter-name-disclosure",
                "{\"mode\":\"DISPLAY_NAME\",\"confirmed\":true}", true),
        ORG_DISCLOSURE_PATCH(HttpMethod.PATCH, "/api/v1/admin/organizations/{orgId}/supporter-name-disclosure",
                "{\"mode\":\"DISPLAY_NAME\",\"confirmed\":true}", true),
        TEAM_DISCLOSURE_HISTORY(HttpMethod.GET, "/api/v1/admin/teams/{teamId}/supporter-name-disclosure/history", null, true),
        ORG_DISCLOSURE_HISTORY(HttpMethod.GET, "/api/v1/admin/organizations/{orgId}/supporter-name-disclosure/history", null, true),

        // 閉鎖中も残す（チーム間フレンド。マスター裁可 2026-12-06）
        FRIENDS_LIST(HttpMethod.GET, "/api/v1/teams/{teamId}/friends", null, false, true),
        FRIENDS_PENDING(HttpMethod.GET, "/api/v1/teams/{teamId}/friends/pending", null, false, false),
        FRIENDS_INCOMING(HttpMethod.GET, "/api/v1/teams/{teamId}/friends/incoming", null, false, false),
        FRIEND_FEED(HttpMethod.GET, "/api/v1/teams/{teamId}/friend-feed", null, false, false),
        FRIEND_FOLDERS(HttpMethod.GET, "/api/v1/teams/{teamId}/friend-folders", null, false, false),
        FRIEND_FORWARD_EXPORTS(HttpMethod.GET, "/api/v1/teams/{teamId}/friend-forward-exports", null, false, false),
        TEAM_FOLLOWERS(HttpMethod.GET, "/api/v1/teams/{teamSlug}/followers", null, false, true),
        TEAM_DETAIL(HttpMethod.GET, "/api/v1/teams/{teamSlug}", null, false, true);

        final HttpMethod method;
        final String path;
        final String body;
        final boolean closed;
        /** 閉鎖中も残す EP のうち、試験の ADMIN で 200 になるもの。 */
        final boolean okExpected;

        Endpoint(HttpMethod method, String path, String body, boolean closed) {
            this(method, path, body, closed, false);
        }

        Endpoint(HttpMethod method, String path, String body, boolean closed, boolean okExpected) {
            this.method = method;
            this.path = path;
            this.body = body;
            this.closed = closed;
            this.okExpected = okExpected;
        }
    }

    // =====================================================================
    // fixture
    // =====================================================================

    private Fixture createFixture() {
        String suffix = UUID.randomUUID().toString().substring(0, 6);
        String teamSlug = FIXTURE_SLUG_PREFIX + "t-" + suffix;
        String orgSlug = FIXTURE_SLUG_PREFIX + "o-" + suffix;
        Long teamId = TeamOrgFixtureHelper.insertTeam(em, "A34閉鎖 対象チーム", teamSlug);
        Long orgId = TeamOrgFixtureHelper.insertOrganization(em, "A34閉鎖 対象組織", orgSlug);
        Long otherTeamId = TeamOrgFixtureHelper.insertTeam(em, "A34閉鎖 他テナントチーム",
                FIXTURE_SLUG_PREFIX + "ot-" + suffix);
        Long otherOrgId = TeamOrgFixtureHelper.insertOrganization(em, "A34閉鎖 他テナント組織",
                FIXTURE_SLUG_PREFIX + "oo-" + suffix);
        for (long id : new long[]{SCOPE_ADMIN_ID, SCOPE_MEMBER_ID, OUTSIDER_ID, OTHER_TENANT_ADMIN_ID}) {
            MembershipTestHelper.insertActiveUser(em, id);
        }
        insertAdmin(SCOPE_ADMIN_ID, teamId, orgId);
        MembershipTestHelper.insertMembership(em, SCOPE_MEMBER_ID, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, SCOPE_MEMBER_ID, ScopeType.ORGANIZATION, orgId, RoleKind.MEMBER);
        insertAdmin(OTHER_TENANT_ADMIN_ID, otherTeamId, otherOrgId);
        return new Fixture(teamId, teamSlug, orgId, orgSlug, otherTeamId);
    }

    private void insertAdmin(long userId, Long teamId, Long orgId) {
        MembershipTestHelper.insertMembership(em, userId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, userId, ScopeType.ORGANIZATION, orgId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, userId, "ADMIN", teamId, null);
        MembershipTestHelper.insertUserRole(em, userId, "ADMIN", null, orgId);
    }

    private boolean rowExists(String table, Long id) {
        Number n = (Number) em.createNativeQuery("SELECT COUNT(*) FROM " + table + " WHERE id = :id")
                .setParameter("id", id).getSingleResult();
        return n.longValue() > 0;
    }

    private static RequestPostProcessor as(Persona persona) {
        return user(Long.toString(persona.userId)).roles(persona.role);
    }

    private static MockHttpServletRequestBuilder build(Endpoint endpoint) {
        String path = endpoint.path
                .replace("{teamSlug}", fixture.teamSlug())
                .replace("{teamId}", String.valueOf(fixture.teamId()))
                .replace("{orgSlug}", fixture.orgSlug())
                .replace("{orgId}", String.valueOf(fixture.orgId()));
        MockHttpServletRequestBuilder builder = request(endpoint.method, path);
        if (endpoint.body != null) {
            builder = builder.contentType(MediaType.APPLICATION_JSON).content(endpoint.body);
        }
        return builder;
    }

    private record Fixture(Long teamId, String teamSlug, Long orgId, String orgSlug, Long otherTeamId) {
    }
}
