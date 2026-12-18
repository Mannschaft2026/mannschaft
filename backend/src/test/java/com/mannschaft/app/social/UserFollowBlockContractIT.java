package com.mannschaft.app.social;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.service.UserEligibilityQueryService;
import com.mannschaft.app.auth.service.UserRowLockService;
import com.mannschaft.app.social.entity.FollowEntity;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.user.entity.UserBlockEntity;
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
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * CMP-261008-1704 試練（PR-A / BE①）: USER→USER フォロー・ブロック・follow-state の API 契約。
 *
 * <p>正本は軍議案 §2.3 / §2.4 と AC-14・AC-15・AC-15b・AC-22・AC-22c・AC-44・AC-45、および「マスター御裁可（最終）」2
 * （相手にブロックされている場合の POST フォローは、存在しない ID と同じ 404 に揃える。自分が相手をブロックしている場合は 403）。
 * 自己スコープ契約（UserFollowController#getFollowState）: follow-state の応答は閲覧者自身と相手の関係だけで、
 * 無効・不存在・どちら向きのブロックは本文がバイト単位で同一の 200 UNAVAILABLE に畳まれ、他人の関係には到達できない
 * （{@code FollowState} の unavailableIsIndistinguishable / thirdPartyFollowNotReflected で固定）。
 * 有効の定義は §1.3（status = ACTIVE かつ deleted_at IS NULL。{@link UserRowLockService#lockAll} の ACTIVE と同一）。</p>
 */
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261008-1704 USER フォロー・ブロック・follow-state 契約（試練）")
class UserFollowBlockContractIT extends AbstractMySqlIntegrationTest {

    private static final String FOLLOWS = "/api/v1/social/follows";
    private static final String BLOCKS = "/api/v1/users/blocks";
    private static final String FOLLOW_STATE = "/api/v1/users/{userId}/follow-state";
    private static final long MISSING_ID = 987_654_321_987L;

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private ObjectMapper objectMapper;
    @Autowired
    private UserRowLockService userRowLockService;
    @Autowired
    private UserEligibilityQueryService userEligibilityQueryService;
    @PersistenceContext
    private EntityManager em;

    private String key;
    private Long a;
    private Long f;
    private Long other;

    @BeforeEach
    void setUp() {
        key = UUID.randomUUID().toString().substring(0, 8);
        a = saveUser("author", UserEntity.UserStatus.ACTIVE);
        f = saveUser("follower", UserEntity.UserStatus.ACTIVE);
        other = saveUser("other", UserEntity.UserStatus.ACTIVE);
        em.flush();
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-14 / AC-15 / AC-15b ブロック
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("ブロックとフォロー")
    class BlockAndFollow {

        @Test
        @DisplayName("AC-14: ブロックが成立すると両方向の USER→USER フォローが消え、TEAM のフォローと無関係な USER のフォローは残る")
        void ac14_ブロックで両方向のフォローが消える() throws Exception {
            follow(FollowerType.USER, f, FollowerType.USER, a);
            follow(FollowerType.USER, a, FollowerType.USER, f);
            follow(FollowerType.USER, f, FollowerType.TEAM, a);      // 数値 ID が A と同じチームへのフォロー
            follow(FollowerType.TEAM, f, FollowerType.USER, a);      // 数値 ID が F と同じチームから A へ
            follow(FollowerType.USER, f, FollowerType.USER, other);  // 無関係
            follow(FollowerType.USER, other, FollowerType.USER, a);  // 無関係
            em.flush();

            assertThat(status(block(a, f))).isEqualTo(201);
            em.flush();
            em.clear();

            assertThat(countFollow(FollowerType.USER, f, FollowerType.USER, a)).isZero();
            assertThat(countFollow(FollowerType.USER, a, FollowerType.USER, f)).isZero();
            assertThat(countFollow(FollowerType.USER, f, FollowerType.TEAM, a)).isEqualTo(1);
            assertThat(countFollow(FollowerType.TEAM, f, FollowerType.USER, a)).isEqualTo(1);
            assertThat(countFollow(FollowerType.USER, f, FollowerType.USER, other)).isEqualTo(1);
            assertThat(countFollow(FollowerType.USER, other, FollowerType.USER, a)).isEqualTo(1);
        }

        @Test
        @DisplayName("AC-15（御裁可2）: 自分が相手をブロックしている場合のフォローは 403 で、フォロー行は作られない")
        void ac15_自分がブロックしている相手へのフォローは403() throws Exception {
            em.persist(UserBlockEntity.builder().blockerId(f).blockedId(a).build());
            em.flush();

            assertThat(status(followUser(f, a))).isEqualTo(403);
            assertThat(countFollow(FollowerType.USER, f, FollowerType.USER, a)).isZero();
        }

        @Test
        @DisplayName("AC-15（御裁可2）: 相手にブロックされている場合のフォローは、存在しない ID と同じ 404（本文も一致）で、フォロー行は作られない")
        void ac15_相手にブロックされているときは不存在と同じ404() throws Exception {
            em.persist(UserBlockEntity.builder().blockerId(a).blockedId(f).build());
            em.flush();

            MvcResult blocked = followUser(f, a);
            MvcResult missing = followUser(f, MISSING_ID);

            assertThat(status(missing)).as("前提: 存在しない ID は 404").isEqualTo(404);
            assertThat(status(blocked)).isEqualTo(404);
            assertThat(normalizedBody(blocked)).isEqualTo(normalizedBody(missing));
            assertThat(countFollow(FollowerType.USER, f, FollowerType.USER, a)).isZero();
        }

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"WITHDRAWAL_REQUESTED", "FROZEN", "ARCHIVED", "MISSING"})
        @DisplayName("AC-15b（殿の補正 中2）: 有効でない相手へのブロックは 404 で、user_blocks も follows も変わらない")
        void ac15b_有効でない相手へのブロックは404(String state) throws Exception {
            Long target = state.equals("MISSING") ? MISSING_ID : f;
            follow(FollowerType.USER, f, FollowerType.USER, a);
            em.flush();
            switch (state) {
                case "WITHDRAWAL_REQUESTED" -> updateUser("UPDATE users SET deleted_at = NOW() WHERE id = :id", f);
                case "FROZEN" -> updateUser("UPDATE users SET status = 'FROZEN' WHERE id = :id", f);
                case "ARCHIVED" -> updateUser("UPDATE users SET status = 'ARCHIVED' WHERE id = :id", f);
                default -> { }
            }

            assertThat(status(block(a, target))).isEqualTo(404);
            em.flush();
            em.clear();
            assertThat(countBlocks(a)).isZero();
            assertThat(countFollow(FollowerType.USER, f, FollowerType.USER, a)).isEqualTo(1);
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-22 / AC-22c / AC-45 フォロー先の有効性・入力
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("フォロー先の有効性")
    class FollowTargetEligibility {

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"WITHDRAWAL_REQUESTED", "ANONYMIZED", "FROZEN", "ARCHIVED", "MISSING"})
        @DisplayName("AC-22: 退会申請中・匿名化済み・凍結・ARCHIVED・存在しない相手へのフォローは 404 で、フォロー行は作られない")
        void ac22_有効でない相手へのフォローは404(String state) throws Exception {
            Long target = state.equals("MISSING") ? MISSING_ID : a;
            switch (state) {
                case "WITHDRAWAL_REQUESTED" -> updateUser("UPDATE users SET deleted_at = NOW() WHERE id = :id", a);
                case "ANONYMIZED" -> updateUser("UPDATE users SET deleted_at = NOW(), status = 'ARCHIVED', "
                        + "last_name = '退会済み', first_name = 'ユーザー' WHERE id = :id", a);
                case "FROZEN" -> updateUser("UPDATE users SET status = 'FROZEN' WHERE id = :id", a);
                case "ARCHIVED" -> updateUser("UPDATE users SET status = 'ARCHIVED' WHERE id = :id", a);
                default -> { }
            }

            assertThat(status(followUser(f, target))).isEqualTo(404);
            assertThat(countFollow(FollowerType.USER, f, FollowerType.USER, target)).isZero();
        }

        @Test
        @DisplayName("AC-22（対照）: 有効な相手へのフォローは 201 で、重複は 409")
        void ac22_有効な相手は201() throws Exception {
            assertThat(status(followUser(f, a))).isEqualTo(201);
            assertThat(status(followUser(f, a))).isEqualTo(409);
            assertThat(countFollow(FollowerType.USER, f, FollowerType.USER, a)).isEqualTo(1);
        }

        @Test
        @DisplayName("AC-22c: UserEligibilityQueryService の有効集合が、UserStatus 全 7 値 × deleted_at 有無で lockAll の ACTIVE と一致する")
        void ac22c_有効の定義の一致() {
            Map<Long, String> cases = new LinkedHashMap<>();
            for (UserEntity.UserStatus st : UserEntity.UserStatus.values()) {
                for (boolean deleted : new boolean[] {false, true}) {
                    Long id = saveUser("m-" + st.name().toLowerCase() + "-" + deleted, st);
                    em.flush();
                    if (deleted) {
                        em.createNativeQuery("UPDATE users SET deleted_at = NOW() WHERE id = :id")
                                .setParameter("id", id).executeUpdate();
                    }
                    cases.put(id, st + "/deleted=" + deleted);
                }
            }
            em.flush();
            em.clear();
            assertThat(cases).hasSize(UserEntity.UserStatus.values().length * 2);

            Set<Long> lockActive = new HashSet<>();
            for (Map.Entry<Long, UserRowLockService.UserState> e
                    : userRowLockService.lockAll(cases.keySet().toArray(Long[]::new)).entrySet()) {
                if (e.getValue() == UserRowLockService.UserState.ACTIVE) {
                    lockActive.add(e.getKey());
                }
            }
            List<Long> ids = new ArrayList<>(cases.keySet());
            ids.add(MISSING_ID);

            assertThat(userEligibilityQueryService.findEligibleUserIds(ids))
                    .as("表: " + cases).containsExactlyInAnyOrderElementsOf(lockActive);
            assertThat(lockActive).as("ACTIVE かつ未削除の 1 件だけが有効").hasSize(1);
        }

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = {"ORGANIZATION", "SOCIAL_PROFILE", "NO_SUCH_TYPE"})
        @DisplayName("AC-45: 未対応の followedType は 400（500 にしない）")
        void ac45_未対応の種別は400(String type) throws Exception {
            MvcResult result = mockMvc.perform(post(FOLLOWS).with(user(f.toString()))
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(objectMapper.writeValueAsString(Map.of("followedType", type, "followedId", a))))
                    .andReturn();
            assertThat(status(result)).isEqualTo(400);
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-44 follow-state
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("follow-state")
    class FollowState {

        @Test
        @DisplayName("AC-44: 自分自身は SELF")
        void self() throws Exception {
            JsonNode data = okState(f, f);
            assertState(data, false, false, "SELF");
        }

        @Test
        @DisplayName("AC-44: 閲覧者が SYSTEM_ADMIN なら PLATFORM_ACCOUNT")
        void platformAccount() throws Exception {
            Long sys = saveUser("sys", UserEntity.UserStatus.ACTIVE);
            MembershipTestHelper.insertUserRole(em, sys, "SYSTEM_ADMIN", null, null);
            em.flush();

            MvcResult result = mockMvc.perform(get(FOLLOW_STATE, a)
                    .with(user(sys.toString()).roles("SYSTEM_ADMIN"))).andReturn();
            assertThat(status(result)).isEqualTo(200);
            assertState(objectMapper.readTree(result.getResponse().getContentAsString()).path("data"),
                    false, false, "PLATFORM_ACCOUNT");
        }

        @Test
        @DisplayName("AC-44: 通常は following が実際の値・canFollow=true・reason=null")
        void normal() throws Exception {
            assertState(okState(f, a), false, true, null);
            follow(FollowerType.USER, f, FollowerType.USER, a);
            em.flush();
            assertState(okState(f, a), true, true, null);
        }

        @Test
        @DisplayName("AC-44: 存在しない・退会申請中・匿名化済み・凍結・どちら向きのブロックは、どれも 200 UNAVAILABLE で本文がバイト単位で一致する。フォロー行が残る凍結者でも following=false")
        void unavailableIsIndistinguishable() throws Exception {
            Long w1 = saveUser("w1", UserEntity.UserStatus.ACTIVE);
            Long w2 = saveUser("w2", UserEntity.UserStatus.ACTIVE);
            Long z = saveUser("z", UserEntity.UserStatus.ACTIVE);
            Long blockedByMe = saveUser("blocked-by-me", UserEntity.UserStatus.ACTIVE);
            Long blocksMe = saveUser("blocks-me", UserEntity.UserStatus.ACTIVE);
            em.flush();
            follow(FollowerType.USER, f, FollowerType.USER, z);
            follow(FollowerType.USER, f, FollowerType.USER, w1);
            em.persist(UserBlockEntity.builder().blockerId(f).blockedId(blockedByMe).build());
            em.persist(UserBlockEntity.builder().blockerId(blocksMe).blockedId(f).build());
            em.flush();
            updateUser("UPDATE users SET deleted_at = NOW() WHERE id = :id", w1);
            updateUser("UPDATE users SET deleted_at = NOW(), status = 'ARCHIVED' WHERE id = :id", w2);
            updateUser("UPDATE users SET status = 'FROZEN' WHERE id = :id", z);

            List<String> bodies = new ArrayList<>();
            for (Long target : List.of(MISSING_ID, w1, w2, z, blockedByMe, blocksMe)) {
                MvcResult result = mockMvc.perform(get(FOLLOW_STATE, target).with(user(f.toString()))).andReturn();
                assertThat(status(result)).as("target " + target).isEqualTo(200);
                bodies.add(result.getResponse().getContentAsString());
            }
            assertThat(new HashSet<>(bodies)).as("本文が完全一致: " + bodies).hasSize(1);
            assertState(objectMapper.readTree(bodies.get(0)).path("data"), false, false, "UNAVAILABLE");
        }

        @Test
        @DisplayName("UserFollowController#getFollowState 自己スコープ: 無関係な第三者のフォロー・ブロックは閲覧者の応答に現れない")
        void thirdPartyRelationNotReflected() throws Exception {
            Long other = saveUser("third-party-x", UserEntity.UserStatus.ACTIVE);
            em.flush();
            follow(FollowerType.USER, other, FollowerType.USER, a);
            em.persist(UserBlockEntity.builder().blockerId(other).blockedId(a).build());
            em.flush();
            // f から見た a は、other の関係に影響されず「未フォロー・フォロー可」のまま
            assertState(okState(f, a), false, true, null);
        }

        @Test
        @DisplayName("AC-44: 未ログインは 401")
        void anonymous401() throws Exception {
            assertThat(status(mockMvc.perform(get(FOLLOW_STATE, a)).andReturn())).isEqualTo(401);
        }

        private JsonNode okState(Long viewer, Long target) throws Exception {
            MvcResult result = mockMvc.perform(get(FOLLOW_STATE, target).with(user(viewer.toString()))).andReturn();
            assertThat(status(result)).as(result.getResponse().getContentAsString()).isEqualTo(200);
            return objectMapper.readTree(result.getResponse().getContentAsString()).path("data");
        }

        private void assertState(JsonNode data, boolean following, boolean canFollow, String reason) {
            assertThat(data.path("following").isBoolean()).as(data.toString()).isTrue();
            assertThat(data.path("following").asBoolean()).as(data.toString()).isEqualTo(following);
            assertThat(data.path("canFollow").asBoolean()).as(data.toString()).isEqualTo(canFollow);
            if (reason == null) {
                assertThat(data.path("reason").isMissingNode() || data.path("reason").isNull())
                        .as(data.toString()).isTrue();
            } else {
                assertThat(data.path("reason").asText()).as(data.toString()).isEqualTo(reason);
            }
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // ヘルパ
    // ═════════════════════════════════════════════════════════════════════

    private MvcResult followUser(Long viewer, Long target) throws Exception {
        return mockMvc.perform(post(FOLLOWS).with(user(viewer.toString()))
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(Map.of("followedType", "USER", "followedId", target))))
                .andReturn();
    }

    private MvcResult block(Long blocker, Long target) throws Exception {
        return mockMvc.perform(post(BLOCKS).with(user(blocker.toString()))
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(Map.of("blocked_id", target))))
                .andReturn();
    }

    /** 時刻・リクエスト ID など応答ごとに変わる値を除いた本文（応答の形と分類の一致を比べる）。 */
    private String normalizedBody(MvcResult result) throws Exception {
        JsonNode node = objectMapper.readTree(result.getResponse().getContentAsString());
        if (node.isObject()) {
            ((com.fasterxml.jackson.databind.node.ObjectNode) node).remove(List.of("timestamp", "requestId", "traceId"));
            JsonNode error = node.path("error");
            if (error.isObject()) {
                ((com.fasterxml.jackson.databind.node.ObjectNode) error)
                        .remove(List.of("timestamp", "requestId", "traceId"));
            }
        }
        return node.toString();
    }

    private static int status(MvcResult result) {
        return result.getResponse().getStatus();
    }

    private void follow(FollowerType followerType, Long followerId, FollowerType followedType, Long followedId) {
        em.persist(FollowEntity.builder().followerType(followerType).followerId(followerId)
                .followedType(followedType).followedId(followedId).build());
    }

    private long countFollow(FollowerType followerType, Long followerId, FollowerType followedType, Long followedId) {
        em.flush();
        return ((Number) em.createNativeQuery("SELECT COUNT(*) FROM follows WHERE follower_type = :ft "
                        + "AND follower_id = :fi AND followed_type = :dt AND followed_id = :di")
                .setParameter("ft", followerType.name()).setParameter("fi", followerId)
                .setParameter("dt", followedType.name()).setParameter("di", followedId)
                .getSingleResult()).longValue();
    }

    private long countBlocks(Long blocker) {
        return ((Number) em.createNativeQuery("SELECT COUNT(*) FROM user_blocks WHERE blocker_id = :b")
                .setParameter("b", blocker).getSingleResult()).longValue();
    }

    private void updateUser(String sql, Long userId) {
        em.flush();
        em.createNativeQuery(sql).setParameter("id", userId).executeUpdate();
        em.flush();
        em.clear();
    }

    private Long saveUser(String role, UserEntity.UserStatus status) {
        UserEntity entity = UserEntity.builder().email("ufb-" + role + "-" + key + "@example.com")
                .lastName("試練").firstName(role).displayName("UFB " + role).isSearchable(true)
                .locale("ja").timezone("Asia/Tokyo").status(status).build();
        em.persist(entity);
        return entity.getId();
    }
}
