package com.mannschaft.app.social.announcement;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.service.AuthTokenService;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.role.service.PermissionGroupService;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.RoleSeedSupport;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * CMP-261224-0723 お知らせの管理操作（他人のお知らせの解除・ピン留め・他人の元コンテンツのお知らせ化）を
 * 「ADMIN と、MANAGE_CONTENT を<b>実効権限</b>として持つ DEPUTY_ADMIN」だけに絞る受け入れテスト（試練 red）。
 *
 * <p><b>穴</b>: 是正前は {@code AccessControlService#isAdminOrAbove} で判定しており、権限グループの無い
 * DEPUTY_ADMIN（昇格直後）や MANAGE_CONTENT を含まないグループの DEPUTY_ADMIN も管理操作ができた。
 * 正本 F01.2（01_db_design.md「未割当 DEPUTY は実効 0」）・F02.6 §4 は「著者本人、または ADMIN／MANAGE_CONTENT を持つ
 * DEPUTY_ADMIN」。実効権限は {@code RoleService#resolveEffectivePermissions}（DEPUTY_ADMIN は権限グループで明示的に
 * 付与された権限だけ）と同源で、門は {@code ScopeContentAccessGate#hasScopeAdminOrEffectivePermission}。</p>
 *
 * <p><b>本番相当の seed（裁定 D4）</b>: 試験 DB は flyway 無効（ddl-auto=create）で権限カタログが空のため、
 * 本番 V70.017 の既定行（ADMIN×MANAGE_CONTENT・DEPUTY_ADMIN×MANAGE_CONTENT、どちらも is_default=1）を自分で入れる。
 * DEPUTY_ADMIN の既定行があっても権限グループの無い DEPUTY は管理できないこと（is_default を数える判定で絞ると、
 * 本番では全 DEPUTY が通ってしまう）を、この seed の上で確かめる。自分で足した行だけを後始末で戻す。
 * 本番 seed そのものの前提は {@code AnnouncementManageContentPermissionFlywayIT} が固定する。</p>
 *
 * <p>エラー順: 解除・ピンは 404 ANNOUNCE_001（不在・越境・不可視）→ 403 ANNOUNCE_002（権限不足）→ 409 ANNOUNCE_004（ピン上限）。
 * お知らせ化は 404 ANNOUNCE_006（不在・作成資格なし）→ 409 ANNOUNCE_003（重複。作成資格者にだけ）。新しいコードは作らない。</p>
 *
 * <p>実 JWT・実 Security フィルタ・実 MySQL（TEST_CONVENTION §3.1.2）。fixture は独立 tx で commit し、
 * 所有行だけを後始末する（{@link AnnouncementDeletePinExistenceOracleIT} と同じ作法）。チームと組織の両スコープで検査する。</p>
 *
 * <p>委員会スコープ（AC9）は入口が無く判定も変えないため、単体試験
 * {@code AnnouncementManageContentDecisionOrderTest}・{@code AnnouncementCommitteeClosureTest} で見る。
 * 事前判定通過後・書き込み取引の中での権限剥奪（途中失敗）の判定順も同単体試験で見る。ここでは剥奪後の永続状態を見る（AC7）。</p>
 */
@AutoConfigureMockMvc(addFilters = true)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261224-0723 お知らせの管理操作は ADMIN と MANAGE_CONTENT を実効権限で持つ DEPUTY だけ（実JWT/filter）")
class AnnouncementManageContentAuthorizationIT extends AbstractMySqlIntegrationTest {

    private static final String MANAGE_CONTENT = "MANAGE_CONTENT";
    /** MANAGE_CONTENT 以外の権限（D0' 用。試験専用の名前で、後始末で消す）。 */
    private static final String OTHER_PERMISSION = "ANN0723_OTHER_PERMISSION";
    private static final long MISSING_ID = Long.MAX_VALUE;
    private static final int MAX_PIN_COUNT = 5;

    /** 管理資格のある者。 */
    private static final String A = "A";
    private static final String D_PLUS = "D+";
    /** 管理資格のない DEPUTY_ADMIN 系と MEMBER 系（他人のお知らせへの管理操作はすべて拒否）。 */
    private static final String D0 = "D0";
    private static final String D0_OTHER = "D0'";
    private static final String D0_EMPTY = "D0(空グループ)";
    private static final String DX = "Dx";
    private static final String DG = "Dg";
    private static final String DM = "Dm";
    private static final String M_PLUS = "M+";
    private static final String M = "M";
    private static final String MA = "Ma";
    private static final String S = "S";
    private static final String XA = "XA";
    private static final String SA = "SA";
    private static final String OUTSIDER = "OUTSIDER";

    /** 管理操作が通るべき者。 */
    private static final List<String> MANAGERS = List.of(A, D_PLUS);
    /** 他人のお知らせの解除・他人の元のお知らせ化を拒否されるべき者。 */
    private static final List<String> NON_MANAGERS = List.of(D0, D0_OTHER, D0_EMPTY, DX, DG, DM, M_PLUS, M);

    /** スコープ（チーム・組織）。 */
    enum Sc {
        TEAM("/api/v1/teams/{s}/announcements", AnnouncementScopeType.TEAM),
        ORG("/api/v1/organizations/{s}/announcements", AnnouncementScopeType.ORGANIZATION);

        final String base;
        final AnnouncementScopeType type;

        Sc(String base, AnnouncementScopeType type) {
            this.base = base;
            this.type = type;
        }
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private AuthTokenService tokens;
    @Autowired private PlatformTransactionManager transactions;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PermissionGroupService permissionGroupService;
    @PersistenceContext private EntityManager em;

    private final List<Long> userIds = new ArrayList<>();
    private final List<Long> teamIds = new ArrayList<>();
    private final List<Long> orgIds = new ArrayList<>();
    private final List<Long> groupIds = new ArrayList<>();
    private final List<Long> feedIds = new ArrayList<>();
    private final Map<String, Long> actors = new HashMap<>();
    /** seed で新たに入れた role_permissions 行（role_id, permission_id）。 */
    private final List<long[]> insertedRolePermissions = new ArrayList<>();
    /** seed で is_default を 0→1 に変えた既存行（role_id, permission_id）。 */
    private final List<long[]> flippedRolePermissions = new ArrayList<>();
    private Set<String> rolesBefore;
    private Set<String> permissionsBefore;

    private String key;
    private Long teamAId;
    private Long teamBId;
    private Long orgAId;
    private Long orgBId;

    @BeforeEach
    void 所有行を独立txでcommitする() {
        key = UUID.randomUUID().toString().substring(0, 8);
        rolesBefore = Set.copyOf(tx(() -> jdbc.queryForList("SELECT name FROM roles", String.class)));
        permissionsBefore = Set.copyOf(tx(() -> jdbc.queryForList("SELECT name FROM permissions", String.class)));
        tx(() -> {
            // 本番 V70.017 相当の既定権限（裁定 D4）
            seedDefaultRolePermission("ADMIN", MANAGE_CONTENT);
            seedDefaultRolePermission("DEPUTY_ADMIN", MANAGE_CONTENT);

            teamAId = insertTeam("チームA", "PUBLIC");
            teamBId = insertTeam("チームB", "PUBLIC");
            orgAId = insertOrganization("組織A");
            orgBId = insertOrganization("組織B");

            // teamA・orgA の両方に同じ役割で所属させる（権限グループはスコープごとに作る）
            Long a = scopedUser(A, "ADMIN", RoleKind.MEMBER);
            Long dPlus = scopedUser(D_PLUS, "DEPUTY_ADMIN", RoleKind.MEMBER);
            Long d0 = scopedUser(D0, "DEPUTY_ADMIN", RoleKind.MEMBER);
            Long d0Other = scopedUser(D0_OTHER, "DEPUTY_ADMIN", RoleKind.MEMBER);
            Long d0Empty = scopedUser(D0_EMPTY, "DEPUTY_ADMIN", RoleKind.MEMBER);
            Long dx = scopedUser(DX, "DEPUTY_ADMIN", RoleKind.MEMBER);
            Long dg = scopedUser(DG, "DEPUTY_ADMIN", RoleKind.MEMBER);
            Long dm = scopedUser(DM, "DEPUTY_ADMIN", RoleKind.MEMBER);
            Long mPlus = scopedUser(M_PLUS, null, RoleKind.MEMBER);
            scopedUser(M, null, RoleKind.MEMBER);
            scopedUser(MA, null, RoleKind.MEMBER);
            scopedUser(S, null, RoleKind.SUPPORTER);

            Long xa = insertUser(XA);
            MembershipTestHelper.insertMembership(em, xa, ScopeType.TEAM, teamBId, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, xa, "ADMIN", teamBId, null);
            MembershipTestHelper.insertMembership(em, xa, ScopeType.ORGANIZATION, orgBId, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, xa, "ADMIN", null, orgBId);
            Long sa = insertUser(SA);
            MembershipTestHelper.insertUserRole(em, sa, "SYSTEM_ADMIN", null, null);
            insertUser(OUTSIDER);

            for (Sc sc : Sc.values()) {
                Long own = scopeId(sc);
                Long other = otherScopeId(sc);
                group(sc, own, "DEPUTY_ADMIN", dPlus, MANAGE_CONTENT);
                group(sc, own, "DEPUTY_ADMIN", d0Other, OTHER_PERMISSION);
                group(sc, own, "DEPUTY_ADMIN", d0Empty);
                group(sc, other, "DEPUTY_ADMIN", dx, MANAGE_CONTENT);
                Long deleted = group(sc, own, "DEPUTY_ADMIN", dg, MANAGE_CONTENT);
                em.flush();
                em.createNativeQuery("UPDATE permission_groups SET deleted_at = NOW() WHERE id = :id")
                        .setParameter("id", deleted).executeUpdate();
                group(sc, own, "MEMBER", dm, MANAGE_CONTENT);
                group(sc, own, "MEMBER", mPlus, MANAGE_CONTENT);
            }
            em.flush();
            assertThat(a).isNotNull();
            assertThat(d0).isNotNull();
            return null;
        });
    }

    @AfterEach
    void 所有行だけ削除して共有状態を復元する() {
        try {
            tx(() -> {
                NamedParameterJdbcTemplate named = new NamedParameterJdbcTemplate(jdbc);
                MapSqlParameterSource scopes = new MapSqlParameterSource()
                        .addValue("teams", teamIds).addValue("orgs", orgIds);
                String ownedFeeds = "SELECT id FROM announcement_feeds WHERE (scope_type = 'TEAM' AND scope_id IN (:teams)) "
                        + "OR (scope_type = 'ORGANIZATION' AND scope_id IN (:orgs))";
                List<Long> feeds = new ArrayList<>(named.queryForList(ownedFeeds, scopes, Long.class));
                feeds.addAll(feedIds);
                if (!feeds.isEmpty()) {
                    named("DELETE FROM announcement_read_status WHERE announcement_feed_id IN (:ids)", feeds);
                    named("DELETE FROM announcement_feeds WHERE id IN (:ids)", feeds);
                }
                named.update("DELETE FROM blog_posts WHERE team_id IN (:teams) OR organization_id IN (:orgs)", scopes);
                if (!groupIds.isEmpty()) {
                    named("DELETE FROM user_permission_groups WHERE group_id IN (:ids)", groupIds);
                    named("DELETE FROM permission_group_permissions WHERE group_id IN (:ids)", groupIds);
                    named("DELETE FROM permission_groups WHERE id IN (:ids)", groupIds);
                }
                if (!userIds.isEmpty()) {
                    named("DELETE FROM user_permission_groups WHERE user_id IN (:ids)", userIds);
                    named("DELETE FROM audit_logs WHERE user_id IN (:ids) OR target_user_id IN (:ids)", userIds);
                    named("DELETE FROM memberships WHERE user_id IN (:ids)", userIds);
                    named("DELETE FROM user_roles WHERE user_id IN (:ids)", userIds);
                }
                if (!teamIds.isEmpty()) {
                    named("DELETE FROM teams WHERE id IN (:ids)", teamIds);
                }
                if (!orgIds.isEmpty()) {
                    named("DELETE FROM organizations WHERE id IN (:ids)", orgIds);
                }
                if (!userIds.isEmpty()) {
                    named("DELETE FROM users WHERE id IN (:ids)", userIds);
                }
                for (long[] rp : insertedRolePermissions) {
                    jdbc.update("DELETE FROM role_permissions WHERE role_id = ? AND permission_id = ?", rp[0], rp[1]);
                }
                for (long[] rp : flippedRolePermissions) {
                    jdbc.update("UPDATE role_permissions SET is_default = 0 WHERE role_id = ? AND permission_id = ?",
                            rp[0], rp[1]);
                }
                for (String name : jdbc.queryForList("SELECT name FROM permissions", String.class)) {
                    if (!permissionsBefore.contains(name)) {
                        jdbc.update("DELETE FROM permission_group_permissions WHERE permission_id IN "
                                + "(SELECT id FROM (SELECT id FROM permissions WHERE name = ?) p)", name);
                        jdbc.update("DELETE FROM permissions WHERE name = ?", name);
                    }
                }
                for (String name : jdbc.queryForList("SELECT name FROM roles", String.class)) {
                    if (!rolesBefore.contains(name)) {
                        jdbc.update("DELETE FROM roles WHERE name = ?", name);
                    }
                }
                return null;
            });
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    static Stream<Arguments> managers() {
        return cross(MANAGERS);
    }

    static Stream<Arguments> nonManagers() {
        return cross(NON_MANAGERS);
    }

    /** ピン留めは著者（MEMBER）でも不可。 */
    static Stream<Arguments> nonPinners() {
        List<String> labels = new ArrayList<>(NON_MANAGERS);
        labels.add(MA);
        return cross(labels);
    }

    private static Stream<Arguments> cross(List<String> labels) {
        return Stream.of(Sc.values()).flatMap(sc -> labels.stream().map(label -> Arguments.of(sc, label)));
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC1 他人のお知らせの解除
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("AC1 他人のお知らせの解除 DELETE")
    class Ac1DeleteOthers {

        @ParameterizedTest(name = "{0} {1}")
        @MethodSource("com.mannschaft.app.social.announcement.AnnouncementManageContentAuthorizationIT#managers")
        @DisplayName("AC1 ADMIN と MANAGE_CONTENT グループの DEPUTY は他人のお知らせを解除できる（204・行が消える）")
        void ac1_管理者は他人のお知らせを解除できる(Sc sc, String actor) throws Exception {
            Long feed = feed(sc, id(MA), AnnouncementVisibility.MEMBERS_AND_ABOVE);
            MvcResult result = perform(actor, delete(sc.base + "/{id}", scopeId(sc), feed));
            assertStatus(result, 204);
            assertThat(feedExists(feed)).isFalse();
        }

        @ParameterizedTest(name = "{0} {1}")
        @MethodSource("com.mannschaft.app.social.announcement.AnnouncementManageContentAuthorizationIT#nonManagers")
        @DisplayName("AC1 実効 MANAGE_CONTENT の無い DEPUTY 系・MEMBER 系は他人のお知らせを解除できない（403 ANNOUNCE_002・DB不変）")
        void ac1_管理資格なしは他人のお知らせを解除できない(Sc sc, String actor) throws Exception {
            Long feed = feed(sc, id(MA), AnnouncementVisibility.MEMBERS_AND_ABOVE);
            String before = snapshot();
            assertError(perform(actor, delete(sc.base + "/{id}", scopeId(sc), feed)), 403, "ANNOUNCE_002");
            assertThat(snapshot()).as("拒否された解除で行が変わらないこと").isEqualTo(before);
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC2 自分のお知らせの解除（本人資格の現行挙動を固定する。仕様差は別行 R6）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("AC2 自分のお知らせの解除 DELETE（本人資格）")
    class Ac2DeleteOwn {

        @ParameterizedTest(name = "{0}")
        @EnumSource(Sc.class)
        @DisplayName("AC2 MEMBER の登録者は自分のお知らせを解除できる（204）")
        void ac2_MEMBER登録者は自分のお知らせを解除できる(Sc sc) throws Exception {
            Long feed = feed(sc, id(MA), AnnouncementVisibility.MEMBERS_AND_ABOVE);
            assertStatus(perform(MA, delete(sc.base + "/{id}", scopeId(sc), feed)), 204);
            assertThat(feedExists(feed)).isFalse();
        }

        @ParameterizedTest(name = "{0}")
        @EnumSource(Sc.class)
        @DisplayName("AC2 MANAGE_CONTENT の無い DEPUTY でも自分が登録したお知らせは解除できる（204）")
        void ac2_登録者のD0は自分のお知らせを解除できる(Sc sc) throws Exception {
            Long feed = feed(sc, id(D0), AnnouncementVisibility.MEMBERS_AND_ABOVE);
            assertStatus(perform(D0, delete(sc.base + "/{id}", scopeId(sc), feed)), 204);
            assertThat(feedExists(feed)).isFalse();
        }

        @ParameterizedTest(name = "{0}")
        @EnumSource(Sc.class)
        @DisplayName("AC2(a) 元コンテンツの著者でもお知らせの登録者でなければ解除できない（403）。登録者は解除できる（204）")
        void ac2a_元著者と登録者が異なるときの解除資格(Sc sc) throws Exception {
            // 元記事の著者は Ma、お知らせの登録者は M
            Long feed = feedWithSourceAuthor(sc, id(M), id(MA), AnnouncementVisibility.MEMBERS_AND_ABOVE);
            String before = snapshot();
            assertError(perform(MA, delete(sc.base + "/{id}", scopeId(sc), feed)), 403, "ANNOUNCE_002");
            assertThat(snapshot()).isEqualTo(before);
            assertStatus(perform(M, delete(sc.base + "/{id}", scopeId(sc), feed)), 204);
            assertThat(feedExists(feed)).isFalse();
        }

        @ParameterizedTest(name = "{0}")
        @EnumSource(Sc.class)
        @DisplayName("AC2(b) DEPUTY として登録した者が MEMBER へ降格されても、自分のお知らせは本人として解除できる（204。現行挙動の固定）")
        void ac2b_降格された登録者は本人として解除できる(Sc sc) throws Exception {
            Long feed = feed(sc, id(D0), AnnouncementVisibility.MEMBERS_AND_ABOVE);
            tx(() -> {
                String column = sc == Sc.TEAM ? "team_id" : "organization_id";
                em.createNativeQuery("DELETE FROM user_roles WHERE user_id = :u AND " + column + " = :s")
                        .setParameter("u", id(D0)).setParameter("s", scopeId(sc)).executeUpdate();
                return null;
            });
            assertStatus(perform(D0, delete(sc.base + "/{id}", scopeId(sc), feed)), 204);
            assertThat(feedExists(feed)).isFalse();
        }

        @ParameterizedTest(name = "{0}")
        @EnumSource(Sc.class)
        @DisplayName("AC2(c) 登録者情報が null のお知らせは管理資格でだけ解除できる（D0 は 403・D+ は 204）")
        void ac2c_登録者nullは管理資格者だけが解除できる(Sc sc) throws Exception {
            Long feed = feed(sc, null, AnnouncementVisibility.MEMBERS_AND_ABOVE);
            String before = snapshot();
            assertError(perform(D0, delete(sc.base + "/{id}", scopeId(sc), feed)), 403, "ANNOUNCE_002");
            assertThat(snapshot()).isEqualTo(before);
            assertStatus(perform(D_PLUS, delete(sc.base + "/{id}", scopeId(sc), feed)), 204);
            assertThat(feedExists(feed)).isFalse();
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC3 ピン留め ON/OFF
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("AC3 ピン留め PATCH /{id}/pin")
    class Ac3Pin {

        @ParameterizedTest(name = "{0} {1}")
        @MethodSource("com.mannschaft.app.social.announcement.AnnouncementManageContentAuthorizationIT#managers")
        @DisplayName("AC3 ADMIN と MANAGE_CONTENT グループの DEPUTY はピンを付け外しできる（200）")
        void ac3_管理者はピンを付け外しできる(Sc sc, String actor) throws Exception {
            Long feed = feed(sc, id(MA), AnnouncementVisibility.MEMBERS_AND_ABOVE);
            assertStatus(perform(actor, pin(sc, feed)), 200);
            assertThat(isPinned(feed)).isTrue();
            assertStatus(perform(actor, pin(sc, feed)), 200);
            assertThat(isPinned(feed)).isFalse();
        }

        @ParameterizedTest(name = "{0} {1}")
        @MethodSource("com.mannschaft.app.social.announcement.AnnouncementManageContentAuthorizationIT#nonPinners")
        @DisplayName("AC3 実効 MANAGE_CONTENT の無い者（著者 MEMBER を含む）はピンを付けられない（403 ANNOUNCE_002・DB不変）")
        void ac3_管理資格なしはピンを付けられない(Sc sc, String actor) throws Exception {
            Long feed = feed(sc, id(MA), AnnouncementVisibility.MEMBERS_AND_ABOVE);
            String before = snapshot();
            assertError(perform(actor, pin(sc, feed)), 403, "ANNOUNCE_002");
            assertThat(snapshot()).as("拒否されたピン留めでピン列が変わらないこと").isEqualTo(before);
        }

        @ParameterizedTest(name = "{0} {1}")
        @MethodSource("com.mannschaft.app.social.announcement.AnnouncementManageContentAuthorizationIT#nonPinners")
        @DisplayName("AC3 実効 MANAGE_CONTENT の無い者はピンを外せない（403 ANNOUNCE_002・DB不変）")
        void ac3_管理資格なしはピンを外せない(Sc sc, String actor) throws Exception {
            Long feed = feed(sc, id(MA), AnnouncementVisibility.MEMBERS_AND_ABOVE);
            markPinned(feed);
            String before = snapshot();
            assertError(perform(actor, pin(sc, feed)), 403, "ANNOUNCE_002");
            assertThat(snapshot()).isEqualTo(before);
        }

        @ParameterizedTest(name = "{0}")
        @EnumSource(Sc.class)
        @DisplayName("AC3 上限: D+ の6件目は 409 ANNOUNCE_004、D0 は上限状態でも権限不足の 403 ANNOUNCE_002 が先")
        void ac3_上限状態ではD_PLUSは409でD0は403(Sc sc) throws Exception {
            fillPins(sc);
            Long sixth = feed(sc, id(MA), AnnouncementVisibility.MEMBERS_AND_ABOVE);
            String before = snapshot();
            assertError(perform(D0, pin(sc, sixth)), 403, "ANNOUNCE_002");
            assertError(perform(D_PLUS, pin(sc, sixth)), 409, "ANNOUNCE_004");
            assertThat(snapshot()).isEqualTo(before);
        }

        @ParameterizedTest(name = "{0}")
        @EnumSource(Sc.class)
        @DisplayName("AC3 上限: ピン5件到達時でも D+ のピン解除（OFF）は成功する（200）")
        void ac3_上限状態でもD_PLUSのピン解除は成功する(Sc sc) throws Exception {
            List<Long> pinned = fillPins(sc);
            assertStatus(perform(D_PLUS, pin(sc, pinned.get(0))), 200);
            assertThat(isPinned(pinned.get(0))).isFalse();
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC4 他人の元コンテンツのお知らせ化
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("AC4 他人の元コンテンツのお知らせ化 POST")
    class Ac4CreateOthers {

        @ParameterizedTest(name = "{0} {1}")
        @MethodSource("com.mannschaft.app.social.announcement.AnnouncementManageContentAuthorizationIT#managers")
        @DisplayName("AC4 ADMIN と MANAGE_CONTENT グループの DEPUTY は他人の元をお知らせ化できる（201・1件登録）")
        void ac4_管理者は他人の元をお知らせ化できる(Sc sc, String actor) throws Exception {
            Long source = blog(sc, id(MA));
            assertStatus(perform(actor, create(sc, source)), 201);
            assertThat(feedCountBySource(source)).isEqualTo(1);
        }

        @ParameterizedTest(name = "{0} {1}")
        @MethodSource("com.mannschaft.app.social.announcement.AnnouncementManageContentAuthorizationIT#nonManagers")
        @DisplayName("AC4 実効 MANAGE_CONTENT の無い者は他人の元をお知らせ化できない（不在と同一の 404 ANNOUNCE_006・登録なし）")
        void ac4_管理資格なしは他人の元をお知らせ化できない(Sc sc, String actor) throws Exception {
            Long source = blog(sc, id(MA));
            MvcResult missing = perform(actor, create(sc, MISSING_ID));
            MvcResult actual = perform(actor, create(sc, source));
            assertError(actual, 404, "ANNOUNCE_006");
            assertThat(json(actual)).as("不在の元と本文まで同一であること").isEqualTo(json(missing));
            assertThat(feedCountBySource(source)).isZero();
        }

        @ParameterizedTest(name = "{0}")
        @EnumSource(Sc.class)
        @DisplayName("AC4 登録済みの元: D+ には 409 ANNOUNCE_003、D0 には不在と同一の 404 ANNOUNCE_006（登録済みを悟らせない）")
        void ac4_登録済みの元はD_PLUSに409でD0に404(Sc sc) throws Exception {
            Long source = blog(sc, id(MA));
            assertStatus(perform(A, create(sc, source)), 201);
            assertError(perform(D0, create(sc, source)), 404, "ANNOUNCE_006");
            assertError(perform(D_PLUS, create(sc, source)), 409, "ANNOUNCE_003");
            assertThat(feedCountBySource(source)).isEqualTo(1);
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC5 自分の元コンテンツのお知らせ化（本人資格の現行挙動）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("AC5 自分の元コンテンツのお知らせ化 POST（本人資格）")
    class Ac5CreateOwn {

        @ParameterizedTest(name = "{0}")
        @EnumSource(Sc.class)
        @DisplayName("AC5 MEMBER の著者は自分の元をお知らせ化できる（201）")
        void ac5_MEMBER著者は自分の元をお知らせ化できる(Sc sc) throws Exception {
            Long source = blog(sc, id(MA));
            assertStatus(perform(MA, create(sc, source)), 201);
            assertThat(feedCountBySource(source)).isEqualTo(1);
        }

        @ParameterizedTest(name = "{0}")
        @EnumSource(Sc.class)
        @DisplayName("AC5 MANAGE_CONTENT の無い DEPUTY でも自分が書いた元はお知らせ化できる（201）")
        void ac5_著者のD0は自分の元をお知らせ化できる(Sc sc) throws Exception {
            Long source = blog(sc, id(D0));
            assertStatus(perform(D0, create(sc, source)), 201);
            assertThat(feedCountBySource(source)).isEqualTo(1);
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC6 部外者・URL 直打ち・未認証（回帰の柵）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("AC6 SUPPORTER・他テナント ADMIN・非所属 SYSTEM_ADMIN・URL 直打ち・未認証")
    class Ac6Outsiders {

        @ParameterizedTest(name = "{0}")
        @EnumSource(Sc.class)
        @DisplayName("AC6 内輪限定のお知らせへの S・XA・SA の解除・ピンは不在と同一の 404 ANNOUNCE_001・DB不変")
        void ac6_内輪限定への部外者の操作は不在と同一(Sc sc) throws Exception {
            Long feed = feed(sc, id(MA), AnnouncementVisibility.MEMBERS_AND_ABOVE);
            for (String actor : List.of(S, XA, SA)) {
                assertSameAsMissing(actor,
                        delete(sc.base + "/{id}", scopeId(sc), feed),
                        delete(sc.base + "/{id}", scopeId(sc), MISSING_ID));
                assertSameAsMissing(actor, pin(sc, scopeId(sc), feed), pin(sc, scopeId(sc), MISSING_ID));
            }
        }

        @ParameterizedTest(name = "{0}")
        @EnumSource(Sc.class)
        @DisplayName("AC6 他スコープ ID・他スコープパスの直打ち（XA が自スコープのパスに被害スコープのお知らせ ID）は不在と同一")
        void ac6_他スコープパスの直打ちは不在と同一(Sc sc) throws Exception {
            Long feed = feed(sc, id(MA), AnnouncementVisibility.MEMBERS_AND_ABOVE);
            assertSameAsMissing(XA,
                    delete(sc.base + "/{id}", otherScopeId(sc), feed),
                    delete(sc.base + "/{id}", otherScopeId(sc), MISSING_ID));
            assertSameAsMissing(XA, pin(sc, otherScopeId(sc), feed), pin(sc, otherScopeId(sc), MISSING_ID));
            // 管理資格者でも、他スコープのパスに差し込んだ ID は不在と同一
            assertSameAsMissing(D_PLUS,
                    delete(sc.base + "/{id}", otherScopeId(sc), feed),
                    delete(sc.base + "/{id}", otherScopeId(sc), MISSING_ID));
        }

        @ParameterizedTest(name = "{0}")
        @EnumSource(Sc.class)
        @DisplayName("AC6 非所属の SYSTEM_ADMIN は部外者と完全同一の応答（status・本文）")
        void ac6_非所属SAは部外者と同一(Sc sc) throws Exception {
            for (String visibility : List.of(AnnouncementVisibility.MEMBERS_AND_ABOVE, AnnouncementVisibility.PUBLIC)) {
                Long feed = feed(sc, id(MA), visibility);
                assertSameResponse(perform(SA, delete(sc.base + "/{id}", scopeId(sc), feed)),
                        perform(OUTSIDER, delete(sc.base + "/{id}", scopeId(sc), feed)));
                assertSameResponse(perform(SA, pin(sc, feed)), perform(OUTSIDER, pin(sc, feed)));
                assertThat(feedExists(feed)).isTrue();
                assertThat(isPinned(feed)).isFalse();
            }
        }

        @ParameterizedTest(name = "{0}")
        @EnumSource(Sc.class)
        @DisplayName("AC6 未認証の解除・ピン・お知らせ化は 401")
        void ac6_未認証は401(Sc sc) throws Exception {
            Long feed = feed(sc, id(MA), AnnouncementVisibility.PUBLIC);
            Long source = blog(sc, id(MA));
            assertStatus(mockMvc.perform(delete(sc.base + "/{id}", scopeId(sc), feed)).andReturn(), 401);
            assertStatus(mockMvc.perform(pin(sc, feed)).andReturn(), 401);
            assertStatus(mockMvc.perform(create(sc, source)).andReturn(), 401);
            assertThat(feedExists(feed)).isTrue();
            assertThat(feedCountBySource(source)).isZero();
        }

        @Test
        @DisplayName("AC6 チームの公開お知らせへの SUPPORTER の解除・ピンは 403 ANNOUNCE_002・DB不変")
        void ac6_公開お知らせへのSUPPORTERは403() throws Exception {
            Long feed = feed(Sc.TEAM, id(MA), AnnouncementVisibility.PUBLIC);
            String before = snapshot();
            assertError(perform(S, delete(Sc.TEAM.base + "/{id}", teamAId, feed)), 403, "ANNOUNCE_002");
            assertError(perform(S, pin(Sc.TEAM, feed)), 403, "ANNOUNCE_002");
            assertThat(snapshot()).isEqualTo(before);
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC7 権限変化の即時反映（実 PermissionGroupService で割当・剥奪）と剥奪後の永続状態
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("AC7 権限変化の即時反映（実サービスで割当・剥奪。キャッシュ済みの判定から）")
    class Ac7PermissionChange {

        @ParameterizedTest(name = "{0}")
        @EnumSource(Sc.class)
        @DisplayName("AC7 未割当 D0 は拒否 → MANAGE_CONTENT グループ割当直後に通る → 剥奪直後に拒否（PIN 403・DELETE 403・POST 404、いずれも無書込）")
        void ac7_割当直後に通り剥奪直後に拒否される(Sc sc) throws Exception {
            String scopeType = sc.type.name();
            Long scopeId = scopeId(sc);
            Long mcGroup = tx(() -> group(sc, scopeId, "DEPUTY_ADMIN", null, MANAGE_CONTENT));
            Long target = feed(sc, id(MA), AnnouncementVisibility.MEMBERS_AND_ABOVE);

            // 1. 割当前: 判定をキャッシュに載せた状態で拒否
            String before = snapshot();
            assertError(perform(D0, pin(sc, target)), 403, "ANNOUNCE_002");
            assertThat(snapshot()).isEqualTo(before);

            // 2. 実サービスで割当 → 直後に通る
            permissionGroupService.addUserPermissionGroup(mcGroup, id(D0), scopeId, scopeType, id(A));
            assertStatus(perform(D0, pin(sc, target)), 200);
            assertThat(isPinned(target)).isTrue();

            // 3. 実サービスで剥奪 → 直後に拒否（操作別の期待値と永続状態）
            permissionGroupService.removeUserPermissionGroup(mcGroup, id(D0), scopeId, scopeType, id(A));
            String afterRevoke = snapshot();
            assertError(perform(D0, pin(sc, target)), 403, "ANNOUNCE_002");
            assertThat(snapshot()).as("剥奪後の PIN はピン列不変").isEqualTo(afterRevoke);
            assertError(perform(D0, delete(sc.base + "/{id}", scopeId, target)), 403, "ANNOUNCE_002");
            assertThat(feedExists(target)).as("剥奪後の DELETE は行残存").isTrue();
            Long source = blog(sc, id(MA));
            assertError(perform(D0, create(sc, source)), 404, "ANNOUNCE_006");
            assertThat(feedCountBySource(source)).as("剥奪後の POST は登録なし").isZero();
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC8 非公開チームを脱退してロールだけ残った D+
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("AC8 非公開チームの親チーム上限")
    class Ac8TeamContentCap {

        @Test
        @DisplayName("AC8 非公開チームを脱退してロールと MANAGE_CONTENT グループだけ残った D+ は解除・ピン・お知らせ化できない（DB不変）")
        void ac8_脱退してロールだけ残ったD_PLUSは管理できない() throws Exception {
            Long privateTeam = tx(() -> {
                Long team = insertTeam("非公開チーム", "MEMBERS_AND_ABOVE");
                MembershipTestHelper.insertMembership(em, id(D_PLUS), ScopeType.TEAM, team, RoleKind.MEMBER);
                MembershipTestHelper.insertUserRole(em, id(D_PLUS), "DEPUTY_ADMIN", team, null);
                MembershipTestHelper.insertMembership(em, id(MA), ScopeType.TEAM, team, RoleKind.MEMBER);
                groupIds.add(MembershipTestHelper.assignPermissionGroup(em, id(D_PLUS), team, null,
                        "DEPUTY_ADMIN", MANAGE_CONTENT));
                em.flush();
                return team;
            });
            Long feed = tx(() -> saveFeed(AnnouncementScopeType.TEAM, privateTeam, id(MA), id(MA),
                    AnnouncementVisibility.MEMBERS_AND_ABOVE));
            Long source = tx(() -> AnnouncementSourceFixtures.publishedBlog(em, AnnouncementScopeType.TEAM,
                    privateTeam, id(MA)));
            // 在籍だけ失い、user_roles（DEPUTY_ADMIN）と権限グループの割当は残る
            tx(() -> jdbc.update("UPDATE memberships SET left_at = NOW(), leave_reason = 'SELF' "
                    + "WHERE user_id = ? AND scope_type = 'TEAM' AND scope_id = ?", id(D_PLUS), privateTeam));

            String before = snapshot();
            assertRejected(perform(D_PLUS, delete(Sc.TEAM.base + "/{id}", privateTeam, feed)));
            assertRejected(perform(D_PLUS, pin(Sc.TEAM, privateTeam, feed)));
            assertThat(snapshot()).isEqualTo(before);
            MvcResult created = perform(D_PLUS, post(Sc.TEAM.base, privateTeam).contentType(MediaType.APPLICATION_JSON)
                    .content("{\"sourceType\":\"BLOG_POST\",\"sourceId\":%d}".formatted(source)));
            assertError(created, 404, "ANNOUNCE_006");
            assertThat(feedCountBySource(source)).isZero();
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // ヘルパー
    // ═════════════════════════════════════════════════════════════════════

    private Long id(String label) {
        Long id = actors.get(label);
        assertThat(id).as("未定義の操作者: " + label).isNotNull();
        return id;
    }

    private Long scopeId(Sc sc) {
        return sc == Sc.TEAM ? teamAId : orgAId;
    }

    private Long otherScopeId(Sc sc) {
        return sc == Sc.TEAM ? teamBId : orgBId;
    }

    private MockHttpServletRequestBuilder pin(Sc sc, Long feedId) {
        return pin(sc, scopeId(sc), feedId);
    }

    private MockHttpServletRequestBuilder pin(Sc sc, Long pathScopeId, Long feedId) {
        return patch(sc.base + "/{id}/pin", pathScopeId, feedId)
                .contentType(MediaType.APPLICATION_JSON).content("{\"pinned\":true}");
    }

    private MockHttpServletRequestBuilder create(Sc sc, Long sourceId) {
        return post(sc.base, scopeId(sc)).contentType(MediaType.APPLICATION_JSON)
                .content("{\"sourceType\":\"BLOG_POST\",\"sourceId\":%d}".formatted(sourceId));
    }

    /** 不在 ID への要求と status・Content-Type・本文全体まで同一で、不在応答は 404 ANNOUNCE_001、DB 不変。 */
    private void assertSameAsMissing(String actor, MockHttpServletRequestBuilder actual,
                                     MockHttpServletRequestBuilder missing) throws Exception {
        String before = snapshot();
        MvcResult missingResult = perform(actor, missing);
        assertError(missingResult, 404, "ANNOUNCE_001");
        MvcResult actualResult = perform(actor, actual);
        assertThat(actualResult.getResponse().getStatus()).as("actor=%s status", actor)
                .isEqualTo(missingResult.getResponse().getStatus());
        assertThat(actualResult.getResponse().getContentType()).as("actor=%s Content-Type", actor)
                .isEqualTo(missingResult.getResponse().getContentType());
        assertThat(json(actualResult)).as("actor=%s 本文", actor).isEqualTo(json(missingResult));
        assertThat(snapshot()).as("actor=%s DB不変", actor).isEqualTo(before);
    }

    private void assertSameResponse(MvcResult actual, MvcResult expected) throws Exception {
        assertThat(actual.getResponse().getStatus()).isEqualTo(expected.getResponse().getStatus());
        assertThat(actual.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .isEqualTo(expected.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    /** 拒否（権限不足の 403 ANNOUNCE_002、または不可視の 404 ANNOUNCE_001。どちらも既存コード）。 */
    private void assertRejected(MvcResult result) throws Exception {
        int status = result.getResponse().getStatus();
        assertThat(status).as(result.getResponse().getContentAsString(StandardCharsets.UTF_8)).isIn(403, 404);
        assertThat(json(result).path("error").path("code").asText())
                .isEqualTo(status == 403 ? "ANNOUNCE_002" : "ANNOUNCE_001");
    }

    private void assertStatus(MvcResult result, int status) throws Exception {
        assertThat(result.getResponse().getStatus())
                .as(result.getResponse().getContentAsString(StandardCharsets.UTF_8)).isEqualTo(status);
    }

    private void assertError(MvcResult result, int status, String code) throws Exception {
        assertStatus(result, status);
        assertThat(result.getResponse().getContentType()).startsWith(MediaType.APPLICATION_JSON_VALUE);
        assertThat(json(result).path("error").path("code").asText()).isEqualTo(code);
    }

    private MvcResult perform(String actor, MockHttpServletRequestBuilder request) throws Exception {
        Long actorId = id(actor);
        List<String> roles = SA.equals(actor) ? List.of("USER", "SYSTEM_ADMIN") : List.of("USER");
        request.header("Accept-Language", "ja");
        request.header("Authorization", "Bearer " + tokens.issueAccessToken(actorId, roles));
        return mockMvc.perform(request).andReturn();
    }

    private JsonNode json(MvcResult result) throws Exception {
        return objectMapper.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    /** 所有お知らせ行（手で作った行と、所有スコープの行）の全列を文字列化したスナップショット。 */
    private String snapshot() {
        return tx(() -> String.valueOf(new NamedParameterJdbcTemplate(jdbc).queryForList(
                "SELECT * FROM announcement_feeds WHERE (scope_type = 'TEAM' AND scope_id IN (:teams)) "
                        + "OR (scope_type = 'ORGANIZATION' AND scope_id IN (:orgs)) ORDER BY id",
                new MapSqlParameterSource().addValue("teams", teamIds).addValue("orgs", orgIds))));
    }

    private boolean feedExists(Long feedId) {
        return tx(() -> jdbc.queryForObject("SELECT COUNT(*) FROM announcement_feeds WHERE id = ?",
                Long.class, feedId)) > 0;
    }

    private boolean isPinned(Long feedId) {
        return Boolean.TRUE.equals(tx(() -> jdbc.queryForObject(
                "SELECT is_pinned FROM announcement_feeds WHERE id = ?", Boolean.class, feedId)));
    }

    private long feedCountBySource(Long sourceId) {
        return tx(() -> jdbc.queryForObject("SELECT COUNT(*) FROM announcement_feeds "
                + "WHERE source_type = 'BLOG_POST' AND source_id = ?", Long.class, sourceId));
    }

    private void markPinned(Long feedId) {
        tx(() -> jdbc.update("UPDATE announcement_feeds SET is_pinned = 1, pinned_at = NOW() WHERE id = ?", feedId));
    }

    /** スコープのピン留めを上限（5件）まで埋め、埋めたお知らせ ID を返す。 */
    private List<Long> fillPins(Sc sc) {
        List<Long> pinned = new ArrayList<>();
        for (int i = 0; i < MAX_PIN_COUNT; i++) {
            Long feed = feed(sc, id(MA), AnnouncementVisibility.MEMBERS_AND_ABOVE);
            markPinned(feed);
            pinned.add(feed);
        }
        return pinned;
    }

    private void named(String sql, List<Long> ids) {
        new NamedParameterJdbcTemplate(jdbc).update(sql, new MapSqlParameterSource("ids", ids));
    }

    private <T> T tx(Supplier<T> work) {
        TransactionTemplate template = new TransactionTemplate(transactions);
        template.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        return template.execute(status -> work.get());
    }

    /** お知らせ（元記事の著者 = 登録者）を独立 tx で作る。登録者 null 可（元記事の著者は Ma）。 */
    private Long feed(Sc sc, Long registrantId, String visibility) {
        Long sourceAuthor = registrantId != null ? registrantId : id(MA);
        return feedWithSourceAuthor(sc, registrantId, sourceAuthor, visibility);
    }

    private Long feedWithSourceAuthor(Sc sc, Long registrantId, Long sourceAuthorId, String visibility) {
        return tx(() -> saveFeed(sc.type, scopeId(sc), registrantId, sourceAuthorId, visibility));
    }

    private Long saveFeed(AnnouncementScopeType scopeType, Long scopeId, Long registrantId, Long sourceAuthorId,
                          String visibility) {
        long sourceId = AnnouncementSourceFixtures.publishedBlog(em, scopeType, scopeId, sourceAuthorId);
        AnnouncementFeedEntity feed = AnnouncementFeedEntity.builder()
                .scopeType(scopeType)
                .scopeId(scopeId)
                .sourceType(AnnouncementSourceType.BLOG_POST)
                .sourceId(sourceId)
                .authorId(registrantId)
                .titleCache("ANN0723 お知らせ " + key + " " + sourceId)
                .visibility(visibility)
                .build();
        em.persist(feed);
        em.flush();
        feedIds.add(feed.getId());
        return feed.getId();
    }

    private Long blog(Sc sc, Long authorId) {
        return tx(() -> AnnouncementSourceFixtures.publishedBlog(em, sc.type, scopeId(sc), authorId));
    }

    private Long group(Sc sc, Long scopeId, String targetRole, Long userId, String... permissions) {
        Long teamId = sc == Sc.TEAM ? scopeId : null;
        Long orgId = sc == Sc.ORG ? scopeId : null;
        Long groupId = MembershipTestHelper.assignPermissionGroup(em, userId, teamId, orgId, targetRole, permissions);
        groupIds.add(groupId);
        return groupId;
    }

    /** teamA・orgA の両方に所属させ、権限ロール（null なら無し）を付ける。 */
    private Long scopedUser(String label, String role, RoleKind kind) {
        Long id = insertUser(label);
        MembershipTestHelper.insertMembership(em, id, ScopeType.TEAM, teamAId, kind);
        MembershipTestHelper.insertMembership(em, id, ScopeType.ORGANIZATION, orgAId, kind);
        if (role != null) {
            MembershipTestHelper.insertUserRole(em, id, role, teamAId, null);
            MembershipTestHelper.insertUserRole(em, id, role, null, orgAId);
        }
        return id;
    }

    /**
     * 本番 seed（V70.017）と同じ「ロールの既定権限」行を入れる（is_default=1）。自分で足した行・変えた行を記録し、後始末で戻す。
     * test スキーマには本番の UNIQUE (role_id, permission_id) が無いので、無いときだけ入れる。
     */
    private void seedDefaultRolePermission(String roleName, String permissionName) {
        RoleSeedSupport.ensureCanonical(em, roleName);
        long roleId = ((Number) em.createNativeQuery("SELECT id FROM roles WHERE name = :n")
                .setParameter("n", roleName).getSingleResult()).longValue();
        em.createNativeQuery("INSERT INTO permissions (name, display_name, scope, created_at, updated_at) "
                        + "SELECT :n, :n, 'TEAM', NOW(6), NOW(6) FROM DUAL "
                        + "WHERE NOT EXISTS (SELECT 1 FROM permissions WHERE name = :n)")
                .setParameter("n", permissionName).executeUpdate();
        long permissionId = ((Number) em.createNativeQuery("SELECT id FROM permissions WHERE name = :n")
                .setParameter("n", permissionName).getSingleResult()).longValue();
        List<?> existing = em.createNativeQuery(
                        "SELECT is_default FROM role_permissions WHERE role_id = :r AND permission_id = :p")
                .setParameter("r", roleId).setParameter("p", permissionId).getResultList();
        if (existing.isEmpty()) {
            em.createNativeQuery("INSERT INTO role_permissions (role_id, permission_id, is_default, created_at) "
                            + "VALUES (:r, :p, 1, NOW(6))")
                    .setParameter("r", roleId).setParameter("p", permissionId).executeUpdate();
            insertedRolePermissions.add(new long[] {roleId, permissionId});
        } else if (existing.stream().anyMatch(v -> !isTrue(v))) {
            em.createNativeQuery("UPDATE role_permissions SET is_default = 1 WHERE role_id = :r AND permission_id = :p")
                    .setParameter("r", roleId).setParameter("p", permissionId).executeUpdate();
            flippedRolePermissions.add(new long[] {roleId, permissionId});
        }
    }

    private static boolean isTrue(Object v) {
        if (v instanceof Boolean b) {
            return b;
        }
        return v instanceof Number n && n.intValue() != 0;
    }

    private Long insertUser(String label) {
        String email = "ann0723-" + Math.abs(label.hashCode()) + "-" + key + "@example.com";
        var emailColumns = MembershipTestHelper.userEmailColumns(em, email);
        em.createNativeQuery(
                        "INSERT INTO users ("
                                + "email_ciphertext, email_lookup, last_name, first_name, display_name, status, "
                                + "is_searchable, handle_searchable, contact_approval_required, "
                                + "online_visibility, dm_receive_from, encryption_key_version, "
                                + "locale, timezone, reporting_restricted, follow_list_visibility, "
                                + "care_notification_enabled, offline_only, "
                                + "created_at, updated_at) "
                                + "VALUES (:email, :emailLookup, 'ANN0723', 'テスト', 'ANN0723 テスト', 'ACTIVE', "
                                + "1, 1, 1, "
                                + "'NOBODY', 'ANYONE', 1, "
                                + "'ja', 'Asia/Tokyo', 0, 'PUBLIC', "
                                + "1, 0, "
                                + "NOW(), NOW())")
                .setParameter("email", emailColumns.ciphertext())
                .setParameter("emailLookup", emailColumns.lookup())
                .executeUpdate();
        Long id = MembershipTestHelper.findUserIdByEmail(em, email);
        userIds.add(id);
        actors.put(label, id);
        return id;
    }

    private Long insertTeam(String label, String visibility) {
        String name = "ANN0723 " + label + " " + key;
        em.createNativeQuery(
                        "INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, "
                                + "created_at, updated_at) "
                                + "VALUES (:name, :visibility, 1, 0, 0, "
                                + "CONCAT('ann0723-', LEFT(REPLACE(UUID(),'-',''),8)), NOW(), NOW())")
                .setParameter("name", name)
                .setParameter("visibility", visibility)
                .executeUpdate();
        Long id = ((Number) em.createNativeQuery("SELECT id FROM teams WHERE name = :name")
                .setParameter("name", name)
                .getSingleResult()).longValue();
        teamIds.add(id);
        return id;
    }

    private Long insertOrganization(String label) {
        String name = "ANN0723 " + label + " " + key;
        em.createNativeQuery(
                        "INSERT INTO organizations (name, org_type, visibility, hierarchy_visibility, "
                                + "supporter_enabled, version, slug, created_at, updated_at) "
                                + "VALUES (:name, 'OTHER', 'PUBLIC', 'NONE', 1, 0, "
                                + "CONCAT('ann0723o-', LEFT(REPLACE(UUID(),'-',''),8)), NOW(), NOW())")
                .setParameter("name", name)
                .executeUpdate();
        Long id = ((Number) em.createNativeQuery("SELECT id FROM organizations WHERE name = :name")
                .setParameter("name", name)
                .getSingleResult()).longValue();
        orgIds.add(id);
        return id;
    }
}
