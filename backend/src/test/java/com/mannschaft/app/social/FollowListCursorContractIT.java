package com.mannschaft.app.social;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.social.entity.FollowEntity;
import com.mannschaft.app.social.entity.UserSocialProfileEntity;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.ExtendedScopeClosed;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import com.mannschaft.app.support.test.BoundSqlCapture;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * CMP-260909-1141 試練: 既存4一覧の実HTTP契約。新製品クラスには依存しない。
 *
 * <p>AC1/2/3=meta・seek・size境界、AC4=実Securityフィルタ/公開設定、AC5=SQL前絞り、
 * AC6=表示する関係の方向/公開情報を検査する。共通MOCK基底・実MySQLをそのまま使い、
 * 新構成キー/コンテナ/認可モックを追加しない。製品未実装ではHTTP応答のmeta等の表明でREDになる。
 * FEのretry・画面リンク、EXPLAIN、実機は後続工程で検査し、本試験の合格で代替しない。</p>
 */
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-260909-1141 フォロー4一覧カーソル契約（実装前試練）")
class FollowListCursorContractIT extends AbstractMySqlIntegrationTest {
    private static final LocalDateTime AT = LocalDateTime.of(2026, 11, 20, 12, 0);
    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper mapper;
    @PersistenceContext private EntityManager em;
    private Long owner;
    private Long viewer;

    enum Api {
        SELF_FOLLOWING(true, true), SELF_FOLLOWERS(true, false),
        USER_FOLLOWING(false, true), USER_FOLLOWERS(false, false);
        final boolean self;
        final boolean following;
        Api(boolean self, boolean following) { this.self = self; this.following = following; }
        String path(Long target) {
            return (self ? "/api/v1/social/follows/" : "/api/v1/users/" + target + "/")
                    + (following ? "following" : "followers");
        }
        int maximum() { return self ? 100 : 50; }
    }

    @BeforeEach
    void fixture() {
        owner = FollowListTestFixture.activeUser(em);
        viewer = FollowListTestFixture.activeUser(em);
        em.flush();
    }

    @ParameterizedTest
    @EnumSource(Api.class)
    @DisplayName("AC1: 0件にもmetaがあり、空・終端null・既定20を返す")
    void emptyHasTerminalMeta(Api api) throws Exception {
        JsonNode page = page(api, owner, null, null);
        assertMeta(page, 20, false);
        assertThat(page.path("data").size()).isZero();
    }

    @ParameterizedTest
    @EnumSource(Api.class)
    @DisplayName("AC1: 20件ちょうどなら継続なし")
    void exactTwentyIsTerminal(Api api) throws Exception {
        add(api, 20, FollowerType.USER, AT);
        JsonNode page = page(api, owner, null, null);
        assertMeta(page, 20, false);
        assertThat(page.path("data").size()).isEqualTo(20);
    }

    @ParameterizedTest
    @EnumSource(Api.class)
    @DisplayName("AC1/2: 同一createdAtの21件をID降順で重複欠落なく20+1件取得")
    void twentyOneUsesStableSeek(Api api) throws Exception {
        List<Long> expected = add(api, 21, FollowerType.USER, AT);
        expected.sort(Comparator.reverseOrder());
        JsonNode first = page(api, owner, null, null);
        assertMeta(first, 20, true);
        assertThat(ids(first)).containsExactlyElementsOf(expected.subList(0, 20));
        JsonNode second = page(api, owner, "20", first.path("meta").path("nextCursor").asText());
        assertMeta(second, 20, false);
        assertThat(ids(second)).containsExactly(expected.get(20));
    }

    @ParameterizedTest
    @EnumSource(Api.class)
    @DisplayName("AC2: 境界削除・新着追加後も元の残行を返し、新着はrefreshで現れる")
    void deletedBoundaryAndNewArrivalDoNotShiftContinuation(Api api) throws Exception {
        List<Long> expected = add(api, 21, FollowerType.USER, AT);
        expected.sort(Comparator.reverseOrder());
        JsonNode first = page(api, owner, "20", null);
        assertMeta(first, 20, true);
        String cursor = first.path("meta").path("nextCursor").asText();
        em.remove(em.find(FollowEntity.class, expected.get(19)));
        Long arrival = add(api, 1, FollowerType.USER, AT.plusSeconds(1)).getFirst();
        em.flush();
        JsonNode continuation = page(api, owner, "20", cursor);
        assertMeta(continuation, 20, false);
        assertThat(ids(continuation)).containsExactly(expected.get(20));
        assertThat(ids(page(api, owner, "20", null))).contains(arrival);
    }

    @ParameterizedTest
    @EnumSource(Api.class)
    @DisplayName("AC3: 自己100+1／他人50+1で内部size+1を再clampせず継続できる")
    void maximumStillFetchesLookahead(Api api) throws Exception {
        int maximum = api.maximum();
        List<Long> expected = add(api, maximum + 1, FollowerType.USER, AT);
        expected.sort(Comparator.reverseOrder());
        JsonNode first = page(api, owner, Integer.toString(maximum), null);
        assertMeta(first, maximum, true);
        assertThat(ids(first)).containsExactlyElementsOf(expected.subList(0, maximum));
        JsonNode second = page(api, owner, Integer.toString(maximum), first.path("meta").path("nextCursor").asText());
        assertMeta(second, maximum, false);
        assertThat(ids(second)).containsExactly(expected.get(maximum));
    }

    @ParameterizedTest
    @EnumSource(Api.class)
    @DisplayName("AC3: 既存size<=0の20補正と上限超過の丸めを維持")
    void sizeCompatibility(Api api) throws Exception {
        for (String size : List.of("0", "-1")) assertMeta(page(api, owner, size, null), 20, false);
        assertMeta(page(api, owner, "2147483647", null), api.maximum(), false);
        assertThat(request(api, owner, "1.5", null).getResponse().getStatus()).isEqualTo(400);
    }

    @ParameterizedTest
    @EnumSource(Api.class)
    @DisplayName("AC3: 不正・過大cursorは400 COMMON_001で例外詳細を漏らさない")
    void malformedCursorsAreClientErrors(Api api) throws Exception {
        List<String> cursors = new ArrayList<>(List.of("not@base64", "a".repeat(4097)));
        for (String json : List.of("null", "[]", "1", "{}", "{\"createdAt\":null,\"id\":1}",
                "{\"createdAt\":\"2026-11-20T12:00:00\",\"id\":0}",
                "{\"createdAt\":\"2026-11-20T12:00:00\",\"id\":\"1\"}",
                "{\"createdAt\":\"0999-01-01T00:00:00\",\"id\":1}",
                "{\"createdAt\":\"2026-11-20T12:00:00\",\"id\":9223372036854775808}",
                "{\"createdAt\":\"2026-11-20T12:00:00\",\"id\":1,\"id\":2}",
                "{\"createdAt\":\"2026-11-20T12:00:00.123456789\",\"id\":1}",
                "{\"createdAt\":\"2026-11-20T12:00:00\",\"id\":1} []")) {
            cursors.add(Base64.getUrlEncoder().withoutPadding().encodeToString(json.getBytes(StandardCharsets.UTF_8)));
        }
        for (String cursor : cursors) {
            MvcResult result = request(api, owner, "20", cursor);
            assertThat(result.getResponse().getStatus()).as("不正cursorは500でなく400").isEqualTo(400);
            JsonNode body = mapper.readTree(result.getResponse().getContentAsString());
            assertThat(body.path("error").path("code").asText()).isEqualTo("COMMON_001");
            assertThat(result.getResponse().getContentAsString()).doesNotContain("Exception", "SELECT", "java.lang");
        }
    }

    @ParameterizedTest
    @EnumSource(Api.class)
    @DisplayName("AC4: 未認証は実Securityフィルタで401")
    void anonymousIsUnauthorized(Api api) throws Exception {
        assertThat(mockMvc.perform(get(api.path(owner))).andReturn().getResponse().getStatus()).isEqualTo(401);
    }

    @ParameterizedTest
    @EnumSource(value = Api.class, names = {"SELF_FOLLOWING", "SELF_FOLLOWERS"})
    @DisplayName("AC4: 自己一覧は別利用者の関係を混ぜず、対象IDクエリでも切り替わらない")
    void selfScopeCannotBeOverridden(Api api) throws Exception {
        List<Long> own = add(api, 1, FollowerType.USER, AT);
        Long unrelated = FollowListTestFixture.activeUser(em);
        Long other = FollowListTestFixture.activeUser(em);
        FollowListTestFixture.relation(em, FollowerType.USER, unrelated, FollowerType.USER, other, AT);
        em.flush();
        JsonNode body = mapper.readTree(mockMvc.perform(get(api.path(owner)).with(user(owner.toString()))
                .param("userId", unrelated.toString()).param("followerId", unrelated.toString())
                .param("followedId", unrelated.toString())).andReturn().getResponse().getContentAsString());
        assertThat(ids(body)).containsExactlyElementsOf(own);
    }

    @ParameterizedTest
    @EnumSource(value = Api.class, names = {"USER_FOLLOWING", "USER_FOLLOWERS"})
    @DisplayName("AC4: PRIVATEは本人のみ、拒否対象の不正cursorより認可が先")
    void privateAuthorizationPrecedesCursor(Api api) throws Exception {
        visibility("PRIVATE");
        assertThat(request(api, viewer, "20", "invalid@cursor").getResponse().getStatus()).isEqualTo(403);
        assertMeta(page(api, owner, "20", null), 20, false);
    }

    @ParameterizedTest
    @EnumSource(value = Api.class, names = {"USER_FOLLOWING", "USER_FOLLOWERS"})
    @DisplayName("AC4: FRIENDS_ONLYは相互のみ、次ページでも公開設定を再評価")
    void mutualFollowAndEveryPageAuthorization(Api api) throws Exception {
        add(api, 21, FollowerType.USER, AT);
        visibility("FRIENDS_ONLY");
        assertThat(request(api, viewer, "20", null).getResponse().getStatus()).isEqualTo(403);
        FollowListTestFixture.relation(em, FollowerType.USER, owner, FollowerType.USER, viewer, AT);
        assertThat(request(api, viewer, "20", null).getResponse().getStatus()).isEqualTo(403);
        FollowListTestFixture.relation(em, FollowerType.USER, viewer, FollowerType.USER, owner, AT);
        JsonNode first = page(api, viewer, "20", null);
        assertMeta(first, 20, true);
        visibility("PRIVATE");
        assertThat(request(api, viewer, "20", first.path("meta").path("nextCursor").asText())
                .getResponse().getStatus()).isEqualTo(403);
    }

    @ParameterizedTest
    @EnumSource(Api.class)
    @ExtendedScopeClosed
    @DisplayName("AC5: 閉鎖中は先頭の除外型が多数でもUSERを先に絞って20+1件取得")
    void usersOnlyBeforeSeekAndLimit(Api api) throws Exception {
        List<Long> users = add(api, 21, FollowerType.USER, AT);
        add(api, 25, FollowerType.TEAM, AT.plusSeconds(1));
        users.sort(Comparator.reverseOrder());
        JsonNode first = page(api, owner, "20", null);
        assertMeta(first, 20, true);
        assertThat(ids(first)).containsExactlyElementsOf(users.subList(0, 20));
        JsonNode next = page(api, owner, "20", first.path("meta").path("nextCursor").asText());
        assertThat(ids(next)).containsExactly(users.get(20));
    }

    @ParameterizedTest
    @EnumSource(Api.class)
    @DisplayName("AC5: 開放中はUSER以外の既存関係も保持する")
    void openModeRetainsAllRelationTypes(Api api) throws Exception {
        List<Long> expected = new ArrayList<>(add(api, 1, FollowerType.USER, AT));
        expected.addAll(add(api, 1, FollowerType.TEAM, AT));
        expected.addAll(add(api, 1, FollowerType.ORGANIZATION, AT));
        expected.sort(Comparator.reverseOrder());
        JsonNode page = page(api, owner, "20", null);
        assertMeta(page, 20, false);
        assertThat(ids(page)).containsExactlyElementsOf(expected);
    }

    @ParameterizedTest
    @EnumSource(Api.class)
    @DisplayName("AC6: 公開表示名・有効handleを関係の相手側から補完し、法的氏名は漏らさない")
    void publicDisplayUsesCorrectActor(Api api) throws Exception {
        Long actor = FollowListTestFixture.activeUser(em);
        em.createQuery("UPDATE UserEntity u SET u.displayName = :name, u.avatarUrl = :avatar WHERE u.id = :id")
                .setParameter("name", "公開表示名").setParameter("avatar", null)
                .setParameter("id", actor).executeUpdate();
        String handle = "follow-list-" + actor;
        em.persist(UserSocialProfileEntity.builder().userId(actor).handle(handle)
                .displayName("プロフィール表示名").isActive(true).build());
        FollowEntity relation = api.following
                ? FollowListTestFixture.relation(em, FollowerType.USER, owner, FollowerType.USER, actor, AT)
                : FollowListTestFixture.relation(em, FollowerType.USER, actor, FollowerType.USER, owner, AT);
        JsonNode row = page(api, owner, "20", null).path("data").get(0);
        assertThat(row.path("id").asLong()).isEqualTo(relation.getId());
        assertThat(row.path(api.following ? "followedId" : "followerId").asLong()).isEqualTo(actor);
        assertThat(row.path("displayName").asText()).isEqualTo("公開表示名");
        assertThat(row.path("avatarUrl").isNull()).isTrue();
        assertThat(row.path("handle").asText()).isEqualTo(handle);
        assertThat(row.has("lastName")).isFalse();
        assertThat(row.has("firstName")).isFalse();
    }

    @ParameterizedTest
    @EnumSource(Api.class)
    @DisplayName("AC6: 無効USERは関係行を保持し、表示名・画像・handle・slugは中立null")
    void inactiveActorKeepsNeutralRelation(Api api) throws Exception {
        Long actor = FollowListTestFixture.activeUser(em);
        em.createQuery("UPDATE UserEntity u SET u.status = :status WHERE u.id = :id")
                .setParameter("status", com.mannschaft.app.auth.entity.UserEntity.UserStatus.FROZEN)
                .setParameter("id", actor).executeUpdate();
        FollowEntity relation = api.following
                ? FollowListTestFixture.relation(em, FollowerType.USER, owner, FollowerType.USER, actor, AT)
                : FollowListTestFixture.relation(em, FollowerType.USER, actor, FollowerType.USER, owner, AT);
        JsonNode row = page(api, owner, "20", null).path("data").get(0);
        assertThat(row.path("id").asLong()).isEqualTo(relation.getId());
        for (String field : List.of("displayName", "avatarUrl", "handle", "slug")) {
            assertThat(row.path(field).isNull()).as("無効対象の%s", field).isTrue();
        }
    }

    @ParameterizedTest
    @EnumSource(Api.class)
    @DisplayName("AC6: PUBLICのチーム・組織は表示名とslugを相手側から補完する")
    void publicScopeDisplayUsesCorrectActor(Api api) throws Exception {
        for (FollowerType type : List.of(FollowerType.TEAM, FollowerType.ORGANIZATION)) {
            Long actor = scopeActor(type);
            FollowEntity relation = scopeRelation(api, type, actor);
            JsonNode row = rowById(page(api, owner, "20", null), relation.getId());
            assertThat(row.path("displayName").asText()).isEqualTo("公開スコープ" + type);
            assertThat(row.path("slug").asText()).startsWith("follow-list-scope-");
            assertThat(row.path(api.following ? "followedType" : "followerType").asText()).isEqualTo(type.name());
        }
    }

    @ParameterizedTest
    @EnumSource(Api.class)
    @DisplayName("AC6: 非公開・準備中・archive・削除スコープも中立な関係行を残す")
    void unavailableScopeDoesNotLeakDisplay(Api api) throws Exception {
        for (FollowerType type : List.of(FollowerType.TEAM, FollowerType.ORGANIZATION)) {
            for (String state : List.of("private", "provisioned", "archived", "deleted")) {
                Long actor = scopeActor(type);
                String assignment = switch (state) {
                    case "private" -> type == FollowerType.TEAM ? "visibility = 'MEMBERS_AND_ABOVE'" : "visibility = 'PRIVATE'";
                    case "provisioned" -> "lifecycle_status = 'PROVISIONED'";
                    case "archived" -> "archived_at = :at";
                    default -> "deleted_at = :at";
                };
                String table = type == FollowerType.TEAM ? "teams" : "organizations";
                var update = em.createNativeQuery("UPDATE " + table + " SET " + assignment + " WHERE id = :id")
                        .setParameter("id", actor);
                if (state.equals("archived") || state.equals("deleted")) update.setParameter("at", AT);
                update.executeUpdate();
                FollowEntity relation = scopeRelation(api, type, actor);
                JsonNode row = rowById(page(api, owner, "20", null), relation.getId());
                for (String field : List.of("displayName", "avatarUrl", "handle", "slug")) {
                    assertThat(row.path(field).isNull()).as("%s/%sの%s", type, state, field).isTrue();
                }
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Api.class)
    @DisplayName("AC7: 公開表示補完のSELECT数は1行から20行へ線形増加しない")
    void displayInformationIsBatched(Api api) throws Exception {
        add(api, 21, FollowerType.USER, AT);
        em.clear();
        long small;
        try (BoundSqlCapture.Window capture = BoundSqlCapture.open()) {
            assertMeta(page(api, owner, "1", null), 1, true);
            small = capture.statements().stream().filter(FollowListCursorContractIT::displaySelect).count();
        }
        em.clear();
        try (BoundSqlCapture.Window capture = BoundSqlCapture.open()) {
            JsonNode largePage = page(api, owner, "20", null);
            assertMeta(largePage, 20, true);
            assertThat(largePage.path("data").get(0).path("displayName").isTextual()).isTrue();
            long large = capture.statements().stream().filter(FollowListCursorContractIT::displaySelect).count();
            assertThat(large).isPositive();
            assertThat(large).as("件数増加は公開情報の行ごとSELECTを増やさない").isLessThanOrEqualTo(small + 3);
        }
    }

    @ParameterizedTest
    @EnumSource(Api.class)
    @DisplayName("AC7: 最終4API経路のfirst/seek実SQLとbind型・実効limitを証跡化する")
    void captureActualPageSql(Api api) throws Exception {
        capturePageSql(api, "open");
    }

    @ParameterizedTest
    @EnumSource(Api.class)
    @ExtendedScopeClosed
    @DisplayName("AC7: 閉鎖時も型集合を先に絞ったfirst/seek SQLを証跡化する")
    void captureActualClosedPageSql(Api api) throws Exception {
        capturePageSql(api, "closed");
    }

    private void capturePageSql(Api api, String mode) throws Exception {
        add(api, 21, FollowerType.USER, AT);
        var observed = new ArrayList<PageSqlObservation>();
        String cursor;
        try (BoundSqlCapture.Window capture = BoundSqlCapture.open()) {
            JsonNode first = page(api, owner, "20", null);
            assertMeta(first, 20, true);
            cursor = first.path("meta").path("nextCursor").asText();
            observed.add(pageStatement("first", capture));
        }
        try (BoundSqlCapture.Window capture = BoundSqlCapture.open()) {
            JsonNode next = page(api, owner, "20", cursor);
            assertMeta(next, 20, false);
            observed.add(pageStatement("seek", capture));
        }
        var output = java.nio.file.Path.of("build/reports/tests/follow-list-sql/sql-" + api.name() + "-" + mode + ".json");
        java.nio.file.Files.createDirectories(output.getParent());
        java.nio.file.Files.writeString(output, mapper.writerWithDefaultPrettyPrinter()
                .writeValueAsString(java.util.Map.of("api", api.name(), "targetId", owner, "statements", observed)));
        // 型が取得不能でも実SQLと実Query classを先に残し、未知値を成功に読み替えない。
        for (PageSqlObservation statement : observed) {
            String sql = statement.sql().toLowerCase(java.util.Locale.ROOT);
            assertThat(sql).contains("created_at desc", "id desc", "limit 21").doesNotContain(" offset ", " is null");
            assertThat(statement.parameterTypes()).isNotEmpty().doesNotContain("UNKNOWN");
        }
    }

    private PageSqlObservation pageStatement(String phase, BoundSqlCapture.Window capture) {
        var statement = capture.boundStatements().stream()
                .filter(item -> item.sql().toLowerCase(java.util.Locale.ROOT).contains(" from follows "))
                .filter(item -> item.sql().toLowerCase(java.util.Locale.ROOT).contains(" order by "))
                .findFirst().orElseThrow();
        return new PageSqlObservation(phase, statement.sql(), statement.parameterTypes(), statement.queryClass());
    }

    private record PageSqlObservation(String phase, String sql, List<String> parameterTypes, String queryClass) {}

    private static boolean displaySelect(String sql) {
        String normalized = sql.toLowerCase(java.util.Locale.ROOT);
        return normalized.startsWith("select") && (normalized.contains(" users ")
                || normalized.contains(" user_social_profiles ") || normalized.contains(" teams ")
                || normalized.contains(" organizations "));
    }

    private Long scopeActor(FollowerType type) {
        String slug = "follow-list-scope-" + java.util.UUID.randomUUID().toString().substring(0, 8);
        Long id = type == FollowerType.TEAM
                ? TeamOrgFixtureHelper.insertTeam(em, "公開スコープ" + type, slug)
                : TeamOrgFixtureHelper.insertOrganization(em, "公開スコープ" + type, slug);
        String table = type == FollowerType.TEAM ? "teams" : "organizations";
        em.createNativeQuery("UPDATE " + table + " SET lifecycle_status = 'ACTIVE' WHERE id = :id")
                .setParameter("id", id).executeUpdate();
        return id;
    }

    private FollowEntity scopeRelation(Api api, FollowerType type, Long actor) {
        return api.following
                ? FollowListTestFixture.relation(em, FollowerType.USER, owner, type, actor, AT)
                : FollowListTestFixture.relation(em, type, actor, FollowerType.USER, owner, AT);
    }

    private static JsonNode rowById(JsonNode page, Long id) {
        for (JsonNode row : page.path("data")) if (row.path("id").asLong() == id) return row;
        throw new AssertionError("中立な関係行も一覧に保持する: " + id);
    }
    private List<Long> add(Api api, int count, FollowerType type, LocalDateTime at) {
        List<Long> ids = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            Long actor = FollowListTestFixture.activeUser(em);
            FollowEntity relation = api.following
                    ? FollowListTestFixture.relation(em, FollowerType.USER, owner, type, actor, at)
                    : FollowListTestFixture.relation(em, type, actor, FollowerType.USER, owner, at);
            ids.add(relation.getId());
        }
        em.flush();
        return ids;
    }

    private void visibility(String value) {
        em.flush();
        em.createNativeQuery("UPDATE users SET follow_list_visibility = :value WHERE id = :id")
                .setParameter("value", value).setParameter("id", owner).executeUpdate();
        em.clear();
    }

    private MvcResult request(Api api, Long requester, String size, String cursor) throws Exception {
        em.flush();
        var request = get(api.path(owner)).with(user(requester.toString()));
        if (size != null) request.param("size", size);
        if (cursor != null) request.param("cursor", cursor);
        return mockMvc.perform(request).andReturn();
    }

    private JsonNode page(Api api, Long requester, String size, String cursor) throws Exception {
        MvcResult result = request(api, requester, size, cursor);
        assertThat(result.getResponse().getStatus()).as("一覧HTTP200").isEqualTo(200);
        return mapper.readTree(result.getResponse().getContentAsString());
    }

    private static List<Long> ids(JsonNode page) {
        List<Long> ids = new ArrayList<>();
        page.path("data").forEach(row -> ids.add(row.path("id").asLong()));
        return ids;
    }

    private static void assertMeta(JsonNode page, int limit, boolean hasNext) {
        assertThat(page.has("meta")).as("HTTP応答にcursor metaが必要").isTrue();
        JsonNode meta = page.path("meta");
        assertThat(meta.path("limit").asInt()).isEqualTo(limit);
        assertThat(meta.path("hasNext").asBoolean()).isEqualTo(hasNext);
        assertThat(meta.has("nextCursor")).isTrue();
        if (hasNext) assertThat(meta.path("nextCursor").isTextual()).isTrue();
        else assertThat(meta.path("nextCursor").isNull()).isTrue();
    }
}
