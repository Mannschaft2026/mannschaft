package com.mannschaft.app.publicview;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.service.AuthTokenService;
import com.mannschaft.app.auth.service.UserStatusLookupService;
import com.mannschaft.app.cms.PostPriority;
import com.mannschaft.app.cms.PostStatus;
import com.mannschaft.app.cms.PostType;
import com.mannschaft.app.cms.Visibility;
import com.mannschaft.app.cms.entity.BlogPostEntity;
import com.mannschaft.app.cms.repository.BlogPostRepository;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.BoundSqlCapture;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.scopecontent.ScopeContentFixture;
import com.mannschaft.app.support.test.scopecontent.ScopeContentFixture.Actor;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.aopalliance.intercept.MethodInterceptor;
import org.springframework.aop.framework.Advised;
import org.springframework.aop.support.DefaultPointcutAdvisor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * CMP-261218-1621 PR1 試練: 公開コメント API から作者の生 ID（authorId）を外し、サーバ計算の {@code mine} を返す
 * （F19.1 §6.3 の公開 DTO 禁則の是正。陣立て書 AC-1・AC-7・AC-8・AC-10・AC-11 のコメント分）。
 *
 * <p><b>形</b>: 実 MySQL（{@link AbstractMySqlIntegrationTest}）＋ {@link AutoConfigureMockMvc}（フィルタ有効＝実 Security・
 * 実 JWT）。閲覧者は {@link AuthTokenService#issueAccessToken} の実トークンで名乗る。退会者は「受付中＝users.deleted_at あり」
 * と「パージ済み＝users 行を物理削除」の両方を DB に作る（作者列は孤児 ID のまま残る。DB 列の NULL 化は不採用）。</p>
 *
 * <p><b>閲覧者5通り</b>（AC-10）: 未ログイン・投稿者本人・他人・他テナント管理者（記事の無いチームの ADMIN）・
 * SYSTEM_ADMIN。{@code mine} は「有効な投稿者本人」だけが true（管理者であることで true にならない。削除可否は FE が
 * {@code mine || isAdmin} で決める）。</p>
 */
@AutoConfigureMockMvc
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261218-1621 公開コメントの authorId 撤去と mine（試練）")
class PublicPostCommentAuthorIdContractIT extends AbstractMySqlIntegrationTest {

    private static final String WITHDRAWN_NAME = "名無しさん";
    /** users 表を読む文（FROM / JOIN users）。 */
    private static final Pattern USERS_STATEMENT =
            Pattern.compile("(?is)\\b(from|join)\\s+`?users`?\\b");

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private AuthTokenService tokens;
    @Autowired private BlogPostRepository postRepository;
    /** 作者照会の窓口（陣立て書の指定。{@code ObservableBeanProxies} が委譲 proxy で包む）。 */
    @Autowired private UserStatusLookupService userStatusLookupService;
    @PersistenceContext private EntityManager em;

    private ScopeContentFixture fixture;
    private String marker;
    private Long postId;
    /** 有効な投稿者 A（コメント投稿者）。 */
    private Long authorA;
    /** 有効な他人 B（自分のコメントも持つ）。 */
    private Long otherB;
    /** 他テナント管理者（記事の無いチームの ADMIN）。 */
    private Long tenantAdmin;
    private Long sysAdmin;
    /** 退会受付中（deleted_at あり）。 */
    private Long pendingW;
    /** パージ済み（users 行なし）。 */
    private Long purgedP;
    private String authorADisplayName;

    @BeforeEach
    void setUp() {
        fixture = ScopeContentFixture.create(em);
        // 記事は公開チーム（otherTeam）に置く。fixture.teamId の ADMIN は「他テナント管理者」になる。
        ScopeContentFixture.setTeamVisibility(em, fixture.otherTeamId, "PUBLIC");
        marker = "c1621" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        authorA = fixture.user(Actor.MEMBER);
        otherB = fixture.user(Actor.OUTSIDER);
        tenantAdmin = fixture.user(Actor.ADMIN);
        sysAdmin = fixture.user(Actor.SYSTEM_ADMIN);
        long base = 9_620_000_000L + ThreadLocalRandom.current().nextLong(0, 9_000_000L) * 50;
        pendingW = base;
        purgedP = base + 1;
        MembershipTestHelper.insertActiveUser(em, pendingW);
        MembershipTestHelper.insertActiveUser(em, purgedP);
        em.flush();
        markWithdrawalPending(pendingW);
        purge(purgedP);
        postId = seedPost(fixture.otherTeamId, marker + "-post");
        // fixture の既定の表示名は「認可契約{ID}」で ID を含むため、「応答本文に生 ID を出さない」検査が表示名に反応しないよう
        // ID を含まない表示名に差し替える（検査の意図は不変）
        renameWithoutId(authorA, "コメント作者エー");
        renameWithoutId(otherB, "コメント他人ビー");
        authorADisplayName = (String) em.createNativeQuery("SELECT display_name FROM users WHERE id = :id")
                .setParameter("id", authorA).getSingleResult();
        em.flush();
        em.clear();
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    // ─── AC-1: GET の応答に authorId キー無し・mine の真偽表 ────────────────────

    @Test
    @DisplayName("AC-1/AC-10: GET 一覧は全要素に authorId キーを持たず、mine は有効な投稿者本人のみ true（未ログイン・他人・他テナント管理者・SYSTEM_ADMIN・退会者の投稿は false）")
    void GET一覧_authorIdなし_mineの真偽表() throws Exception {
        seedComment(postId, authorA, marker + "-byA", 1);
        seedComment(postId, otherB, marker + "-byB", 2);
        seedComment(postId, pendingW, marker + "-byW", 3);
        seedComment(postId, purgedP, marker + "-byP", 4);
        em.flush();
        em.clear();

        Map<String, Map<String, Boolean>> expected = new LinkedHashMap<>();
        expected.put("未ログイン", mineTable(false, false, false, false));
        expected.put("本人A", mineTable(true, false, false, false));
        expected.put("他人B", mineTable(false, true, false, false));
        expected.put("他テナント管理者", mineTable(false, false, false, false));
        expected.put("SYSTEM_ADMIN", mineTable(false, false, false, false));
        Map<String, String> viewers = new LinkedHashMap<>();
        viewers.put("未ログイン", null);
        viewers.put("本人A", bearer(authorA));
        viewers.put("他人B", bearer(otherB));
        viewers.put("他テナント管理者", bearer(tenantAdmin));
        viewers.put("SYSTEM_ADMIN", bearerSysAdmin(sysAdmin));

        SoftAssertions soft = new SoftAssertions();
        for (Map.Entry<String, String> viewer : viewers.entrySet()) {
            Resp resp = perform(get("/api/v1/public/blog-posts/{postId}/comments", postId), viewer.getValue());
            soft.assertThat(resp.status()).as("%s の status", viewer.getKey()).isEqualTo(200);
            JsonNode content = resp.json().path("content");
            soft.assertThat(content.size()).as("%s の件数", viewer.getKey()).isEqualTo(4);
            for (JsonNode item : content) {
                String label = viewer.getKey() + " / " + item.path("content").asText();
                soft.assertThat(item.has("authorId")).as("%s: authorId キーが無いこと", label).isFalse();
                soft.assertThat(item.has("mine") && item.get("mine").isBoolean())
                        .as("%s: mine が真偽値で入ること", label).isTrue();
                Boolean want = expected.get(viewer.getKey()).get(item.path("content").asText());
                soft.assertThat(item.path("mine").isBoolean() ? item.get("mine").asBoolean() : null)
                        .as("%s: mine", label).isEqualTo(want);
            }
            soft.assertThat(resp.body()).as("%s: 退会受付中の旧 ID を出さない", viewer.getKey())
                    .doesNotContain(String.valueOf(pendingW));
            soft.assertThat(resp.body()).as("%s: パージ済みの旧 ID を出さない", viewer.getKey())
                    .doesNotContain(String.valueOf(purgedP));
            soft.assertThat(resp.body()).as("%s: 有効作者の生 ID も出さない", viewer.getKey())
                    .doesNotContain(String.valueOf(authorA)).doesNotContain(String.valueOf(otherB));
        }
        soft.assertAll();
    }

    // ─── AC-1: POST の応答 ─────────────────────────────────────────

    @Test
    @DisplayName("AC-1: POST 直後の応答は authorId キーを持たず mine=true、表示名は投稿者の表示名")
    void POST直後_mineはtrue() throws Exception {
        String body = objectMapper.writeValueAsString(Map.of("content", marker + "-posted"));
        Resp resp = perform(post("/api/v1/public/blog-posts/{postId}/comments", postId)
                .contentType(MediaType.APPLICATION_JSON).content(body), bearer(authorA));

        assertThat(resp.status()).as("前提: 201 %s", resp.body()).isEqualTo(201);
        JsonNode json = resp.json();
        SoftAssertions soft = new SoftAssertions();
        soft.assertThat(json.has("authorId")).as("POST 応答に authorId キーが無いこと").isFalse();
        soft.assertThat(json.path("mine").isBoolean() && json.get("mine").asBoolean())
                .as("POST 応答の mine は true").isTrue();
        soft.assertThat(json.path("authorDisplayName").asText()).isEqualTo(authorADisplayName);
        soft.assertThat(resp.body()).as("POST 応答に投稿者の生 ID を出さない")
                .doesNotContain(String.valueOf(authorA));
        soft.assertAll();

        // 直後に本人が一覧を取ると、そのコメントは mine=true（他人からは false）
        assertThat(mineOf(perform(get("/api/v1/public/blog-posts/{postId}/comments", postId), bearer(authorA)),
                marker + "-posted")).as("本人の一覧").isTrue();
        assertThat(mineOf(perform(get("/api/v1/public/blog-posts/{postId}/comments", postId), bearer(otherB)),
                marker + "-posted")).as("他人の一覧").isFalse();
    }

    // ─── AC-8: 退会受付中・パージ済みの本人トークンでも mine=false ──────────────────

    @Test
    @DisplayName("AC-8: 退会受付中（deleted_at あり）・パージ済み（users 行なし）の本人のトークンで見ても、自分の旧コメントは mine=false")
    void 退会者本人のトークンでもmineはfalse() throws Exception {
        seedComment(postId, pendingW, marker + "-byW", 1);
        seedComment(postId, purgedP, marker + "-byP", 2);
        em.flush();
        em.clear();

        SoftAssertions soft = new SoftAssertions();
        Resp asW = perform(get("/api/v1/public/blog-posts/{postId}/comments", postId), bearer(pendingW));
        soft.assertThat(asW.status()).as("前提: 受付中の本人で 200").isEqualTo(200);
        soft.assertThat(mineOf(asW, marker + "-byW")).as("受付中の本人の mine").isFalse();
        soft.assertThat(asW.body()).doesNotContain(String.valueOf(pendingW));
        Resp asP = perform(get("/api/v1/public/blog-posts/{postId}/comments", postId), bearer(purgedP));
        soft.assertThat(asP.status()).as("前提: パージ済みの本人で 200").isEqualTo(200);
        soft.assertThat(mineOf(asP, marker + "-byP")).as("パージ済みの本人の mine").isFalse();
        soft.assertThat(asP.body()).doesNotContain(String.valueOf(purgedP));
        soft.assertAll();
    }

    @Test
    @DisplayName("AC-8: 退会受付→取消→再退会の各時点で、本人の mine は true→false→true→false（取消後は自然に戻る）")
    void 退会受付と取消の各時点() throws Exception {
        seedComment(postId, authorA, marker + "-byA", 1);
        em.flush();
        em.clear();

        List<Boolean> observed = new ArrayList<>();
        observed.add(mineOfA());
        markWithdrawalPending(authorA);
        observed.add(mineOfA());
        em.createNativeQuery("UPDATE users SET deleted_at = NULL WHERE id = :id").setParameter("id", authorA)
                .executeUpdate();
        em.flush();
        em.clear();
        observed.add(mineOfA());
        markWithdrawalPending(authorA);
        observed.add(mineOfA());

        assertThat(observed).as("有効→受付中→取消→再退会").containsExactly(true, false, true, false);
    }

    // ─── AC-7: 空・全退会者・重複 ID・ID 0 で 500 にならない ─────────────────────

    @Test
    @DisplayName("AC-7: コメント0件は 200 の空一覧（未ログイン・ログイン済みとも）")
    void ゼロ件() throws Exception {
        for (String viewer : java.util.Arrays.asList(null, bearer(authorA))) {
            Resp resp = perform(get("/api/v1/public/blog-posts/{postId}/comments", postId), viewer);
            assertThat(resp.status()).as("viewer=%s", viewer == null ? "未ログイン" : "A").isEqualTo(200);
            assertThat(resp.json().path("content").size()).isZero();
        }
    }

    @Test
    @DisplayName("AC-7/AC-9: 全作者が退会者（受付中・パージ済み・重複 ID・ID 0）のページも 200。全件 authorId キー無し・mine=false・パージ済みは「名無しさん」")
    void 全作者退会者と重複ID() throws Exception {
        seedComment(postId, pendingW, marker + "-W1", 1);
        seedComment(postId, purgedP, marker + "-P1", 2);
        seedComment(postId, pendingW, marker + "-W2", 3);
        seedComment(postId, purgedP, marker + "-P2", 4);
        seedComment(postId, 0L, marker + "-Z1", 5);
        em.flush();
        em.clear();

        SoftAssertions soft = new SoftAssertions();
        for (String viewer : java.util.Arrays.asList(null, bearer(authorA), bearer(pendingW))) {
            String label = viewer == null ? "未ログイン" : viewer.equals(bearer(authorA)) ? "A" : "受付中の本人";
            Resp resp = perform(get("/api/v1/public/blog-posts/{postId}/comments", postId), viewer);
            soft.assertThat(resp.status()).as("%s status %s", label, resp.body()).isEqualTo(200);
            JsonNode content = resp.json().path("content");
            soft.assertThat(content.size()).as("%s 件数", label).isEqualTo(5);
            for (JsonNode item : content) {
                soft.assertThat(item.has("authorId")).as("%s %s authorId キー", label, item.path("content").asText())
                        .isFalse();
                soft.assertThat(item.path("mine").isBoolean() && !item.get("mine").asBoolean())
                        .as("%s %s mine=false", label, item.path("content").asText()).isTrue();
                if (item.path("content").asText().startsWith(marker + "-P")) {
                    soft.assertThat(item.path("authorDisplayName").asText()).isEqualTo(WITHDRAWN_NAME);
                }
            }
            soft.assertThat(resp.body()).doesNotContain(String.valueOf(pendingW))
                    .doesNotContain(String.valueOf(purgedP));
        }
        soft.assertAll();
    }

    @Test
    @DisplayName("AC-9: 一括照会の一部欠損（パージ済み作者）はその作者だけ匿名化し、有効作者の表示名は従来どおり")
    void 一部欠損はその作者だけ匿名化() throws Exception {
        seedComment(postId, authorA, marker + "-byA", 1);
        seedComment(postId, purgedP, marker + "-byP", 2);
        em.flush();
        em.clear();

        Resp resp = perform(get("/api/v1/public/blog-posts/{postId}/comments", postId), null);
        assertThat(resp.status()).isEqualTo(200);
        Map<String, String> names = new LinkedHashMap<>();
        for (JsonNode item : resp.json().path("content")) {
            names.put(item.path("content").asText(), item.path("authorDisplayName").asText());
            assertThat(item.has("authorId")).as("authorId キー無し").isFalse();
        }
        assertThat(names).containsEntry(marker + "-byA", authorADisplayName)
                .containsEntry(marker + "-byP", WITHDRAWN_NAME);
    }

    @Test
    @DisplayName("AC-9: 作者の名前照会（UserStatusLookupService）が例外を投げたら握りつぶさず伝播し（5xx）、旧 ID も本文も返さない")
    void 名前照会の例外は伝播する() throws Exception {
        seedComment(postId, authorA, marker + "-byA", 1);
        seedComment(postId, purgedP, marker + "-byP", 2);
        em.flush();
        em.clear();

        assertThat(userStatusLookupService).as("前提: 委譲 proxy で包まれていること").isInstanceOf(Advised.class);
        Advised advised = (Advised) userStatusLookupService;
        long testThread = Thread.currentThread().threadId();
        AtomicInteger calls = new AtomicInteger();
        DefaultPointcutAdvisor failure = new DefaultPointcutAdvisor((MethodInterceptor) invocation -> {
            if (Thread.currentThread().threadId() == testThread) {
                calls.incrementAndGet();
                throw new IllegalStateException("CMP-261218-1621 試練: 作者照会の障害");
            }
            return invocation.proceed();
        });
        advised.addAdvisor(0, failure);
        Resp resp;
        try {
            resp = perform(get("/api/v1/public/blog-posts/{postId}/comments", postId), null);
        } finally {
            assertThat(advised.removeAdvisor(failure)).isTrue();
        }

        SoftAssertions soft = new SoftAssertions();
        soft.assertThat(calls.get()).as("作者照会が UserStatusLookupService を通ること").isPositive();
        soft.assertThat(resp.status()).as("照会失敗は 5xx（部分応答にしない）").isGreaterThanOrEqualTo(500);
        soft.assertThat(resp.body()).as("本文を返さない").doesNotContain(marker + "-byA").doesNotContain(marker + "-byP");
        soft.assertThat(resp.body()).as("旧 ID を返さない").doesNotContain(String.valueOf(purgedP))
                .doesNotContain(String.valueOf(authorA));
        soft.assertAll();
    }

    // ─── AC-10: 既存の削除権限を拡大しない ─────────────────────────────

    @Test
    @DisplayName("AC-10: 削除は従来どおり（未ログイン 401・他人 403・他テナント管理者 403・本人 204）。mine 導入で削除権限を広げない")
    void 削除権限は拡大しない() throws Exception {
        String commentId = seedComment(postId, authorA, marker + "-byA", 1);
        em.flush();
        em.clear();
        String path = "/api/v1/public/blog-posts/{postId}/comments/{commentId}";

        SoftAssertions soft = new SoftAssertions();
        soft.assertThat(perform(delete(path, postId, commentId), null).status()).as("未ログイン").isEqualTo(401);
        soft.assertThat(perform(delete(path, postId, commentId), bearer(otherB)).status()).as("他人").isEqualTo(403);
        soft.assertThat(perform(delete(path, postId, commentId), bearer(tenantAdmin)).status())
                .as("他テナント管理者").isEqualTo(403);
        soft.assertThat(perform(delete(path, postId, commentId), bearer(authorA)).status()).as("本人").isEqualTo(204);
        soft.assertAll();
    }

    // ─── AC-11: 作者の追加照会はページ件数によらず最大1回 ─────────────────────────

    @Test
    @DisplayName("AC-11: GET 一覧で users を読む文の数は、1件のページと15件（相異なる作者・退会者・重複を含む）のページで同じで、空ページからの増分は1以内")
    void 作者照会はページ件数によらず1回以内() throws Exception {
        Long emptyPost = seedPost(fixture.otherTeamId, marker + "-empty");
        Long onePost = seedPost(fixture.otherTeamId, marker + "-one");
        Long manyPost = seedPost(fixture.otherTeamId, marker + "-many");
        seedComment(onePost, authorA, marker + "-one-1", 1);
        long base = purgedP + 2;
        for (int i = 0; i < 11; i++) {
            MembershipTestHelper.insertActiveUser(em, base + i);
            seedComment(manyPost, base + i, marker + "-many-" + i, i + 1);
        }
        em.flush();
        seedComment(manyPost, pendingW, marker + "-many-W", 20);
        seedComment(manyPost, purgedP, marker + "-many-P", 21);
        seedComment(manyPost, authorA, marker + "-many-A1", 22);
        seedComment(manyPost, authorA, marker + "-many-A2", 23);
        em.flush();
        em.clear();

        for (String viewer : java.util.Arrays.asList(null, bearer(authorA))) {
            String label = viewer == null ? "未ログイン" : "A";
            long empty = countUsersStatements(emptyPost, viewer);
            long one = countUsersStatements(onePost, viewer);
            long many = countUsersStatements(manyPost, viewer);
            System.out.printf("AC-11 実測 viewer=%s empty=%d one=%d many=%d%n", label, empty, one, many);
            assertThat(many).as("%s: 15件のページと1件のページの users 照会数", label).isEqualTo(one);
            assertThat(one - empty).as("%s: 空ページからの作者照会の増分", label).isLessThanOrEqualTo(1);
        }
    }

    @Test
    @DisplayName("AC-11/AC-7: 作者が全員 ID 0 のページは作者照会をしない（空ページと users 照会数が同じ）で 200")
    void 全員ID0なら照会しない() throws Exception {
        Long emptyPost = seedPost(fixture.otherTeamId, marker + "-empty");
        Long zeroPost = seedPost(fixture.otherTeamId, marker + "-zero");
        seedComment(zeroPost, 0L, marker + "-zero-1", 1);
        seedComment(zeroPost, 0L, marker + "-zero-2", 2);
        em.flush();
        em.clear();

        long empty = countUsersStatements(emptyPost, null);
        long zero = countUsersStatements(zeroPost, null);
        assertThat(zero).as("全員 ID 0 のページの users 照会数（空ページ=%d）", empty).isEqualTo(empty);
    }

    // ─── ヘルパー ─────────────────────────────────────────

    private record Resp(int status, String body, JsonNode json) {
    }

    private Map<String, Boolean> mineTable(boolean byA, boolean byB, boolean byW, boolean byP) {
        Map<String, Boolean> table = new LinkedHashMap<>();
        table.put(marker + "-byA", byA);
        table.put(marker + "-byB", byB);
        table.put(marker + "-byW", byW);
        table.put(marker + "-byP", byP);
        return table;
    }

    private boolean mineOfA() throws Exception {
        return mineOf(perform(get("/api/v1/public/blog-posts/{postId}/comments", postId), bearer(authorA)),
                marker + "-byA");
    }

    /** 本文で特定したコメントの mine。キーが無い・真偽値でない場合は AssertionError。 */
    private boolean mineOf(Resp resp, String content) {
        assertThat(resp.status()).as("前提: 200 %s", resp.body()).isEqualTo(200);
        for (JsonNode item : resp.json().path("content")) {
            if (content.equals(item.path("content").asText())) {
                assertThat(item.path("mine").isBoolean()).as("%s の mine が真偽値で入ること", content).isTrue();
                return item.get("mine").asBoolean();
            }
        }
        throw new AssertionError("コメントが一覧に無い: " + content + " body=" + resp.body());
    }

    private long countUsersStatements(Long targetPostId, String authorization) throws Exception {
        MockHttpServletRequestBuilder builder = get("/api/v1/public/blog-posts/{postId}/comments", targetPostId);
        if (authorization != null) {
            builder.header("Authorization", authorization);
        }
        SecurityContextHolder.clearContext();
        // 初回だけ走る閲覧者まわりのキャッシュ読込（ロケール等）を窓の外で済ませ、作者照会の差だけを比べる
        mockMvc.perform(builder.locale(java.util.Locale.JAPANESE)).andReturn();
        SecurityContextHolder.clearContext();
        int status;
        List<String> statements;
        try (BoundSqlCapture.Window window = BoundSqlCapture.open()) {
            status = mockMvc.perform(builder.locale(java.util.Locale.JAPANESE)).andReturn().getResponse().getStatus();
            statements = window.statements();
        }
        assertThat(status).as("前提: post=%d は 200", targetPostId).isEqualTo(200);
        return statements.stream().filter(sql -> USERS_STATEMENT.matcher(sql).find()).count();
    }

    private Resp perform(MockHttpServletRequestBuilder builder, String authorization) throws Exception {
        SecurityContextHolder.clearContext();
        if (authorization != null) {
            builder.header("Authorization", authorization);
        }
        MvcResult result = mockMvc.perform(builder.locale(java.util.Locale.JAPANESE)).andReturn();
        String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        JsonNode json = body.isBlank() ? objectMapper.createObjectNode() : objectMapper.readTree(body);
        return new Resp(result.getResponse().getStatus(), body, json);
    }

    private String bearer(Long userId) {
        return "Bearer " + tokens.issueAccessToken(userId, List.of("MEMBER"));
    }

    private String bearerSysAdmin(Long userId) {
        return "Bearer " + tokens.issueAccessToken(userId, List.of("MEMBER", "SYSTEM_ADMIN"));
    }

    private void renameWithoutId(Long userId, String displayName) {
        em.createNativeQuery("UPDATE users SET display_name = :name WHERE id = :id")
                .setParameter("name", displayName).setParameter("id", userId).executeUpdate();
    }

    private void markWithdrawalPending(Long userId) {
        em.createNativeQuery("UPDATE users SET deleted_at = NOW(6) WHERE id = :id").setParameter("id", userId)
                .executeUpdate();
        em.flush();
        em.clear();
    }

    private void purge(Long userId) {
        em.createNativeQuery("DELETE FROM users WHERE id = :id").setParameter("id", userId).executeUpdate();
        em.flush();
        em.clear();
    }

    private String seedComment(Long targetPostId, Long author, String content, int order) {
        String id = UUID.randomUUID().toString();
        em.createNativeQuery("INSERT INTO public_post_comments (id, post_id, author_id, content, created_at) "
                        + "VALUES (:id, :post, :author, :content, :created)")
                .setParameter("id", id)
                .setParameter("post", targetPostId)
                .setParameter("author", author)
                .setParameter("content", content)
                .setParameter("created", LocalDateTime.of(2026, 1, 1, 0, 0).plusMinutes(order))
                .executeUpdate();
        return id;
    }

    private Long seedPost(Long teamId, String title) {
        return postRepository.saveAndFlush(BlogPostEntity.builder()
                .teamId(teamId)
                .authorId(fixture.user(Actor.OTHER_TEAM_MEMBER))
                .title(title)
                .slug("c1621-" + UUID.randomUUID())
                .body("本文 " + title)
                .postType(PostType.BLOG)
                .visibility(Visibility.PUBLIC)
                .priority(PostPriority.NORMAL)
                .status(PostStatus.PUBLISHED)
                .publishedAt(LocalDateTime.now().minusHours(1))
                .readingTimeMinutes((short) 1)
                .build()).getId();
    }
}
