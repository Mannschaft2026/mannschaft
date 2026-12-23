package com.mannschaft.app.seal;

import com.mannschaft.app.auth.service.AuthTokenService;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.seal.dto.StampRequest;
import com.mannschaft.app.seal.entity.ElectronicSealEntity;
import com.mannschaft.app.seal.repository.ElectronicSealRepository;
import com.mannschaft.app.seal.service.SealStampService;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.ExtendedScopeClosed;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.repository.UserRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static com.mannschaft.app.support.JsonLongIdMatchers.longId;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.everyItem;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 電子印鑑の自己スコープ契約テスト（先行リリース 陣 A4-5 T0。AC-3a〜3c）。
 *
 * <p>マスター裁可（2026-12-17 Q1）で、回覧板の押印に要る「自分の印鑑の一覧」と「印鑑の再生成」だけを
 * 範囲内へ編入した（{@code SealController#listSeals}・{@code #regenerateSeals}）。本 IT は次を実 DB・
 * 実フィルタチェーン（JWT）で固定する。</p>
 * <ul>
 *   <li>AC-3a: 閉鎖中も本人は一覧・再生成ができる（初回生成・既存の再生成の両方）。</li>
 *   <li>AC-3b: 閉鎖中、SealController の残り 6 メソッド・{@code SealStampController} の 5 本・
 *       {@code SealAdminController} の 2 本は 403 {@code FEATURE_GATE_001}。開放中は従来の業務応答。</li>
 *   <li>AC-3c（IDOR）: 開放中・閉鎖中とも、他人（同じチーム・他テナント・存在しない ID）の userId は
 *       同じ 403 {@code COMMON_002} で印鑑を作らない。未認証は 401。</li>
 * </ul>
 */
@AutoConfigureMockMvc
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("電子印鑑 自己スコープ契約テスト（先行リリース 陣 A4-5 T0）")
class SealSelfScopeContractIT extends AbstractMySqlIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private AuthTokenService tokens;

    @Autowired
    private UserRepository users;

    @Autowired
    private ElectronicSealRepository sealRepository;

    @Autowired
    private SealStampService sealStampService;

    /** 基底が Mock 化している Valkey。再生成の回数制限のケースだけ実カウンタで INCR を再現する。 */
    @Autowired
    private StringRedisTemplate redisTemplate;

    @PersistenceContext
    private EntityManager em;

    /** 本人（チーム A のメンバー）。 */
    private Long meId;
    /** 同じチーム A のメンバー（権限なし: 他人の印鑑）。 */
    private Long teammateId;
    /** 他テナント（組織 B 配下のチーム B のメンバー）。 */
    private Long otherTenantId;
    /** 運営（SYSTEM_ADMIN）。SealAdminController の閉鎖確認に使う。 */
    private Long systemAdminId;

    @BeforeEach
    void setUp() {
        String uniq = Long.toString(System.nanoTime(), 36);
        meId = user("山田", "太郎");
        teammateId = user("佐藤", "花子");
        otherTenantId = user("鈴木", "一郎");
        systemAdminId = user("運営", "管理");

        Long teamA = TeamOrgFixtureHelper.insertTeam(em, "SEALSELF チームA", "sealself-a-" + uniq);
        Long orgB = TeamOrgFixtureHelper.insertOrganization(em, "SEALSELF 組織B", "sealself-ob-" + uniq);
        Long teamB = TeamOrgFixtureHelper.insertTeam(em, "SEALSELF チームB", "sealself-b-" + uniq);
        TeamOrgFixtureHelper.insertTeamOrgMembership(em, teamB, orgB, "ACTIVE", LocalDateTime.now());
        MembershipTestHelper.insertMembership(em, meId, ScopeType.TEAM, teamA, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, teammateId, ScopeType.TEAM, teamA, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, otherTenantId, ScopeType.TEAM, teamB, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, systemAdminId, "SYSTEM_ADMIN", null, null);
        em.flush();
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-3a 閉鎖中も本人は一覧・再生成ができる
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @ExtendedScopeClosed
    @DisplayName("AC-3a 閉鎖中の本人（権限あり）")
    class ClosedOwner {

        @Test
        @DisplayName("AC-3a-1 一覧は 200 で自分の印鑑だけを返す（同じチームの他人の印鑑は混ざらない）")
        void 一覧は自分の印鑑だけ() throws Exception {
            Long mine = seal(meId, SealVariant.LAST_NAME, "山田");
            seal(teammateId, SealVariant.LAST_NAME, "佐藤");

            mockMvc.perform(get("/api/v1/users/{userId}/seals", meId).header("Authorization", bearer(meId)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.length()").value(1))
                    .andExpect(jsonPath("$.data[0].sealId", longId(mine)))
                    .andExpect(jsonPath("$.data[*].userId", everyItem(longId(meId))));
        }

        @Test
        @DisplayName("AC-3a-2 印鑑 0 件で再生成すると、登録氏名から 3 種（姓・フルネーム・名）を初回生成して 200")
        void 初回生成() throws Exception {
            mockMvc.perform(post("/api/v1/users/{userId}/seals/regenerate", meId).header("Authorization", bearer(meId)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.length()").value(3))
                    .andExpect(jsonPath("$.data[*].variant", containsInAnyOrder("LAST_NAME", "FULL_NAME", "FIRST_NAME")))
                    .andExpect(jsonPath("$.data[*].displayText", containsInAnyOrder("山田", "山田太郎", "太郎")));

            em.flush();
            em.clear();
            assertThat(sealRepository.findByUserIdOrderByCreatedAtAsc(meId)).hasSize(3);
        }

        @Test
        @DisplayName("AC-3a-3 既存の印鑑があれば同じ印鑑を再生成して 200（ID は保ち、世代番号が上がる。件数は増えない）")
        void 既存の再生成() throws Exception {
            Long mine = seal(meId, SealVariant.FULL_NAME, "山田太郎");

            mockMvc.perform(post("/api/v1/users/{userId}/seals/regenerate", meId).header("Authorization", bearer(meId)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.length()").value(1))
                    .andExpect(jsonPath("$.data[0].sealId", longId(mine)))
                    .andExpect(jsonPath("$.data[0].generationVersion").value(2));
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-3b 閉鎖中、範囲外のメソッドは閉鎖で拒否する
    // ═════════════════════════════════════════════════════════════════════

    /**
     * AC-3b のケース（ケース ID・メソッド・パス・本文・SYSTEM_ADMIN で叩くか・開放中に期待する業務の成功ステータス）。
     * {me}・{seal}・{stamp}（本人の押印ログ）は実行時に置き換える。
     */
    static Stream<Arguments> closedEndpoints() {
        String scopeDefaults = "{\"defaults\":[{\"scopeType\":\"DEFAULT\",\"scopeId\":null,\"variant\":\"LAST_NAME\"}]}";
        return Stream.of(
                Arguments.of("3b-01 SealController#getScopeDefaults", HttpMethod.GET, "/api/v1/users/{me}/seals/scope-defaults", null, false, 200),
                Arguments.of("3b-02 SealController#updateScopeDefaults", HttpMethod.PUT, "/api/v1/users/{me}/seals/scope-defaults", scopeDefaults, false, 200),
                Arguments.of("3b-03 SealController#getSeal", HttpMethod.GET, "/api/v1/users/{me}/seals/{seal}", null, false, 200),
                Arguments.of("3b-04 SealController#createSeal", HttpMethod.POST, "/api/v1/users/{me}/seals",
                        "{\"variant\":\"FIRST_NAME\",\"displayText\":\"他人名\"}", false, 201),
                Arguments.of("3b-05 SealController#updateSeal", HttpMethod.PUT, "/api/v1/users/{me}/seals/{seal}",
                        "{\"displayText\":\"他人名\"}", false, 200),
                Arguments.of("3b-06 SealController#deleteSeal", HttpMethod.DELETE, "/api/v1/users/{me}/seals/{seal}", null, false, 204),
                Arguments.of("3b-07 SealStampController#listStamps", HttpMethod.GET, "/api/v1/users/{me}/stamps", null, false, 200),
                Arguments.of("3b-08 SealStampController#stamp", HttpMethod.POST, "/api/v1/users/{me}/stamps",
                        "{\"sealId\":{seal},\"targetType\":\"CHART\",\"targetId\":1}", false, 201),
                Arguments.of("3b-09 SealStampController#revokeStamp", HttpMethod.POST, "/api/v1/users/{me}/stamps/{stamp}/revoke", null, false, 200),
                Arguments.of("3b-10 SealStampController#verifyStamp", HttpMethod.GET, "/api/v1/users/{me}/stamps/{stamp}/verify", null, false, 200),
                Arguments.of("3b-11 SealStampController#setScopeDefault", HttpMethod.POST, "/api/v1/users/{me}/stamps/scope-defaults",
                        "{\"scopeType\":\"DEFAULT\",\"scopeId\":null,\"sealId\":{seal}}", false, 200),
                Arguments.of("3b-12 SealAdminController#listAllSeals", HttpMethod.GET, "/api/v1/admin/seals", null, true, 200),
                Arguments.of("3b-13 SealAdminController#regenerateAll", HttpMethod.POST, "/api/v1/admin/seals/regenerate", null, true, 200));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("closedEndpoints")
    @ExtendedScopeClosed
    @DisplayName("AC-3b 閉鎖中、範囲外の印鑑 API は本人（運営 API は SYSTEM_ADMIN）でも 403 FEATURE_GATE_001 で、印鑑は変わらない")
    void 閉鎖中は範囲外メソッドを拒否する(String caseId, HttpMethod method, String path, String body, boolean asAdmin,
            int openStatus) throws Exception {
        Long mine = seal(meId, SealVariant.LAST_NAME, "山田");
        Long stamp = stampLog(mine);
        Long actor = asAdmin ? systemAdminId : meId;

        perform(method, path, body, mine, stamp, bearer(actor, asAdmin))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("FEATURE_GATE_001"));

        em.flush();
        em.clear();
        List<ElectronicSealEntity> after = sealRepository.findByUserIdOrderByCreatedAtAsc(meId);
        assertThat(after).as("%s: 閉鎖で拒否した要求は印鑑を作らず・変えず・消さない", caseId).hasSize(1);
        assertThat(after.get(0).getDisplayText()).isEqualTo("山田");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("closedEndpoints")
    @DisplayName("AC-3b（開放中の対照）範囲外の印鑑 API は本人（運営 API は SYSTEM_ADMIN）なら従来どおり業務として成功する（ケースごとの期待ステータス）")
    void 開放中は閉鎖で拒否しない(String caseId, HttpMethod method, String path, String body, boolean asAdmin,
            int openStatus) throws Exception {
        Long mine = seal(meId, SealVariant.LAST_NAME, "山田");
        Long stamp = stampLog(mine);
        Long actor = asAdmin ? systemAdminId : meId;

        perform(method, path, body, mine, stamp, bearer(actor, asAdmin))
                .andExpect(status().is(openStatus))
                .andExpect(content().string(not(containsString("FEATURE_GATE_001"))));
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-3c IDOR（権限なし・他テナント・未認証）。開放中・閉鎖中とも同じ
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @ExtendedScopeClosed
    @DisplayName("AC-3c 閉鎖中の他人・他テナント・未認証")
    class ClosedIdor {

        @Test
        @DisplayName("AC-3c-1 同じチームの他人の印鑑一覧は 403 COMMON_002")
        void 同じチームの他人の一覧() throws Exception {
            assertForeignListRejected(teammateId);
        }

        @Test
        @DisplayName("AC-3c-2 他テナントの利用者の印鑑一覧も 403 COMMON_002（存在しない userId と同じ応答）")
        void 他テナントの一覧() throws Exception {
            assertForeignListRejected(otherTenantId);
            assertForeignListRejected(Long.MAX_VALUE - 7);
        }

        @Test
        @DisplayName("AC-3c-3 他人・他テナントの userId で再生成しても 403 COMMON_002 で、印鑑は作られない")
        void 他人の再生成() throws Exception {
            assertForeignRegenerateRejected(teammateId);
            assertForeignRegenerateRejected(otherTenantId);
        }

        @Test
        @DisplayName("AC-3c-4 未認証は一覧・再生成とも 401")
        void 未認証() throws Exception {
            assertUnauthenticated();
        }
    }

    @Nested
    @DisplayName("AC-3c 開放中の他人・他テナント・未認証（閉鎖の有無で認可は変わらない）")
    class OpenIdor {

        @Test
        @DisplayName("AC-3c-5 開放中も本人は一覧・再生成ができる")
        void 本人() throws Exception {
            mockMvc.perform(get("/api/v1/users/{userId}/seals", meId).header("Authorization", bearer(meId)))
                    .andExpect(status().isOk());
            mockMvc.perform(post("/api/v1/users/{userId}/seals/regenerate", meId).header("Authorization", bearer(meId)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.length()").value(3));
        }

        @Test
        @DisplayName("AC-3c-6 開放中も他人・他テナントの一覧・再生成は 403 COMMON_002 で、印鑑は作られない")
        void 他人() throws Exception {
            assertForeignListRejected(teammateId);
            assertForeignListRejected(otherTenantId);
            assertForeignRegenerateRejected(teammateId);
            assertForeignRegenerateRejected(otherTenantId);
        }

        @Test
        @DisplayName("AC-3c-7 開放中も未認証は 401")
        void 未認証() throws Exception {
            assertUnauthenticated();
        }
    }

    // ─────────────────────────────────────────────────────────────────────

    // ═════════════════════════════════════════════════════════════════════
    // 陣 A4-5 T9: 再生成の回数制限（F05.3「1 時間に 3 回まで」）と氏名なしの再生成（AC-3n）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @ExtendedScopeClosed
    @DisplayName("A4-5 T9 閉鎖中の再生成（回数制限・氏名なし）")
    @SuppressWarnings({"unchecked", "rawtypes"})
    class ClosedRegenerateLimit {

        /** 実キー "mannschaft:rate:{zone}:{主体}:{窓の開始秒}" を窓の開始秒を外して数える（時の境目で不安定にしない）。 */
        private void countRateLimitByKey() {
            Map<String, AtomicLong> counters = new ConcurrentHashMap<>();
            when(redisTemplate.execute(any(RedisScript.class), anyList(), anyString()))
                    .thenAnswer(inv -> {
                        String redisKey = (String) ((List<?>) inv.getArgument(1)).get(0);
                        String counterKey = redisKey.substring(0, redisKey.lastIndexOf(':'));
                        return counters.computeIfAbsent(counterKey, k -> new AtomicLong()).incrementAndGet();
                    });
        }

        private ResultActions regenerate(Long target, Long actor) throws Exception {
            return mockMvc.perform(post("/api/v1/users/{userId}/seals/regenerate", target)
                    .header("Authorization", bearer(actor)));
        }

        @Test
        @DisplayName("T9-RL-1 本人の再生成は 1 時間に 3 回まで 200、4 回目は 429 SEAL_011（Retry-After 付き）で印鑑を変えない")
        void 再生成は1時間3回まで() throws Exception {
            countRateLimitByKey();
            seal(meId, SealVariant.FULL_NAME, "山田太郎");
            for (int i = 1; i <= 3; i++) {
                regenerate(meId, meId).andExpect(status().isOk());
            }
            em.flush();
            em.clear();
            List<String> before = sealSnapshot(meId);

            regenerate(meId, meId)
                    .andExpect(status().isTooManyRequests())
                    .andExpect(jsonPath("$.error.code").value("SEAL_011"))
                    .andExpect(result -> assertThat(result.getResponse().getHeader("Retry-After")).isNotNull());

            em.flush();
            em.clear();
            assertThat(sealSnapshot(meId)).isEqualTo(before);
        }

        @Test
        @DisplayName("T9-RL-2 他人の枠は別。他人の userId への再生成（403）は本人の枠を消費しない")
        void 枠は利用者ごと() throws Exception {
            countRateLimitByKey();
            for (int i = 1; i <= 5; i++) {
                regenerate(teammateId, meId).andExpect(status().isForbidden());
            }
            for (int i = 1; i <= 3; i++) {
                regenerate(meId, meId).andExpect(status().isOk());
                regenerate(teammateId, teammateId).andExpect(status().isOk());
            }
            regenerate(meId, meId).andExpect(status().isTooManyRequests());
        }

        @Test
        @DisplayName("AC-3n 既存印鑑 0 件で氏名が空の利用者が再生成すると、[] が 200（エラーにしない）")
        void 氏名なしの再生成は空配列() throws Exception {
            Long nameless = user("", "");
            em.flush();

            regenerate(nameless, nameless)
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.length()").value(0));
        }
    }

    private void assertForeignListRejected(Long target) throws Exception {
        if (users.existsById(target)) {
            seal(target, SealVariant.LAST_NAME, "他人");
        }
        mockMvc.perform(get("/api/v1/users/{userId}/seals", target).header("Authorization", bearer(meId)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("COMMON_002"))
                .andExpect(jsonPath("$.data").doesNotExist());
    }

    private void assertForeignRegenerateRejected(Long target) throws Exception {
        em.flush();
        em.clear();
        List<String> before = sealSnapshot(target);
        mockMvc.perform(post("/api/v1/users/{userId}/seals/regenerate", target).header("Authorization", bearer(meId)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("COMMON_002"));
        em.flush();
        em.clear();
        assertThat(sealSnapshot(target))
                .as("他人（%d）の印鑑は作られず、再生成もされない（件数・世代番号が変わらない）", target)
                .isEqualTo(before);
    }

    private List<String> sealSnapshot(Long userId) {
        return sealRepository.findByUserIdOrderByCreatedAtAsc(userId).stream()
                .map(s -> s.getId() + ":" + s.getVariant() + ":" + s.getGenerationVersion())
                .toList();
    }

    private void assertUnauthenticated() throws Exception {
        mockMvc.perform(get("/api/v1/users/{userId}/seals", meId))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(post("/api/v1/users/{userId}/seals/regenerate", meId))
                .andExpect(status().isUnauthorized());
        em.flush();
        em.clear();
        assertThat(sealRepository.findByUserIdOrderByCreatedAtAsc(meId)).isEmpty();
    }

    private ResultActions perform(HttpMethod method, String path, String body, Long sealId, Long stampLogId,
            String bearer) throws Exception {
        String resolved = path.replace("{me}", meId.toString()).replace("{seal}", sealId.toString())
                .replace("{stamp}", stampLogId.toString());
        MockHttpServletRequestBuilder builder = request(method, resolved).header("Authorization", bearer);
        if (body != null) {
            builder = builder.contentType(MediaType.APPLICATION_JSON).content(body.replace("{seal}", sealId.toString()));
        }
        return mockMvc.perform(builder).andExpect(status().is(not(500)));
    }

    private String bearer(Long userId) {
        return bearer(userId, false);
    }

    private String bearer(Long userId, boolean systemAdmin) {
        return "Bearer " + tokens.issueAccessToken(userId,
                systemAdmin ? List.of("MEMBER", "SYSTEM_ADMIN") : List.of("MEMBER"));
    }

    private Long user(String lastName, String firstName) {
        return users.save(UserEntity.builder().email("sealself-" + UUID.randomUUID() + "@example.com")
                .lastName(lastName).firstName(firstName).displayName(lastName + firstName).isSearchable(false)
                .status(UserEntity.UserStatus.ACTIVE).locale("ja").timezone("Asia/Tokyo").build()).getId();
    }

    /** 本人の押印ログを 1 件作る（取消・検証のケースが業務として成功する対象。閉鎖は Controller だけなので Service は使える）。 */
    private Long stampLog(Long sealId) {
        return sealStampService.stamp(meId, new StampRequest(sealId, "CHART", 1L, null)).getId();
    }

    private Long seal(Long userId, SealVariant variant, String displayText) {
        return sealRepository.saveAndFlush(ElectronicSealEntity.builder()
                .userId(userId).variant(variant).displayText(displayText)
                .svgData("<svg/>").sealHash("h-" + UUID.randomUUID().toString().substring(0, 16))
                .build()).getId();
    }
}
