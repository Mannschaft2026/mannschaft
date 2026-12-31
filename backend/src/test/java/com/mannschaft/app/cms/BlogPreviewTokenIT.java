package com.mannschaft.app.cms;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.cms.entity.BlogPostEntity;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.support.test.RoleSeedSupport;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.cms.service.BlogPreviewQueryService;
import com.mannschaft.app.common.BusinessException;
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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.BDDMockito.willAnswer;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * CMP-261202-1736 ブログ記事プレビュートークン（ログイン不要の閲覧 API）の試練。
 *
 * <p>実 Security フィルタ・実 MySQL・実 Service を通し、DB・認可・自前 Bean はモックしない。
 * 再発行の失敗（途中失敗）は実 commit で確かめる必要があるため、クラスは非 {@code @Transactional}
 * とし、データは {@link TransactionTemplate} で commit して作る（CMP-261202-1045 と同種の
 * 「readOnly で書込が失われる」事故を防ぐ）。</p>
 *
 * <p>期限の境界は時計を差し替えられないため（コンテキスト分裂を避ける）、判定基準時刻を引数で受ける
 * {@link BlogPreviewQueryService#getPreview(String, LocalDateTime)} に固定の「今」を渡して確かめる。</p>
 */
@AutoConfigureMockMvc
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261202-1736 ブログ プレビュートークン（試練）")
class BlogPreviewTokenIT extends AbstractMySqlIntegrationTest {

    private static final String ISSUE = "/api/v1/blog/posts/{id}/preview-token";
    private static final String VIEW = "/api/v1/public/blog-posts/preview/{token}";
    private static final String MISSING_TOKEN = "A".repeat(43);

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager txManager;
    @Autowired private BlogPreviewQueryService previewService;
    @PersistenceContext private EntityManager em;

    private TransactionTemplate tx;
    private String key;
    private Long teamId;
    private Long otherTeamId;
    private Long adminId;
    private Long memberId;
    private Long outsiderId;
    private Long foreignAdminId;
    private final List<Long> createdPostIds = new ArrayList<>();

    @BeforeEach
    void setUp() {
        tx = new TransactionTemplate(txManager);
        key = UUID.randomUUID().toString().substring(0, 8);
        tx.executeWithoutResult(s -> {
            RoleSeedSupport.ensureCanonical(em, "ADMIN");
            teamId = TeamOrgFixtureHelper.insertTeam(em, "プレビューのチーム", "pv-team-" + key);
            otherTeamId = TeamOrgFixtureHelper.insertTeam(em, "別チーム", "pv-other-" + key);
            adminId = saveUser("admin");
            memberId = saveUser("member");
            outsiderId = saveUser("outsider");
            foreignAdminId = saveUser("foreign");
            MembershipTestHelper.insertUserRole(em, adminId, "ADMIN", teamId, null);
            MembershipTestHelper.insertMembership(em, adminId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
            MembershipTestHelper.insertMembership(em, memberId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, foreignAdminId, "ADMIN", otherTeamId, null);
            MembershipTestHelper.insertMembership(em, foreignAdminId, ScopeType.TEAM, otherTeamId, RoleKind.MEMBER);
        });
    }

    @AfterEach
    void cleanUp() {
        for (Long id : createdPostIds) {
            jdbc.update("DELETE FROM blog_posts WHERE id = ?", id);
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC1: 発行
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC1: 書込できる者の発行は200。応答に base64url トークン・URL・+24h の期限。DB にはハッシュだけで平文はどの列にも無い（実 commit 後に別接続で確認）")
    void ac1_発行() throws Exception {
        Long postId = newPost(PostStatus.DRAFT);
        LocalDateTime before = LocalDateTime.now();

        MvcResult r = issue(adminId, postId).andExpect(status().isOk()).andReturn();
        JsonNode data = objectMapper.readTree(r.getResponse().getContentAsString()).path("data");
        String token = data.path("previewToken").asText();

        assertThat(data.path("postId").asLong()).isEqualTo(postId);
        assertThat(token).matches("^[A-Za-z0-9_-]{43}$");
        assertThat(data.path("previewUrl").asText()).endsWith("/blog/preview/" + token);
        OffsetDateTime expiresAt = OffsetDateTime.parse(data.path("expiresAt").asText());
        assertThat(Duration.between(before.atZone(java.time.ZoneId.systemDefault()).toOffsetDateTime(), expiresAt))
                .isBetween(Duration.ofHours(24).minusMinutes(1), Duration.ofHours(24).plusMinutes(1));

        // 非 @Transactional なので、ここで読めるのは commit 済みの値。
        Map<String, Object> row = jdbc.queryForMap("SELECT * FROM blog_posts WHERE id = ?", postId);
        assertThat(row.get("preview_token_hash")).isNotNull();
        assertThat(String.valueOf(row.get("preview_token_hash"))).matches("^[0-9a-f]{64}$");
        assertThat(row.get("preview_token_expires_at")).isNotNull();
        assertThat(row).doesNotContainKey("preview_token");
        for (Object v : row.values()) {
            assertThat(String.valueOf(v)).doesNotContain(token);
        }
    }

    @Test
    @DisplayName("AC1: 発行応答の平文は1回だけ。記事の他の応答（詳細）にトークンは出ない")
    void ac1_平文は発行応答だけ() throws Exception {
        Long postId = newPost(PostStatus.DRAFT);
        String token = issueToken(adminId, postId);
        String json = mockMvc.perform(get("/api/v1/blog/posts/{slug}", slugOf(postId))
                        .param("teamId", teamId.toString()).with(user(adminId.toString())))
                .andReturn().getResponse().getContentAsString();
        assertThat(json).doesNotContain(token);
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC2: 閲覧
    // ═════════════════════════════════════════════════════════════════════

    @ParameterizedTest
    @EnumSource(value = PostStatus.class, names = {"DRAFT", "PENDING_REVIEW"})
    @DisplayName("AC2: 有効トークンなら未ログインも、スコープ非メンバーのログイン者も200で本文を取得できる")
    void ac2_閲覧(PostStatus status) throws Exception {
        Long postId = newPost(status);
        String token = issueToken(adminId, postId);

        for (var req : List.of(get(VIEW, token), get(VIEW, token).with(user(outsiderId.toString())))) {
            mockMvc.perform(req)
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.title").value("記事 " + slugOf(postId)))
                    .andExpect(jsonPath("$.data.body").value("本文 " + slugOf(postId)));
        }
    }

    @Test
    @DisplayName("AC2: 応答は公開用 DTO。作者の内部ID・却下理由・トークン・リアクション等を出さない")
    void ac2_余計な項目を出さない() throws Exception {
        Long postId = newPost(PostStatus.DRAFT);
        String token = issueToken(adminId, postId);
        String json = mockMvc.perform(get(VIEW, token)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        JsonNode data = objectMapper.readTree(json).path("data");
        assertThat(data.fieldNames()).toIterable()
                .containsExactlyInAnyOrder("title", "body", "expiresAt");
        assertThat(json).doesNotContain("authorId").doesNotContain("rejectionReason")
                .doesNotContain("mitayo").doesNotContain("previewToken").doesNotContain(token);
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC3: 一律 404 CMS_001
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC3: 期限切れ・無効化済み・再発行で置換された旧トークン・公開済み・論理削除・1文字違いは、存在しないトークンと完全に同一の404 CMS_001")
    void ac3_一律404() throws Exception {
        Outcome missing = outcome(get(VIEW, MISSING_TOKEN));
        assertThat(missing.status()).isEqualTo(404);
        assertThat(missing.body()).contains("CMS_001");

        // 期限切れ
        Long expired = newPost(PostStatus.DRAFT);
        String expiredToken = issueToken(adminId, expired);
        jdbc.update("UPDATE blog_posts SET preview_token_expires_at = ? WHERE id = ?",
                LocalDateTime.now(java.time.ZoneOffset.UTC).minusMinutes(1), expired); // 生 SQL の格納基準は UTC
        assertThat(outcome(get(VIEW, expiredToken))).isEqualTo(missing);

        // 無効化済み
        Long revoked = newPost(PostStatus.DRAFT);
        String revokedToken = issueToken(adminId, revoked);
        mockMvc.perform(delete(ISSUE, revoked).with(user(adminId.toString()))).andExpect(status().isOk());
        assertThat(outcome(get(VIEW, revokedToken))).isEqualTo(missing);
        Map<String, Object> row = jdbc.queryForMap(
                "SELECT preview_token_hash, preview_token_expires_at FROM blog_posts WHERE id = ?", revoked);
        assertThat(row.get("preview_token_hash")).isNull();
        assertThat(row.get("preview_token_expires_at")).isNull();

        // 再発行で旧トークンは失効し、新しいほうは通る
        Long reissued = newPost(PostStatus.DRAFT);
        String oldToken = issueToken(adminId, reissued);
        String newToken = issueToken(adminId, reissued);
        assertThat(newToken).isNotEqualTo(oldToken);
        assertThat(outcome(get(VIEW, oldToken))).isEqualTo(missing);
        mockMvc.perform(get(VIEW, newToken)).andExpect(status().isOk());

        // 公開済みになった記事（公開時にハッシュも消える）
        Long published = newPost(PostStatus.DRAFT);
        String publishedToken = issueToken(adminId, published);
        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .patch("/api/v1/blog/posts/{id}/publish", published)
                        .contentType("application/json").content("{\"status\":\"PUBLISHED\"}")
                        .with(user(adminId.toString())))
                .andExpect(status().isOk());
        assertThat(outcome(get(VIEW, publishedToken))).isEqualTo(missing);
        assertThat(jdbc.queryForObject("SELECT preview_token_hash FROM blog_posts WHERE id = ?",
                String.class, published)).isNull();

        // 論理削除された記事
        Long deleted = newPost(PostStatus.DRAFT);
        String deletedToken = issueToken(adminId, deleted);
        jdbc.update("UPDATE blog_posts SET deleted_at = ? WHERE id = ?", LocalDateTime.now(), deleted);
        assertThat(outcome(get(VIEW, deletedToken))).isEqualTo(missing);

        // 1文字違い
        Long typo = newPost(PostStatus.DRAFT);
        String good = issueToken(adminId, typo);
        char last = good.charAt(good.length() - 1);
        String bad = good.substring(0, good.length() - 1) + (last == 'A' ? 'B' : 'A');
        assertThat(outcome(get(VIEW, bad))).isEqualTo(missing);
        mockMvc.perform(get(VIEW, good)).andExpect(status().isOk());
    }

    @Test
    @DisplayName("AC3: 記事のステータスが DRAFT/PENDING_REVIEW 以外（承認待ち等）に変わっていたら404（ハッシュが残っていても通さない）")
    void ac3_対象外ステータスは404() throws Exception {
        Outcome missing = outcome(get(VIEW, MISSING_TOKEN));
        for (PostStatus s : List.of(PostStatus.ARCHIVED, PostStatus.REJECTED, PostStatus.PENDING_SELF_REVIEW,
                PostStatus.PUBLISHED)) {
            Long id = newPost(PostStatus.DRAFT);
            String token = issueToken(adminId, id);
            jdbc.update("UPDATE blog_posts SET status = ? WHERE id = ?", s.name(), id);
            assertThat(outcome(get(VIEW, token))).as(s.name()).isEqualTo(missing);
        }
    }

    @Test
    @DisplayName("AC3: スコープが論理削除済み・PROVISIONED なら404")
    void ac3_スコープ異常は404() throws Exception {
        Outcome missing = outcome(get(VIEW, MISSING_TOKEN));
        Long id = newPost(PostStatus.DRAFT);
        String token = issueToken(adminId, id);
        mockMvc.perform(get(VIEW, token)).andExpect(status().isOk());

        jdbc.update("UPDATE teams SET lifecycle_status = 'PROVISIONED' WHERE id = ?", teamId);
        assertThat(outcome(get(VIEW, token))).isEqualTo(missing);
        jdbc.update("UPDATE teams SET lifecycle_status = 'ACTIVE' WHERE id = ?", teamId);
        mockMvc.perform(get(VIEW, token)).andExpect(status().isOk());

        jdbc.update("UPDATE teams SET deleted_at = ? WHERE id = ?", LocalDateTime.now(), teamId);
        assertThat(outcome(get(VIEW, token))).isEqualTo(missing);
    }

    @Test
    @DisplayName("AC3/AC3b: ちょうど期限は失効（404）、期限の1秒前は有効（固定の今を渡す）")
    void ac3_境界() throws Exception {
        Long id = newPost(PostStatus.DRAFT);
        String token = issueToken(adminId, id);
        // 生 SQL は UTC 壁時計で返る（hibernate.jdbc.time_zone=UTC）。業務の壁時計（JST）で読むため Hibernate 経由の値で境界を取る。
        LocalDateTime expiresAt = tx.execute(st -> em.find(BlogPostEntity.class, id).getPreviewTokenExpiresAt());

        assertThat(previewService.getPreview(token, expiresAt.minusSeconds(1)).title()).startsWith("記事 ");
        assertThatThrownBy(() -> previewService.getPreview(token, expiresAt))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode().getCode()).isEqualTo("CMS_001"));
        assertThatThrownBy(() -> previewService.getPreview(token, expiresAt.plusSeconds(1)))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode().getCode()).isEqualTo("CMS_001"));
    }

    // ═════════════════════════════════════════════════════════════════════
    // 空・null・不正形式
    // ═════════════════════════════════════════════════════════════════════

    @ParameterizedTest
    @ValueSource(strings = {" ", "   ", "a", "abc$def", "日本語トークン",
            "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA ", "<script>"})
    @DisplayName("空白・短すぎ・base64url 以外の文字を含むトークンは500にならず存在しないトークンと同じ404")
    void 不正形式は404(String token) throws Exception {
        Outcome missing = outcome(get(VIEW, MISSING_TOKEN));
        assertThat(outcome(get(VIEW, token))).isEqualTo(missing);
    }

    @ParameterizedTest
    @ValueSource(strings = {"abc+def/ghi=", "../../etc/passwd"})
    @DisplayName("スラッシュや .. を含むトークンはプレビューの経路に乗らず、500にならず本文も返らない")
    void 経路を外れるトークンは通らない(String token) throws Exception {
        Outcome out = outcome(get(VIEW, token));
        assertThat(out.status()).isIn(400, 401, 404);
        assertThat(out.body()).doesNotContain("\"data\"");
    }

    @Test
    @DisplayName("長すぎるトークン（10000文字）は404。空のトークン（末尾スラッシュ）も404で500にならない")
    void 長すぎると空は404() throws Exception {
        Outcome missing = outcome(get(VIEW, MISSING_TOKEN));
        assertThat(outcome(get(VIEW, "A".repeat(10_000)))).isEqualTo(missing);
        assertThat(outcome(get("/api/v1/public/blog-posts/preview/")).status()).isEqualTo(404);
        assertThat(outcome(get("/api/v1/public/blog-posts/preview")).status()).isIn(401, 404);
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC4: 発行・無効化の認可
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC4: 書込できず閲覧もできない者は404、閲覧できる者は403、PUBLISHED への発行は409、未ログインは401、他チームADMINは404")
    void ac4_認可() throws Exception {
        Long draft = newPost(PostStatus.DRAFT);
        issue(memberId, draft).andExpect(status().isNotFound()).andExpect(jsonPath("$.error.code").value("CMS_001"));
        issue(outsiderId, draft).andExpect(status().isNotFound());
        issue(foreignAdminId, draft).andExpect(status().isNotFound());
        mockMvc.perform(post(ISSUE, draft)).andExpect(status().isUnauthorized());
        mockMvc.perform(delete(ISSUE, draft)).andExpect(status().isUnauthorized());
        assertThat(hash(draft)).isNull();

        // 書込できない者は、状態（ARCHIVED）より先に認可で止まる。409 にして状態を教えない。
        // F00 は ARCHIVED を作者・管理者以外に見せないため、不存在と同じ404（見えない記事の秘匿）。
        Long archived = newPost(PostStatus.ARCHIVED);
        issue(memberId, archived).andExpect(status().isNotFound()).andExpect(jsonPath("$.error.code").value("CMS_001"));
        mockMvc.perform(delete(ISSUE, archived).with(user(memberId.toString()))).andExpect(status().isNotFound());
        assertThat(hash(archived)).isNull();

        // 閲覧できる（公開済み）が書込できない者は403
        Long published = newPost(PostStatus.PUBLISHED);
        mockMvc.perform(delete(ISSUE, published).with(user(memberId.toString()))).andExpect(status().isForbidden());
        issue(adminId, published).andExpect(status().isConflict()).andExpect(jsonPath("$.error.code").value("CMS_010"));
        issue(memberId, published).andExpect(status().isForbidden());
        assertThat(hash(published)).isNull();

        // 無効化も書込の門。他人は 404
        String token = issueToken(adminId, draft);
        mockMvc.perform(delete(ISSUE, draft).with(user(memberId.toString()))).andExpect(status().isNotFound());
        mockMvc.perform(get(VIEW, token)).andExpect(status().isOk());
    }

    @Test
    @DisplayName("発行できる状態は DRAFT / PENDING_REVIEW だけ。ARCHIVED・REJECTED・PENDING_SELF_REVIEW は409 CMS_029、PUBLISHED は409 CMS_010")
    void 発行できない状態は409() throws Exception {
        for (PostStatus s : List.of(PostStatus.ARCHIVED, PostStatus.REJECTED, PostStatus.PENDING_SELF_REVIEW)) {
            Long id = newPost(s);
            issue(adminId, id).andExpect(status().isConflict()).andExpect(jsonPath("$.error.code").value("CMS_029"));
            assertThat(hash(id)).as(s.name()).isNull();
        }
        Long published = newPost(PostStatus.PUBLISHED);
        issue(adminId, published).andExpect(status().isConflict()).andExpect(jsonPath("$.error.code").value("CMS_010"));
        assertThat(hash(published)).isNull();

        Long pending = newPost(PostStatus.PENDING_REVIEW);
        String token = issueToken(adminId, pending);
        mockMvc.perform(get(VIEW, token)).andExpect(status().isOk());
    }

    @Test
    @DisplayName("非公開（UNPUBLISHED。CMP-261202-1047）の記事への発行は409 CMS_029 で保存しない。発行後に UNPUBLISHED へ変わった記事のリンクは404")
    void 非公開の記事は発行できず閲覧も404() throws Exception {
        Long unpublished = newPost(PostStatus.UNPUBLISHED);
        issue(adminId, unpublished).andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("CMS_029"));
        assertThat(hash(unpublished)).isNull();

        Outcome missing = outcome(get(VIEW, MISSING_TOKEN));
        Long id = newPost(PostStatus.DRAFT);
        String token = issueToken(adminId, id);
        jdbc.update("UPDATE blog_posts SET status = ? WHERE id = ?", PostStatus.UNPUBLISHED.name(), id);
        assertThat(outcome(get(VIEW, token))).isEqualTo(missing);
    }

    @Test
    @DisplayName("論理削除するとプレビュートークンのハッシュと期限が NULL になり、リンクは404になる")
    void 論理削除でトークンが消える() throws Exception {
        Long id = newPost(PostStatus.DRAFT);
        String token = issueToken(adminId, id);
        mockMvc.perform(get(VIEW, token)).andExpect(status().isOk());

        tx.executeWithoutResult(st -> {
            em.find(BlogPostEntity.class, id).softDelete();
            em.flush();
        });

        assertThat(hash(id)).isNull();
        assertThat(jdbc.queryForObject("SELECT preview_token_expires_at FROM blog_posts WHERE id = ?",
                LocalDateTime.class, id)).isNull();
        assertThat(outcome(get(VIEW, token)).status()).isEqualTo(404);
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC5: ヘッダ
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC5: プレビュー応答に no-store・no-referrer・noindex が付く（404 にも付く）")
    void ac5_ヘッダ() throws Exception {
        Long id = newPost(PostStatus.DRAFT);
        String token = issueToken(adminId, id);
        mockMvc.perform(get(VIEW, token)).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", org.hamcrest.Matchers.containsString("no-store")))
                .andExpect(header().string("Referrer-Policy", "no-referrer"))
                .andExpect(header().string("X-Robots-Tag", org.hamcrest.Matchers.containsString("noindex")));
        mockMvc.perform(get(VIEW, MISSING_TOKEN)).andExpect(status().isNotFound())
                .andExpect(header().string("Cache-Control", org.hamcrest.Matchers.containsString("no-store")))
                .andExpect(header().string("Referrer-Policy", "no-referrer"))
                .andExpect(header().string("X-Robots-Tag", org.hamcrest.Matchers.containsString("noindex")));
    }

    // ═════════════════════════════════════════════════════════════════════
    // 認可: 越境・書込不可
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("認可: 記事Aのトークンで記事Bは読めない。トークン付きでも書込APIと旧 previewToken 経路は通らない")
    void 越境と書込不可() throws Exception {
        Long a = newPost(PostStatus.DRAFT);
        Long b = newPost(PostStatus.DRAFT);
        String tokenA = issueToken(adminId, a);

        mockMvc.perform(get(VIEW, tokenA)).andExpect(jsonPath("$.data.title").value("記事 " + slugOf(a)));
        assertThat(hash(b)).isNull();

        // 書込 API: 未ログインは401、ログイン済みでも権限が無ければ通らない
        mockMvc.perform(put("/api/v1/blog/posts/{id}", b).param("previewToken", tokenA)
                        .contentType("application/json").content("{\"title\":\"x\",\"body\":\"y\",\"version\":" + versionOf(b) + "}"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(put("/api/v1/blog/posts/{id}", a).param("previewToken", tokenA)
                        .contentType("application/json").content("{\"title\":\"x\",\"body\":\"y\",\"version\":" + versionOf(a) + "}")
                        .with(user(outsiderId.toString())))
                .andExpect(status().isNotFound());

        // 旧経路 ?previewToken= は廃止。トークンを付けても下書きは読めない
        mockMvc.perform(get("/api/v1/blog/posts/{slug}", slugOf(a)).param("teamId", teamId.toString())
                        .param("previewToken", tokenA).with(user(outsiderId.toString())))
                .andExpect(status().isNotFound());
        mockMvc.perform(get("/api/v1/blog/posts/{slug}", slugOf(a)).param("teamId", teamId.toString())
                        .param("previewToken", tokenA))
                .andExpect(status().isUnauthorized());
    }

    // ═════════════════════════════════════════════════════════════════════
    // 途中失敗（実 commit）
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("途中失敗: 再発行の保存が DB で失敗したら旧トークンが残り、旧リンクは引き続き有効")
    void 再発行の失敗で旧トークンが残る() throws Exception {
        Long id = newPost(PostStatus.DRAFT);
        String oldToken = issueToken(adminId, id);
        String oldHash = hash(id);
        String trigger = "trg_cmp1736_" + key;
        jdbc.execute("CREATE TRIGGER " + trigger + " BEFORE UPDATE ON blog_posts FOR EACH ROW "
                + "BEGIN IF NEW.id = " + id + " AND OLD.preview_token_hash IS NOT NULL "
                + "AND NEW.preview_token_hash IS NOT NULL AND NEW.preview_token_hash <> OLD.preview_token_hash "
                + "THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'cmp1736 injected failure'; END IF; END");
        try {
            issue(adminId, id).andExpect(status().is5xxServerError());
        } finally {
            jdbc.execute("DROP TRIGGER IF EXISTS " + trigger);
        }
        assertThat(hash(id)).isEqualTo(oldHash);
        mockMvc.perform(get(VIEW, oldToken)).andExpect(status().isOk());
    }

    // ═════════════════════════════════════════════════════════════════════
    // CMP-261230-1201: 発行・無効化の応答の version で、続く自動保存が通る
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("CMP-261230-1201 AC1/AC4: 発行（再発行を含む）の応答の version は毎回 DB と一致し、その version の自動保存が200になる")
    void 発行の応答のversionで自動保存できる() throws Exception {
        Long id = newPost(PostStatus.DRAFT);
        for (int i = 0; i < 3; i++) {
            int before = versionOf(id);
            int version = responseVersion(issue(adminId, id));
            assertThat(version).as("発行 %d 回目", i + 1).isEqualTo(before + 1).isEqualTo(versionOf(id));
            autoSave(id, version).andExpect(status().isOk());
        }
        // 自動保存を挟まない連続の再発行でも、最後の応答の version で通る
        issue(adminId, id).andExpect(status().isOk());
        int last = responseVersion(issue(adminId, id));
        assertThat(last).isEqualTo(versionOf(id));
        autoSave(id, last).andExpect(status().isOk());
    }

    @Test
    @DisplayName("CMP-261230-1201: 発行の応答の version で保存（PUT）が200になる")
    void 発行の応答のversionで保存できる() throws Exception {
        Long id = newPost(PostStatus.DRAFT);
        int version = responseVersion(issue(adminId, id));
        mockMvc.perform(put("/api/v1/blog/posts/{id}", id)
                        .contentType("application/json")
                        .content("{\"title\":\"保存\",\"body\":\"保存した本文\",\"version\":" + version + "}")
                        .with(user(adminId.toString())))
                .andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT body FROM blog_posts WHERE id = ?", String.class, id))
                .isEqualTo("保存した本文");
        assertThat(versionOf(id)).isEqualTo(version + 1);
    }

    @Test
    @DisplayName("CMP-261230-1201 AC2: 無効化は200で postId と version だけを返し、version は DB と一致し、その version の自動保存が200になる")
    void 無効化の応答のversionで自動保存できる() throws Exception {
        Long id = newPost(PostStatus.DRAFT);
        issueToken(adminId, id);
        int before = versionOf(id);

        MvcResult r = revoke(adminId, id).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.postId").value(id)).andReturn();
        JsonNode data = objectMapper.readTree(r.getResponse().getContentAsString()).path("data");
        assertThat(data.fieldNames()).toIterable().containsExactlyInAnyOrder("postId", "version");
        assertThat(data.path("version").asInt()).isEqualTo(before + 1).isEqualTo(versionOf(id));
        assertThat(hash(id)).isNull();
        autoSave(id, data.path("version").asInt()).andExpect(status().isOk());
    }

    @Test
    @DisplayName("CMP-261230-1201 AC3: リンクが無い記事の無効化も200。version は DB と一致し、続く自動保存が通る（version は必ず1進む）")
    void リンクが無い記事の無効化でも自動保存できる() throws Exception {
        Long id = newPost(PostStatus.DRAFT);
        int before = versionOf(id);
        int version = responseVersion(revoke(adminId, id));
        // 進めないと「他者の更新で+1」と「自分の無効化で+1」を編集画面が区別できず、他者の更新を黙って上書きする
        assertThat(version).isEqualTo(before + 1).isEqualTo(versionOf(id));
        autoSave(id, version).andExpect(status().isOk());
    }

    @Test
    @DisplayName("CMP-261230-1201: リンクが無い記事に他者の更新が入った後の無効化は、応答の version が読込時+2 になる（編集画面が競合と分かる）")
    void 他者の更新の後の無効化は読込時より2進む() throws Exception {
        Long id = newPost(PostStatus.DRAFT);
        int held = versionOf(id);
        autoSave(id, held).andExpect(status().isOk()); // 他者（別タブ）の更新
        assertThat(responseVersion(revoke(adminId, id))).isEqualTo(held + 2);
    }

    @Test
    @DisplayName("CMP-261230-1201 AC5: 発行・無効化の前の古い version を送る自動保存は、今までどおり409 CMS_009")
    void 古いversionの自動保存は409() throws Exception {
        Long id = newPost(PostStatus.DRAFT);
        int beforeIssue = versionOf(id);
        issueToken(adminId, id);
        autoSave(id, beforeIssue).andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("CMS_009"));

        int beforeRevoke = versionOf(id);
        revoke(adminId, id).andExpect(status().isOk());
        autoSave(id, beforeRevoke).andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("CMS_009"));
    }

    @Test
    @DisplayName("CMP-261230-1201 AC8: 発行の応答は no-store のまま。書込できない者の発行・無効化は version を進めない")
    void 発行のヘッダと拒否時のversion() throws Exception {
        Long draft = newPost(PostStatus.DRAFT);
        int before = versionOf(draft);
        issue(memberId, draft).andExpect(status().isNotFound());
        revoke(memberId, draft).andExpect(status().isNotFound());
        Long published = newPost(PostStatus.PUBLISHED);
        int publishedBefore = versionOf(published);
        revoke(memberId, published).andExpect(status().isForbidden());
        assertThat(versionOf(draft)).isEqualTo(before);
        assertThat(versionOf(published)).isEqualTo(publishedBefore);

        issue(adminId, draft).andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"));
    }

    // ═════════════════════════════════════════════════════════════════════
    // 性能・レート制限
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("性能: 照合は preview_token_hash の一意索引1本（EXPLAIN が const で索引を使う）")
    void 照合は一意索引() throws Exception {
        Long id = newPost(PostStatus.DRAFT);
        issueToken(adminId, id); // 実在のハッシュで引く（存在しない値だと const 表の読取前に打ち切られ索引が見えない）
        List<Map<String, Object>> plan = jdbc.queryForList(
                "EXPLAIN SELECT id FROM blog_posts WHERE preview_token_hash = ?", hash(id));
        assertThat(plan).hasSize(1);
        assertThat(plan.get(0).get("key")).isNotNull();
        assertThat(String.valueOf(plan.get(0).get("type"))).isEqualTo("const");
    }

    @Test
    @DisplayName("レート制限: プレビュー閲覧は公開区画で制限され、超過で429 + Retry-After")
    void レート制限() throws Exception {
        Map<String, AtomicLong> counters = new ConcurrentHashMap<>();
        willAnswer(inv -> {
            List<?> keys = inv.getArgument(1);
            String redisKey = String.valueOf(keys.get(0));
            String counterKey = redisKey.substring(0, redisKey.lastIndexOf(':'));
            return counters.computeIfAbsent(counterKey, k -> new AtomicLong()).incrementAndGet();
        }).given(redisTemplate).execute(any(RedisScript.class), anyList(), any());

        int tooMany = -1;
        for (int i = 1; i <= 200; i++) {
            MvcResult r = mockMvc.perform(get(VIEW, MISSING_TOKEN)
                    .servletPath("/api/v1/public/blog-posts/preview/" + MISSING_TOKEN)).andReturn();
            if (r.getResponse().getStatus() == 429) {
                tooMany = i;
                assertThat(r.getResponse().getHeader("Retry-After")).isNotNull();
                break;
            }
            assertThat(r.getResponse().getStatus()).isEqualTo(404);
        }
        assertThat(tooMany).as("200回以内に429が返ること").isPositive();
    }

    // ═════════════════════════════════════════════════════════════════════
    // ヘルパ
    // ═════════════════════════════════════════════════════════════════════

    private record Outcome(int status, String body) {
    }

    private Outcome outcome(org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder req)
            throws Exception {
        MvcResult r = mockMvc.perform(req).andReturn();
        return new Outcome(r.getResponse().getStatus(), r.getResponse().getContentAsString());
    }

    private ResultActions issue(Long actor, Long postId) throws Exception {
        return mockMvc.perform(post(ISSUE, postId).with(user(actor.toString())));
    }

    private ResultActions revoke(Long actor, Long postId) throws Exception {
        return mockMvc.perform(delete(ISSUE, postId).with(user(actor.toString())));
    }

    private ResultActions autoSave(Long postId, int version) throws Exception {
        return mockMvc.perform(patch("/api/v1/blog/posts/{id}/auto-save", postId)
                .contentType("application/json")
                .content("{\"title\":\"自動保存\",\"body\":\"本文\",\"version\":" + version + "}")
                .with(user(adminId.toString())));
    }

    /** 200 の応答の {@code data.version}。項目が無ければ落とす。 */
    private int responseVersion(ResultActions actions) throws Exception {
        String json = actions.andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        JsonNode version = objectMapper.readTree(json).path("data").path("version");
        assertThat(version.isInt()).as("data.version が応答にあること: %s", json).isTrue();
        return version.asInt();
    }

    private String issueToken(Long actor, Long postId) throws Exception {
        String json = issue(actor, postId).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        return objectMapper.readTree(json).path("data").path("previewToken").asText();
    }

    private String hash(Long postId) {
        return jdbc.queryForObject("SELECT preview_token_hash FROM blog_posts WHERE id = ?", String.class, postId);
    }

    private String slugOf(Long postId) {
        return jdbc.queryForObject("SELECT slug FROM blog_posts WHERE id = ?", String.class, postId);
    }

    /** 保存済みの version（PUT・自動保存の必須項目。認可判定へ届かせるため正しい値を送る）。 */
    private int versionOf(Long postId) {
        return ((Number) tx.execute(s -> em.createNativeQuery("SELECT version FROM blog_posts WHERE id = :id")
                .setParameter("id", postId).getSingleResult())).intValue();
    }

    private Long newPost(PostStatus status) {
        Long id = tx.execute(s -> {
            String slug = "p-" + UUID.randomUUID();
            BlogPostEntity post = BlogPostEntity.builder()
                    .teamId(teamId).authorId(adminId)
                    .title("記事 " + slug).slug(slug).body("本文 " + slug).excerpt("要約")
                    .postType(PostType.BLOG).visibility(Visibility.PUBLIC).status(status)
                    .readingTimeMinutes((short) 1).build();
            em.persist(post);
            em.flush();
            return post.getId();
        });
        createdPostIds.add(id);
        return id;
    }

    private Long saveUser(String role) {
        UserEntity entity = UserEntity.builder().email("pv-" + role + "-" + key + "@example.com")
                .lastName("試練").firstName(role).displayName("プレビュー " + role).isSearchable(true)
                .locale("ja").timezone("Asia/Tokyo").status(UserEntity.UserStatus.ACTIVE).build();
        em.persist(entity);
        em.flush();
        return entity.getId();
    }
}
