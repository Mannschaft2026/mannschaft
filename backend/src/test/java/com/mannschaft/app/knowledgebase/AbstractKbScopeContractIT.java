package com.mannschaft.app.knowledgebase;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.knowledgebase.entity.KbPageEntity;
import com.mannschaft.app.knowledgebase.entity.KbPageRevisionEntity;
import com.mannschaft.app.knowledgebase.repository.KbPageRepository;
import com.mannschaft.app.knowledgebase.repository.KbPageRevisionRepository;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.ScopeLifecycleRaceTestSupport;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

/**
 * CMP-261227-1423: ナレッジベースの契約と認可の IT。チームと組織は仕様が同一なので、同じ検査を
 * {@link KbTeamScopeContractIT} と {@link KbOrganizationScopeContractIT} の両方で走らせる。
 *
 * <p>同時作成・楽観ロックの番号・全文検索はコミット後の値で確かめる必要があるため、試験をトランザクションで包まず、
 * 作った行を {@link #cleanUp} で消す。</p>
 */
abstract class AbstractKbScopeContractIT extends AbstractMySqlIntegrationTest {

    enum Actor { ADMIN, DEPUTY_ADMIN, MEMBER, SUPPORTER, OUTSIDER, OTHER_ADMIN, FORMER_ADMIN, SYSTEM_ADMIN }

    record Res(int status, JsonNode body) {
        JsonNode data() {
            return body.path("data");
        }

        String code() {
            return body.path("error").path("code").asText(null);
        }

        List<Long> ids() {
            List<Long> ids = new ArrayList<>();
            data().forEach(n -> ids.add(n.path("id").asLong()));
            return ids;
        }
    }

    @Autowired protected MockMvc mvc;
    @Autowired protected ObjectMapper objectMapper;
    @Autowired protected KbPageRepository pageRepository;
    @Autowired protected KbPageRevisionRepository revisionRepository;
    @Autowired protected JdbcTemplate jdbc;
    @Autowired protected PlatformTransactionManager transactionManager;
    @PersistenceContext protected EntityManager em;

    protected final Map<Actor, Long> users = new HashMap<>();
    protected Long scopeId;
    protected Long otherScopeId;

    abstract ScopeType scopeType();

    private ScopeType oppositeType() {
        return scopeType() == ScopeType.TEAM ? ScopeType.ORGANIZATION : ScopeType.TEAM;
    }

    protected String base() {
        return (scopeType() == ScopeType.TEAM ? "/api/v1/teams/" : "/api/v1/organizations/")
                + scopeId + "/knowledge-base";
    }

    private String scopeTable() {
        return scopeType() == ScopeType.TEAM ? "teams" : "organizations";
    }

    private Long insertScope(String name, String slug) {
        return scopeType() == ScopeType.TEAM ? TeamOrgFixtureHelper.insertTeam(em, name, slug)
                : TeamOrgFixtureHelper.insertOrganization(em, name, slug);
    }

    private void grant(Actor actor, Long scope, String role) {
        MembershipTestHelper.insertUserRole(em, users.get(actor), role,
                scopeType() == ScopeType.TEAM ? scope : null, scopeType() == ScopeType.TEAM ? null : scope);
    }

    @BeforeEach
    void setUpScope() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        long baseId = 9_800_000_000L + ThreadLocalRandom.current().nextLong(0, 9_000_000L) * 20;
        tx(() -> {
            scopeId = insertScope("KB契約" + suffix, "kbc-" + suffix);
            otherScopeId = insertScope("KB契約他" + suffix, "kbo-" + suffix);
            for (Actor actor : Actor.values()) {
                Long id = baseId + actor.ordinal();
                MembershipTestHelper.insertActiveUser(em, id);
                users.put(actor, id);
            }
            for (Actor actor : List.of(Actor.ADMIN, Actor.DEPUTY_ADMIN, Actor.MEMBER)) {
                MembershipTestHelper.insertMembership(em, users.get(actor), scopeType(), scopeId, RoleKind.MEMBER);
            }
            MembershipTestHelper.insertMembership(em, users.get(Actor.SUPPORTER), scopeType(), scopeId, RoleKind.SUPPORTER);
            MembershipTestHelper.insertMembership(em, users.get(Actor.OTHER_ADMIN), scopeType(), otherScopeId, RoleKind.MEMBER);
            grant(Actor.ADMIN, scopeId, "ADMIN");
            grant(Actor.DEPUTY_ADMIN, scopeId, "DEPUTY_ADMIN");
            grant(Actor.OTHER_ADMIN, otherScopeId, "ADMIN");
            grant(Actor.FORMER_ADMIN, scopeId, "ADMIN"); // 在籍を失い、ロールの行だけが残った元管理者
            MembershipTestHelper.insertUserRole(em, users.get(Actor.SYSTEM_ADMIN), "SYSTEM_ADMIN", null, null);
        });
    }

    @AfterEach
    void cleanUp() {
        List<Long> scopes = List.of(scopeId, otherScopeId);
        for (Long scope : scopes) {
            jdbc.update("DELETE FROM kb_page_favorites WHERE kb_page_id IN (SELECT id FROM kb_pages WHERE scope_id = ?)", scope);
            jdbc.update("DELETE FROM kb_page_revisions WHERE kb_page_id IN (SELECT id FROM kb_pages WHERE scope_id = ?)", scope);
            jdbc.update("DELETE FROM kb_page_pins WHERE scope_id = ?", scope);
            jdbc.update("UPDATE kb_pages SET parent_id = NULL WHERE scope_id = ?", scope);
            jdbc.update("DELETE FROM kb_pages WHERE scope_id = ?", scope);
            jdbc.update("DELETE FROM kb_templates WHERE scope_id = ?", scope);
            jdbc.update("DELETE FROM memberships WHERE scope_type = ? AND scope_id = ?", scopeType().name(), scope);
        }
        for (Long userId : users.values()) {
            jdbc.update("DELETE FROM user_favorites WHERE user_id = ?", userId);
            jdbc.update("DELETE FROM user_roles WHERE user_id = ?", userId);
        }
        String table = scopeType() == ScopeType.TEAM ? "teams" : "organizations";
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            for (Long scope : scopes) {
                ScopeLifecycleRaceTestSupport.deleteOwnedLockIfPresent(em, scopeType().name(), scope);
                jdbc.update("DELETE FROM " + table + " WHERE id = ?", scope);
            }
        });
        users.values().forEach(userId -> jdbc.update("DELETE FROM users WHERE id = ?", userId));
    }

    // ───────── AC-1 / AC-2 / AC-23 作成と slug ─────────

    @Test
    @DisplayName("AC-1: slug を送らずに作成すると 201 で、slug は英小文字・数字・ハイフンだけ（日本語だけ・英数・記号だけの題）")
    void slugなしで作成できる() throws Exception {
        for (String title : List.of("引き継ぎ資料", "Onboarding Guide 2026", "---", "！？")) {
            Res res = create(Actor.ADMIN, title, Map.of());
            assertThat(res.status()).as(title).isEqualTo(201);
            assertThat(res.data().path("slug").asText()).as(title).matches("[a-z0-9-]+");
        }
        assertThat(create(Actor.ADMIN, "Chapter 1 General", Map.of()).data().path("slug").asText())
                .isEqualTo("chapter-1-general");
    }

    @Test
    @DisplayName("AC-2: 同じ題で続けて作成しても slug が異なる。明示した slug の重複は 409・不正形式は 400")
    void 同じ題のslugは重ならない() throws Exception {
        List<String> slugs = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            slugs.add(create(Actor.ADMIN, "FAQ", Map.of()).data().path("slug").asText());
            create(Actor.ADMIN, "よくある質問", Map.of());
        }
        assertThat(slugs).containsExactly("faq", "faq-2", "faq-3");
        assertThat(jdbc.queryForObject("SELECT COUNT(DISTINCT slug) FROM kb_pages WHERE scope_id = ?", Integer.class, scopeId))
                .isEqualTo(6);

        Res duplicated = create(Actor.ADMIN, "別の題", Map.of("slug", "faq"));
        assertThat(duplicated.status()).isEqualTo(409);
        assertThat(duplicated.code()).isEqualTo("KB_003");
        assertThat(create(Actor.ADMIN, "別の題", Map.of("slug", "Bad Slug")).status()).isEqualTo(400);
        assertThat(create(Actor.ADMIN, "別の題", Map.of("slug", "")).status()).isEqualTo(400);
        assertThat(create(Actor.ADMIN, "別の題", Map.of("slug", "own-slug")).data().path("slug").asText()).isEqualTo("own-slug");
    }

    @Test
    @DisplayName("AC-23: 200 字の題でも slug は 200 字以内で、続けて作っても重複しない")
    void 長い題のslug() throws Exception {
        String first = create(Actor.ADMIN, "a".repeat(200), Map.of()).data().path("slug").asText();
        String second = create(Actor.ADMIN, "a".repeat(200), Map.of()).data().path("slug").asText();
        assertThat(first).hasSizeBetween(1, 200);
        assertThat(second).hasSizeBetween(1, 200).isNotEqualTo(first);
    }

    @Test
    @DisplayName("AC-23: 同じ題の同時作成は全て 201 で slug が重複しない（2 巡目も待たされない＝直列化の鍵が残らない）")
    void 同時作成でもslugが重複しない() throws Exception {
        assertThat(create(Actor.ADMIN, "先", Map.of("slug", "taken")).status()).isEqualTo(201);
        assertThat(create(Actor.ADMIN, "後", Map.of("slug", "taken")).status()).isEqualTo(409); // 巻き戻しの経路
        Set<String> slugs = new HashSet<>();
        for (int round = 0; round < 2; round++) {
            for (Res res : concurrently(6, () -> create(Actor.ADMIN, "Same Title", Map.of()))) {
                assertThat(res.status()).isEqualTo(201);
                slugs.add(res.data().path("slug").asText());
            }
        }
        assertThat(slugs).hasSize(12);
    }

    @Test
    @DisplayName("AC-23: 同じ slug を明示した同時作成は 1 件だけ 201・残りは 409")
    void 明示slugの同時作成() throws Exception {
        List<Integer> statuses = concurrently(4, () -> create(Actor.ADMIN, "題", Map.of("slug", "race"))).stream()
                .map(Res::status).sorted().toList();
        assertThat(statuses).containsExactly(201, 409, 409, 409);
    }

    @Test
    @DisplayName("AC-1: 作成・公開・更新の応答の version は保存後の値（続けて保存しても 409 にならない）")
    void 応答のversionで続けて保存できる() throws Exception {
        JsonNode created = create(Actor.ADMIN, "題", Map.of()).data();
        long id = created.path("id").asLong();
        JsonNode updated = update(Actor.ADMIN, id, "題2", "本文", null, created.path("version").asLong()).data();
        assertThat(updated.path("title").asText()).isEqualTo("題2");
        JsonNode published = call(Actor.ADMIN, HttpMethod.PATCH, "/pages/" + id + "/publish", null).data();
        assertThat(published.path("status").asText()).isEqualTo("PUBLISHED");
        assertThat(update(Actor.ADMIN, id, "題3", "本文", null, published.path("version").asLong()).status()).isEqualTo(200);
        JsonNode archived = call(Actor.ADMIN, HttpMethod.PATCH, "/pages/" + id + "/archive", null).data();
        assertThat(archived.path("status").asText()).isEqualTo("ARCHIVED");
        assertThat(call(Actor.ADMIN, HttpMethod.PATCH, "/pages/" + id + "/publish", null).data().path("status").asText())
                .isEqualTo("PUBLISHED");
    }

    // ───────── AC-4 移動 ─────────

    @Test
    @DisplayName("AC-4: 自分・子孫を親にすると KB_005、深さ 10 は成功・11 は KB_004、他スコープの親は 404")
    void 移動の境界() throws Exception {
        List<Long> chain = new ArrayList<>();
        Long parent = null;
        for (int depth = 0; depth <= 10; depth++) {
            parent = page("深さ" + depth, parent, PageAccessLevel.ALL_MEMBERS, PageStatus.PUBLISHED);
            chain.add(parent);
        }
        Long leaf = page("葉", null, PageAccessLevel.ALL_MEMBERS, PageStatus.PUBLISHED);
        Long subtree = page("枝", null, PageAccessLevel.ALL_MEMBERS, PageStatus.PUBLISHED);
        Long subtreeChild = page("枝の子", subtree, PageAccessLevel.ALL_MEMBERS, PageStatus.PUBLISHED);

        assertThat(move(chain.get(0), chain.get(0)).code()).isEqualTo("KB_005");
        assertThat(move(chain.get(0), chain.get(3)).code()).isEqualTo("KB_005");
        assertThat(move(leaf, chain.get(10)).code()).isEqualTo("KB_004");
        assertThat(move(subtree, chain.get(9)).code()).as("子が深さ 11 になる").isEqualTo("KB_004");
        assertThat(move(leaf, chain.get(9)).status()).isEqualTo(204);
        assertThat(depthOf(leaf)).isEqualTo(10);
        assertThat(move(subtree, chain.get(8)).status()).isEqualTo(204);
        assertThat(depthOf(subtreeChild)).isEqualTo(10);
        assertThat(move(subtree, null).status()).isEqualTo(204);
        assertThat(depthOf(subtreeChild)).isEqualTo(1);

        assertThat(create(Actor.ADMIN, "深さ11", Map.of("parentId", chain.get(10))).code()).isEqualTo("KB_004");
        for (Long foreign : foreignPages()) {
            assertThat(move(leaf, foreign).status()).isEqualTo(404);
            assertThat(create(Actor.ADMIN, "越境の子", Map.of("parentId", foreign)).status()).isEqualTo(404);
        }
    }

    // ───────── AC-5 検索 ─────────

    @Test
    @DisplayName("AC-5: 記号を含む検索語でも 500 にならず、記号を文字として探す。空白だけは 400")
    void 記号を含む検索() throws Exception {
        Long cpp = page("C++ 入門", null, "書き方", PageAccessLevel.ALL_MEMBERS, PageStatus.PUBLISHED);
        Long quoted = page("引用符", null, "これは \"abc の説明", PageAccessLevel.ALL_MEMBERS, PageStatus.PUBLISHED);
        Long hyphen = page("ハイフン", null, "a-b の表記", PageAccessLevel.ALL_MEMBERS, PageStatus.PUBLISHED);
        Long percent = page("達成率", null, "100% と snake_case と back\\slash", PageAccessLevel.ALL_MEMBERS, PageStatus.PUBLISHED);
        Long manual = page("引き継ぎ手順", null, "鍵の受け渡し", PageAccessLevel.ALL_MEMBERS, PageStatus.PUBLISHED);

        Map<String, List<Long>> expected = new LinkedHashMap<>();
        expected.put("C++", List.of(cpp));
        expected.put("\"abc", List.of(quoted));
        expected.put("-", List.of(hyphen));
        expected.put("%", List.of(percent));
        expected.put("snake_case", List.of(percent));
        expected.put("snakeXcase", List.of());
        expected.put("back\\slash", List.of(percent));
        expected.put("手順", List.of(manual));
        expected.put("鍵", List.of(manual));
        expected.put("手順 鍵", List.of(manual));
        expected.put("手順　鍵", List.of(manual));
        expected.put("手順 -鍵", List.of());
        for (String symbol : List.of("+", "*", "@1", "(手順", "手順*", "~", "<", "\"", "\"\"", "+-", "'; DROP TABLE x")) {
            expected.put(symbol, null); // 500 にならないことだけを見る
        }
        for (Map.Entry<String, List<Long>> entry : expected.entrySet()) {
            Res res = search(Actor.MEMBER, entry.getKey());
            assertThat(res.status()).as(entry.getKey()).isEqualTo(200);
            if (entry.getValue() != null) {
                assertThat(res.ids()).as(entry.getKey()).containsExactlyElementsOf(entry.getValue());
            }
        }
        for (String blank : List.of("", " ", "　")) {
            assertThat(search(Actor.MEMBER, blank).status()).as("[" + blank + "]").isEqualTo(400);
        }
        assertThat(call(Actor.MEMBER, HttpMethod.GET, "/search", null).status()).isEqualTo(400);
    }

    @Test
    @DisplayName("AC-5: 検索結果は関連度の高い順に並ぶ")
    void 検索は関連度順() throws Exception {
        Long once = page("議事録", null, "鍵盤 そのほかの長い本文が続きます。日程と会場の案内です。", PageAccessLevel.ALL_MEMBERS, PageStatus.PUBLISHED);
        Long many = page("鍵盤 鍵盤", null, "鍵盤 鍵盤 鍵盤 鍵盤", PageAccessLevel.ALL_MEMBERS, PageStatus.PUBLISHED);
        Long twice = page("鍵盤", null, "鍵盤", PageAccessLevel.ALL_MEMBERS, PageStatus.PUBLISHED);
        page("関係のない題", null, "別の話", PageAccessLevel.ALL_MEMBERS, PageStatus.PUBLISHED);
        // InnoDB の関連度は統計の推定行数から計算し、推定が 0 だと全件 0 になる。直前の後始末で空になった表の統計が
        // 遅れて反映されると順番を判定できないので、いまの行数で確定させる
        jdbc.queryForList("ANALYZE TABLE kb_pages");
        assertThat(search(Actor.MEMBER, "鍵盤").ids()).containsExactly(many, twice, once);
    }

    // ───────── AC-8 取り違え ─────────

    @Test
    @DisplayName("AC-8: 別スコープ・別種別のページ ID を渡した要求は、ブックマーク解除を除く全操作で 404")
    void 取り違えは404() throws Exception {
        for (Long foreign : foreignPages()) {
            Long revision = revision(foreign, 1, "本文", users.get(Actor.ADMIN));
            String page = "/pages/" + foreign;
            List<Res> results = List.of(
                    call(Actor.ADMIN, HttpMethod.GET, page, null),
                    update(Actor.ADMIN, foreign, "乗取", "x", null, 0L),
                    call(Actor.ADMIN, HttpMethod.DELETE, page, null),
                    move(foreign, null),
                    call(Actor.ADMIN, HttpMethod.PATCH, page + "/publish", null),
                    call(Actor.ADMIN, HttpMethod.PATCH, page + "/archive", null),
                    call(Actor.ADMIN, HttpMethod.POST, page + "/pin", null),
                    call(Actor.ADMIN, HttpMethod.DELETE, page + "/pin", null),
                    call(Actor.ADMIN, HttpMethod.POST, page + "/favorite", null),
                    call(Actor.ADMIN, HttpMethod.GET, page + "/revisions", null),
                    call(Actor.ADMIN, HttpMethod.GET, page + "/revisions/" + revision, null),
                    call(Actor.ADMIN, HttpMethod.POST, page + "/revisions/" + revision + "/restore", null));
            for (int i = 0; i < results.size(); i++) {
                assertThat(results.get(i).status()).as("操作 " + i).isEqualTo(404);
                assertThat(results.get(i).code()).as("操作 " + i).isEqualTo("KB_001");
            }
        }
    }

    @Test
    @DisplayName("AC-8: ブックマーク解除はスコープ違い・不存在・未登録のどれも同じ 204 で、スコープ違いの登録は残る")
    void ブックマーク解除の応答は存在を漏らさない() throws Exception {
        Res unregistered = unfavorite(page("未登録", null, PageAccessLevel.ALL_MEMBERS, PageStatus.PUBLISHED));
        assertThat(unregistered.status()).isEqualTo(204);
        assertThat(unfavorite(Long.MAX_VALUE)).as("不存在").isEqualTo(unregistered);
        for (Long foreign : foreignPages()) {
            jdbc.update("INSERT INTO kb_page_favorites (kb_page_id, user_id, created_at) VALUES (?, ?, NOW())",
                    foreign, users.get(Actor.MEMBER));
            assertThat(unfavorite(foreign)).as("スコープ違い").isEqualTo(unregistered);
            jdbc.update("UPDATE kb_pages SET deleted_at = NOW() WHERE id = ?", foreign);
            assertThat(unfavorite(foreign)).as("スコープ違い（削除済み）").isEqualTo(unregistered);
            assertThat(favoriteCount(foreign)).as("別スコープの登録は残る").isEqualTo(1);
        }
    }

    private Res unfavorite(Long pageId) throws Exception {
        return call(Actor.MEMBER, HttpMethod.DELETE, "/pages/" + pageId + "/favorite", null);
    }

    private Integer favoriteCount(Long pageId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM kb_page_favorites WHERE kb_page_id = ?", Integer.class, pageId);
    }

    // ───────── AC-9 / AC-15 / AC-21 / AC-22 認可 ─────────

    @Test
    @DisplayName("AC-9: 部外者・他スコープの管理者・SYSTEM_ADMIN は全経路で同一の 403、未ログインは 401")
    void 部外者は全経路403() throws Exception {
        Long id = page("題", null, PageAccessLevel.ALL_MEMBERS, PageStatus.PUBLISHED);
        Long revision = revision(id, 1, "旧", users.get(Actor.ADMIN));
        for (Request req : allRequests(id, revision)) {
            for (Actor actor : List.of(Actor.OUTSIDER, Actor.OTHER_ADMIN, Actor.SYSTEM_ADMIN)) {
                Res res = call(actor, req.method(), req.path(), req.body());
                assertThat(res.status()).as(actor + " " + req).isEqualTo(403);
                assertThat(res.code()).as(actor + " " + req).isEqualTo("COMMON_002");
            }
            assertThat(call(null, req.method(), req.path(), req.body()).status()).as("未ログイン " + req).isEqualTo(401);
        }
    }

    @Test
    @DisplayName("AC-15・AC-22: 一般メンバー・サポーターの書き込み・復元・ピン留めは 403 で、DB が変わらない（自分が作成者でも同じ）")
    void 一般メンバーは書き込めない() throws Exception {
        for (Actor actor : List.of(Actor.MEMBER, Actor.SUPPORTER)) {
            Long id = page("題" + actor, null, "本文", PageAccessLevel.ALL_MEMBERS, PageStatus.PUBLISHED, users.get(actor));
            Long revision = revision(id, 1, "旧", users.get(actor));
            assertWritesRejected(actor, id, revision);
        }
    }

    @Test
    @DisplayName("AC-21: 在籍を失いロールだけ残った元管理者の書き込み・閲覧は 403 で、DB が変わらない")
    void 元管理者は書き込めない() throws Exception {
        Long id = page("題", null, PageAccessLevel.ALL_MEMBERS, PageStatus.PUBLISHED);
        Long revision = revision(id, 1, "旧", users.get(Actor.ADMIN));
        assertWritesRejected(Actor.FORMER_ADMIN, id, revision);
        assertThat(call(Actor.FORMER_ADMIN, HttpMethod.GET, "/pages", null).status()).isEqualTo(403);
    }

    @Test
    @DisplayName("AC-15: DEPUTY_ADMIN は ADMIN と同じく作成・公開・更新・ピン留め・復元・削除ができる")
    void 副管理者は書き込める() throws Exception {
        long id = create(Actor.DEPUTY_ADMIN, "副管理者", Map.of()).data().path("id").asLong();
        assertThat(call(Actor.DEPUTY_ADMIN, HttpMethod.PATCH, "/pages/" + id + "/publish", null).status()).isEqualTo(200);
        assertThat(update(Actor.DEPUTY_ADMIN, id, "更新", "新", null, versionOf(id)).status()).isEqualTo(200);
        assertThat(call(Actor.DEPUTY_ADMIN, HttpMethod.POST, "/pages/" + id + "/pin", null).status()).isEqualTo(200);
        long revision = call(Actor.DEPUTY_ADMIN, HttpMethod.GET, "/pages/" + id + "/revisions", null).ids().get(0);
        assertThat(call(Actor.DEPUTY_ADMIN, HttpMethod.POST, "/pages/" + id + "/revisions/" + revision + "/restore", null).status())
                .isEqualTo(200);
        assertThat(call(Actor.DEPUTY_ADMIN, HttpMethod.DELETE, "/pages/" + id + "/pin", null).status()).isEqualTo(204);
        assertThat(call(Actor.DEPUTY_ADMIN, HttpMethod.DELETE, "/pages/" + id, null).status()).isEqualTo(204);
        assertThat(call(Actor.ADMIN, HttpMethod.GET, "/pages/" + id, null).status()).isEqualTo(404);
    }

    // ───────── AC-16 / AC-17 / AC-22 閲覧 ─────────

    @Test
    @DisplayName("AC-16: 一般メンバー・サポーターの全一覧・詳細に、下書き・アーカイブ・ADMIN_ONLY・CUSTOM が出ない。管理者には出る")
    void 閲覧できないページは出ない() throws Exception {
        Long visible = page("共通語 公開", null, PageAccessLevel.ALL_MEMBERS, PageStatus.PUBLISHED);
        List<Long> hidden = List.of(
                page("共通語 下書き", null, PageAccessLevel.ALL_MEMBERS, PageStatus.DRAFT),
                page("共通語 保管", null, PageAccessLevel.ALL_MEMBERS, PageStatus.ARCHIVED),
                page("共通語 管理者", null, PageAccessLevel.ADMIN_ONLY, PageStatus.PUBLISHED),
                page("共通語 カスタム", null, PageAccessLevel.CUSTOM, PageStatus.PUBLISHED));
        List<Long> all = new ArrayList<>(hidden);
        all.add(visible);
        for (Long id : all) {
            assertThat(call(Actor.ADMIN, HttpMethod.POST, "/pages/" + id + "/pin", null).status()).isEqualTo(200);
            for (Actor actor : List.of(Actor.ADMIN, Actor.MEMBER, Actor.SUPPORTER)) {
                // 見えるうちに登録し、あとで見えなくなったページを模す
                jdbc.update("INSERT INTO kb_page_favorites (kb_page_id, user_id, created_at) VALUES (?, ?, NOW())", id, users.get(actor));
            }
        }
        for (Actor actor : List.of(Actor.MEMBER, Actor.SUPPORTER)) {
            for (String list : List.of("/pages", "/pages?status=DRAFT", "/recent", "/pins", "/favorites", "/search?keyword=共通語")) {
                assertThat(call(actor, HttpMethod.GET, list, null).ids()).as(actor + " " + list).containsExactly(visible);
            }
            for (Long id : hidden) {
                Res res = call(actor, HttpMethod.GET, "/pages/" + id, null);
                assertThat(res.status()).isEqualTo(403);
                assertThat(res.code()).isEqualTo("KB_002");
            }
            assertThat(call(actor, HttpMethod.GET, "/pages/" + visible, null).status()).isEqualTo(200);
        }
        for (String list : List.of("/pages", "/recent", "/pins", "/favorites")) {
            assertThat(call(Actor.ADMIN, HttpMethod.GET, list, null).ids()).as(list).containsExactlyInAnyOrderElementsOf(all);
        }
        assertThat(call(Actor.ADMIN, HttpMethod.GET, "/search?keyword=共通語", null).ids()).as("検索は公開だけ")
                .containsExactlyInAnyOrder(visible, hidden.get(2), hidden.get(3));
        for (Long id : hidden) {
            assertThat(call(Actor.ADMIN, HttpMethod.GET, "/pages/" + id, null).status()).isEqualTo(200);
        }
    }

    @Test
    @DisplayName("AC-16: ピン留めは留めた順、ブックマークは新しい順に並ぶ")
    void 一覧の並び() throws Exception {
        Long a = page("a", null, PageAccessLevel.ALL_MEMBERS, PageStatus.PUBLISHED);
        Long b = page("b", null, PageAccessLevel.ALL_MEMBERS, PageStatus.PUBLISHED);
        Long c = page("c", null, PageAccessLevel.ALL_MEMBERS, PageStatus.PUBLISHED);
        int minutes = 0;
        for (Long id : List.of(b, c, a)) {
            call(Actor.ADMIN, HttpMethod.POST, "/pages/" + id + "/pin", null);
            jdbc.update("INSERT INTO kb_page_favorites (kb_page_id, user_id, created_at) VALUES (?, ?, TIMESTAMPADD(MINUTE, ?, NOW()))",
                    id, users.get(Actor.MEMBER), minutes++);
        }
        assertThat(call(Actor.MEMBER, HttpMethod.GET, "/pins", null).ids()).containsExactly(b, c, a);
        assertThat(call(Actor.MEMBER, HttpMethod.GET, "/favorites", null).ids()).containsExactly(a, c, b);
    }

    @Test
    @DisplayName("AC-17: 他スコープ・閲覧できないページのブックマークは拒否し、行が増えない")
    void 閲覧できないページはブックマークできない() throws Exception {
        List<Long> targets = new ArrayList<>(foreignPages());
        targets.add(page("下書き", null, PageAccessLevel.ALL_MEMBERS, PageStatus.DRAFT));
        targets.add(page("管理者", null, PageAccessLevel.ADMIN_ONLY, PageStatus.PUBLISHED));
        targets.add(page("カスタム", null, PageAccessLevel.CUSTOM, PageStatus.PUBLISHED));
        for (int i = 0; i < targets.size(); i++) {
            Res res = call(Actor.MEMBER, HttpMethod.POST, "/pages/" + targets.get(i) + "/favorite", null);
            assertThat(res.status()).isEqualTo(i < 2 ? 404 : 403);
            assertThat(res.code()).isEqualTo(i < 2 ? "KB_001" : "KB_002");
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM kb_page_favorites WHERE user_id = ?", Integer.class,
                users.get(Actor.MEMBER))).isZero();
    }

    @Test
    @DisplayName("AC-17: 見えなくなったページのブックマークは本人が外せる")
    void 見えなくなったブックマークは外せる() throws Exception {
        Long id = page("題", null, PageAccessLevel.ALL_MEMBERS, PageStatus.PUBLISHED);
        assertThat(call(Actor.MEMBER, HttpMethod.POST, "/pages/" + id + "/favorite", null).status()).isEqualTo(200);
        call(Actor.ADMIN, HttpMethod.PATCH, "/pages/" + id + "/archive", null);
        assertThat(call(Actor.MEMBER, HttpMethod.DELETE, "/pages/" + id + "/favorite", null).status()).isEqualTo(204);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM kb_page_favorites WHERE kb_page_id = ?", Integer.class, id)).isZero();
    }

    @Test
    @DisplayName("AC-22: 作成者は見える自分のページの版だけ読める。見えないページの版と他人のページの版は 403")
    void 版の閲覧() throws Exception {
        Long member = users.get(Actor.MEMBER);
        Long own = page("自分の公開", null, "本文", PageAccessLevel.ALL_MEMBERS, PageStatus.PUBLISHED, member);
        Long others = page("他人の公開", null, PageAccessLevel.ALL_MEMBERS, PageStatus.PUBLISHED);
        List<Long> invisible = List.of(
                page("自分の下書き", null, "本文", PageAccessLevel.ALL_MEMBERS, PageStatus.DRAFT, member),
                page("自分の管理者", null, "本文", PageAccessLevel.ADMIN_ONLY, PageStatus.PUBLISHED, member),
                page("自分のカスタム", null, "本文", PageAccessLevel.CUSTOM, PageStatus.PUBLISHED, member));
        Long ownRevision = revision(own, 1, "旧", member);
        Res list = call(Actor.MEMBER, HttpMethod.GET, "/pages/" + own + "/revisions", null);
        assertThat(list.ids()).containsExactly(ownRevision);
        assertThat(list.data().get(0).path("revisionNumber").asInt()).isEqualTo(1);
        assertThat(call(Actor.MEMBER, HttpMethod.GET, "/pages/" + own + "/revisions/" + ownRevision, null).status()).isEqualTo(200);

        List<Long> denied = new ArrayList<>(invisible);
        denied.add(others);
        for (Long id : denied) {
            Long revision = revision(id, 1, "旧", member);
            for (String path : List.of("/pages/" + id + "/revisions", "/pages/" + id + "/revisions/" + revision)) {
                Res res = call(Actor.MEMBER, HttpMethod.GET, path, null);
                assertThat(res.status()).isEqualTo(403);
                assertThat(res.code()).isEqualTo("KB_002");
                assertThat(call(Actor.ADMIN, HttpMethod.GET, path, null).status()).isEqualTo(200);
            }
        }
    }

    // ───────── AC-12 / AC-14 / AC-18 / AC-24 ─────────

    @Test
    @DisplayName("AC-12: 本文・アイコンは空文字で空になり、省略と null では変わらない")
    void 空にして保存できる() throws Exception {
        Long id = page("題", null, "本文", PageAccessLevel.ALL_MEMBERS, PageStatus.DRAFT, users.get(Actor.ADMIN));
        jdbc.update("UPDATE kb_pages SET icon = '📖' WHERE id = ?", id);
        Map<String, Object> titleOnly = new LinkedHashMap<>(Map.of("title", "題2", "version", versionOf(id)));
        JsonNode omitted = call(Actor.ADMIN, HttpMethod.PATCH, "/pages/" + id, titleOnly).data();
        assertThat(omitted.path("body").asText()).isEqualTo("本文");
        assertThat(omitted.path("icon").asText()).isEqualTo("📖");
        assertThat(update(Actor.ADMIN, id, "題3", null, null, versionOf(id)).data().path("body").asText()).isEqualTo("本文");

        assertThat(update(Actor.ADMIN, id, "題4", "", "", versionOf(id)).status()).isEqualTo(200);
        JsonNode reopened = call(Actor.ADMIN, HttpMethod.GET, "/pages/" + id, null).data();
        assertThat(reopened.path("body").asText("")).isIn("", "null");
        assertThat(reopened.path("icon").asText("")).isIn("", "null");
    }

    @Test
    @DisplayName("AC-14: 詳細の応答に、ピン留め（スコープ共通）とブックマーク（本人だけ）の今の状態が載る")
    void 詳細に状態が載る() throws Exception {
        Long id = page("題", null, PageAccessLevel.ALL_MEMBERS, PageStatus.PUBLISHED);
        assertState(Actor.MEMBER, id, false, false);
        call(Actor.ADMIN, HttpMethod.POST, "/pages/" + id + "/pin", null);
        call(Actor.MEMBER, HttpMethod.POST, "/pages/" + id + "/favorite", null);
        assertState(Actor.MEMBER, id, true, true);
        assertState(Actor.ADMIN, id, true, false);
        call(Actor.ADMIN, HttpMethod.DELETE, "/pages/" + id + "/pin", null);
        call(Actor.MEMBER, HttpMethod.DELETE, "/pages/" + id + "/favorite", null);
        assertState(Actor.MEMBER, id, false, false);
    }

    @Test
    @DisplayName("AC-18: 他人が閲覧しても version・updatedAt は動かず編集中の保存が通る。閲覧数は増える（本番の ON UPDATE 付きの列で）")
    void 閲覧は更新扱いにならない() throws Exception {
        String original = jdbc.queryForObject("SELECT COLUMN_TYPE FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE()"
                + " AND TABLE_NAME = 'kb_pages' AND COLUMN_NAME = 'updated_at'", String.class);
        String precision = original.contains("(") ? original.substring(original.indexOf('(')) : "";
        jdbc.execute("ALTER TABLE kb_pages MODIFY updated_at " + original + " NULL ON UPDATE CURRENT_TIMESTAMP" + precision);
        try {
            Long id = page("題", null, PageAccessLevel.ALL_MEMBERS, PageStatus.PUBLISHED);
            jdbc.update("UPDATE kb_pages SET updated_at = '2026-01-02 03:04:05' WHERE id = ?", id);
            ValueOperations<String, String> ops = redisTemplate.opsForValue();
            Mockito.when(ops.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenReturn(true);

            JsonNode opened = call(Actor.ADMIN, HttpMethod.GET, "/pages/" + id, null).data();
            JsonNode seen = call(Actor.MEMBER, HttpMethod.GET, "/pages/" + id, null).data();
            assertThat(opened.path("viewCount").asInt()).isEqualTo(1);
            assertThat(seen.path("viewCount").asInt()).isEqualTo(2);
            assertThat(seen.path("version").asLong()).isEqualTo(opened.path("version").asLong());
            assertThat(jdbc.queryForObject("SELECT DATE_FORMAT(updated_at, '%Y-%m-%d %H:%i:%s') FROM kb_pages WHERE id = ?", String.class, id))
                    .isEqualTo("2026-01-02 03:04:05");
            assertThat(jdbc.queryForObject("SELECT view_count FROM kb_pages WHERE id = ?", Integer.class, id)).isEqualTo(2);
            assertThat(update(Actor.ADMIN, id, "保存", "本文", null, opened.path("version").asLong()).status()).isEqualTo(200);
            assertThat(jdbc.queryForObject("SELECT view_count FROM kb_pages WHERE id = ?", Integer.class, id)).isEqualTo(2);
        } finally {
            jdbc.execute("ALTER TABLE kb_pages MODIFY updated_at " + original + " NULL");
        }
    }

    @Test
    @DisplayName("AC-24: 本文なしの版を復元すると本文も空に戻る")
    void 本文なしの版の復元() throws Exception {
        Long id = page("今の題", null, PageAccessLevel.ALL_MEMBERS, PageStatus.PUBLISHED);
        Long revision = revision(id, 1, null, users.get(Actor.ADMIN));
        JsonNode restored = call(Actor.ADMIN, HttpMethod.POST, "/pages/" + id + "/revisions/" + revision + "/restore", null).data();
        assertThat(restored.path("title").asText()).isEqualTo("旧い題");
        assertThat(jdbc.queryForObject("SELECT COALESCE(body, '') FROM kb_pages WHERE id = ?", String.class, id)).isEmpty();
        assertThat(update(Actor.ADMIN, id, "続けて保存", "x", null, restored.path("version").asLong()).status()).isEqualTo(200);
    }

    // ───────── AC-20 性能 ─────────

    @Test
    @DisplayName("AC-20: 一覧・検索・お気に入りウィジェットの SQL 本数が件数に比例しない")
    void 一覧のSQL本数は一定() throws Exception {
        List<String> lists = List.of("/pages", "/recent", "/pins", "/favorites", "/search?keyword=共通語");
        seedListed(2);
        Map<String, Long> few = new LinkedHashMap<>();
        for (String list : lists) {
            few.put(list, statements(() -> assertThat(call(Actor.MEMBER, HttpMethod.GET, list, null).ids()).hasSize(2)));
        }
        long widgetFew = statements(() -> assertThat(widget(Actor.MEMBER)).hasSize(2));
        seedListed(7);
        for (String list : lists) {
            assertThat(statements(() -> assertThat(call(Actor.MEMBER, HttpMethod.GET, list, null).ids()).hasSize(9)))
                    .as(list).isEqualTo(few.get(list));
        }
        assertThat(statements(() -> assertThat(widget(Actor.MEMBER)).hasSize(9))).as("ウィジェット").isEqualTo(widgetFew);
    }

    // ───────── AC-26 お気に入りウィジェット ─────────

    @Test
    @DisplayName("AC-26: ウィジェットに見えるページを登録でき、リンクは kb 画面の page 指定。見えなくなったページの題名は出ない")
    void ウィジェット() throws Exception {
        Long id = page("題名", null, PageAccessLevel.ALL_MEMBERS, PageStatus.PUBLISHED);
        assertThat(addWidget(Actor.MEMBER, id)).isEqualTo(201);
        assertThat(addWidget(Actor.ADMIN, id)).isEqualTo(201);
        JsonNode item = widget(Actor.MEMBER).get(0);
        String segment = scopeType() == ScopeType.TEAM ? "/teams/" : "/organizations/";
        assertThat(item.path("available").asBoolean()).isTrue();
        assertThat(item.path("displayName").asText()).isEqualTo("題名");
        String slug = jdbc.queryForObject("SELECT slug FROM " + scopeTable() + " WHERE id = ?", String.class, scopeId);
        assertThat(item.path("pageUrl").asText()).isEqualTo(segment + slug + "/kb?page=" + id);
        assertThat(item.path("canEdit").asBoolean()).isFalse();
        assertThat(widget(Actor.ADMIN).get(0).path("canEdit").asBoolean()).isTrue();

        for (String change : List.of("status = 'DRAFT'", "status = 'ARCHIVED'", "status = 'PUBLISHED', access_level = 'ADMIN_ONLY'",
                "access_level = 'CUSTOM'")) {
            jdbc.update("UPDATE kb_pages SET " + change + " WHERE id = ?", id);
            JsonNode hidden = widget(Actor.MEMBER).get(0);
            assertThat(hidden.path("available").asBoolean()).as(change).isFalse();
            assertThat(hidden.path("displayName").asText("null")).as(change).isEqualTo("null");
            assertThat(widget(Actor.ADMIN).get(0).path("available").asBoolean()).as(change).isTrue();
        }
        for (Actor actor : List.of(Actor.OUTSIDER, Actor.OTHER_ADMIN, Actor.FORMER_ADMIN, Actor.SYSTEM_ADMIN, Actor.SUPPORTER)) {
            assertThat(addWidget(actor, id)).as(actor + " の登録").isEqualTo(404);
        }
        // 同じ数字の ID を持つ別種別のスコープのページを、こちらのロールで判定しない
        for (Long foreign : foreignPages()) {
            assertThat(addWidget(Actor.ADMIN, foreign)).isEqualTo(404);
        }
    }

    // ───────── ヘルパー ─────────

    protected record Request(HttpMethod method, String path, Object body) { }

    @FunctionalInterface
    interface Checked {
        void run() throws Exception;
    }

    private List<Request> writeRequests(Long id, Long revision) {
        return List.of(
                new Request(HttpMethod.POST, "/pages", Map.of("title", "新規", "slug", "new-page")),
                new Request(HttpMethod.PATCH, "/pages/" + id, Map.of("title", "乗取", "version", versionOf(id))),
                new Request(HttpMethod.PATCH, "/pages/" + id + "/move", Map.of()),
                new Request(HttpMethod.PATCH, "/pages/" + id + "/publish", null),
                new Request(HttpMethod.PATCH, "/pages/" + id + "/archive", null),
                new Request(HttpMethod.POST, "/pages/" + id + "/pin", null),
                new Request(HttpMethod.DELETE, "/pages/" + id + "/pin", null),
                new Request(HttpMethod.POST, "/pages/" + id + "/revisions/" + revision + "/restore", null),
                new Request(HttpMethod.DELETE, "/pages/" + id, null));
    }

    private List<Request> allRequests(Long id, Long revision) {
        List<Request> requests = new ArrayList<>(writeRequests(id, revision));
        for (String path : List.of("/pages", "/pages/" + id, "/recent", "/pins", "/favorites", "/search?keyword=題",
                "/pages/" + id + "/revisions", "/pages/" + id + "/revisions/" + revision)) {
            requests.add(new Request(HttpMethod.GET, path, null));
        }
        requests.add(new Request(HttpMethod.POST, "/pages/" + id + "/favorite", null));
        requests.add(new Request(HttpMethod.DELETE, "/pages/" + id + "/favorite", null));
        return requests;
    }

    private void assertWritesRejected(Actor actor, Long id, Long revision) throws Exception {
        String before = snapshot();
        for (Request req : writeRequests(id, revision)) {
            Res res = call(actor, req.method(), req.path(), req.body());
            assertThat(res.status()).as(actor + " " + req).isEqualTo(403);
            assertThat(res.code()).as(actor + " " + req).isEqualTo("COMMON_002");
        }
        assertThat(snapshot()).isEqualTo(before);
    }

    private String snapshot() {
        return jdbc.queryForList("SELECT id, parent_id, title, body, status, access_level, version, deleted_at FROM kb_pages WHERE scope_id = ? ORDER BY id", scopeId)
                + "|" + jdbc.queryForList("SELECT id FROM kb_page_revisions WHERE kb_page_id IN (SELECT id FROM kb_pages WHERE scope_id = ?)", scopeId)
                + "|" + jdbc.queryForList("SELECT id FROM kb_page_pins WHERE scope_id = ?", scopeId);
    }

    /** 同じ種別の別スコープのページと、スコープ ID の数字だけが同じ別種別のページ。 */
    private List<Long> foreignPages() {
        return List.of(insertPage(scopeType().name(), otherScopeId, "他スコープ", null, "本文", PageAccessLevel.ALL_MEMBERS,
                        PageStatus.PUBLISHED, users.get(Actor.OTHER_ADMIN)),
                insertPage(oppositeType().name(), scopeId, "別種別", null, "本文", PageAccessLevel.ALL_MEMBERS,
                        PageStatus.PUBLISHED, users.get(Actor.OTHER_ADMIN)));
    }

    private void seedListed(int count) throws Exception {
        Long parent = page("共通語 親", null, PageAccessLevel.ALL_MEMBERS, PageStatus.PUBLISHED);
        List<Long> ids = new ArrayList<>(List.of(parent));
        for (int i = 1; i < count; i++) {
            ids.add(page("共通語 子" + i, parent, PageAccessLevel.ALL_MEMBERS, PageStatus.PUBLISHED));
        }
        for (Long id : ids) {
            jdbc.update("INSERT INTO kb_page_pins (kb_page_id, scope_type, scope_id, sort_order, pinned_by, created_at)"
                    + " VALUES (?, ?, ?, 0, 1, NOW())", id, scopeType().name(), scopeId);
            jdbc.update("INSERT INTO kb_page_favorites (kb_page_id, user_id, created_at) VALUES (?, ?, NOW())", id, users.get(Actor.MEMBER));
            assertThat(addWidget(Actor.MEMBER, id)).isEqualTo(201);
        }
    }

    private long statements(Checked action) throws Exception {
        Statistics stats = em.getEntityManagerFactory().unwrap(SessionFactory.class).getStatistics();
        boolean wasEnabled = stats.isStatisticsEnabled();
        stats.setStatisticsEnabled(true);
        try {
            stats.clear();
            action.run();
            return stats.getPrepareStatementCount();
        } finally {
            stats.setStatisticsEnabled(wasEnabled);
        }
    }

    private static List<Res> concurrently(int threads, Callable<Res> action) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<Res>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return action.call();
                }));
            }
            start.countDown();
            List<Res> results = new ArrayList<>();
            for (Future<Res> future : futures) {
                results.add(future.get(60, TimeUnit.SECONDS));
            }
            return results;
        } finally {
            pool.shutdownNow();
        }
    }

    private void assertState(Actor actor, Long id, boolean pinned, boolean favorited) throws Exception {
        JsonNode data = call(actor, HttpMethod.GET, "/pages/" + id, null).data();
        assertThat(data.path("pinned").isBoolean()).isTrue();
        assertThat(data.path("pinned").asBoolean()).isEqualTo(pinned);
        assertThat(data.path("favorited").isBoolean()).isTrue();
        assertThat(data.path("favorited").asBoolean()).isEqualTo(favorited);
    }

    protected Res create(Actor actor, String title, Map<String, Object> extra) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>(extra);
        body.put("title", title);
        return call(actor, HttpMethod.POST, "/pages", body);
    }

    private Res update(Actor actor, Long id, String title, String body, String icon, Long version) throws Exception {
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("title", title);
        request.put("body", body);
        request.put("icon", icon);
        request.put("version", version);
        return call(actor, HttpMethod.PATCH, "/pages/" + id, request);
    }

    private Res move(Long id, Long newParentId) throws Exception {
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("newParentId", newParentId);
        return call(Actor.ADMIN, HttpMethod.PATCH, "/pages/" + id + "/move", request);
    }

    private Res search(Actor actor, String keyword) throws Exception {
        return send(actor, request(HttpMethod.GET, base() + "/search").param("keyword", keyword));
    }

    protected Res call(Actor actor, HttpMethod method, String path, Object body) throws Exception {
        MockHttpServletRequestBuilder builder = request(method, base() + path);
        if (body != null) {
            builder.contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(body));
        }
        return send(actor, builder);
    }

    private int addWidget(Actor actor, Long pageId) throws Exception {
        return send(actor, request(HttpMethod.POST, "/api/v1/me/favorites").contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(Map.of("entityType", "KB_PAGE", "entityId", String.valueOf(pageId))))).status();
    }

    /** ウィジェットの項目（応答の包み方に依らず、entityType を持つ要素を拾う）。 */
    private List<JsonNode> widget(Actor actor) throws Exception {
        JsonNode body = send(actor, request(HttpMethod.GET, "/api/v1/me/favorites")).body();
        List<JsonNode> items = new ArrayList<>();
        body.findParents("entityType").forEach(items::add);
        return items;
    }

    private Res send(Actor actor, MockHttpServletRequestBuilder builder) throws Exception {
        if (actor != null) {
            builder.with(user(String.valueOf(users.get(actor))));
        }
        MockHttpServletResponse response = mvc.perform(builder).andReturn().getResponse();
        String text = response.getContentAsString(StandardCharsets.UTF_8);
        return new Res(response.getStatus(), objectMapper.readTree(text.isBlank() ? "{}" : text));
    }

    protected Long page(String title, Long parentId, PageAccessLevel level, PageStatus status) {
        return page(title, parentId, "本文", level, status);
    }

    private Long page(String title, Long parentId, String body, PageAccessLevel level, PageStatus status) {
        return page(title, parentId, body, level, status, users.get(Actor.ADMIN));
    }

    private Long page(String title, Long parentId, String body, PageAccessLevel level, PageStatus status, Long createdBy) {
        return insertPage(scopeType().name(), scopeId, title, parentId, body, level, status, createdBy);
    }

    private Long insertPage(String type, Long scope, String title, Long parentId, String body, PageAccessLevel level,
                            PageStatus status, Long createdBy) {
        return new TransactionTemplate(transactionManager).execute(s -> {
            KbPageEntity parent = parentId == null ? null : pageRepository.findById(parentId).orElseThrow();
            KbPageEntity page = pageRepository.save(KbPageEntity.builder().scopeType(type).scopeId(scope).parent(parent)
                    .path("/0").depth(parent == null ? 0 : parent.getDepth() + 1).title(title)
                    .slug("p-" + UUID.randomUUID()).body(body).accessLevel(level).status(status).createdBy(createdBy).build());
            page.updatePath((parent == null ? "" : parent.getPath()) + "/" + page.getId());
            return page.getId();
        });
    }

    protected Long revision(Long pageId, int number, String body, Long editorId) {
        return revisionRepository.save(KbPageRevisionEntity.builder().kbPageId(pageId).revisionNumber(number).title("旧い題")
                .body(body).editorId(editorId).build()).getId();
    }

    private Long versionOf(Long id) {
        return jdbc.queryForObject("SELECT version FROM kb_pages WHERE id = ?", Long.class, id);
    }

    private Integer depthOf(Long id) {
        return jdbc.queryForObject("SELECT depth FROM kb_pages WHERE id = ?", Integer.class, id);
    }

    protected void tx(Runnable action) {
        new TransactionTemplate(transactionManager).executeWithoutResult(s -> action.run());
    }
}
