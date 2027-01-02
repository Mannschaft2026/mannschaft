package com.mannschaft.app.cms;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.cms.dto.BlogMediaUploadUrlRequest;
import com.mannschaft.app.cms.entity.BlogPostEntity;
import com.mannschaft.app.cms.entity.BlogPostRevisionEntity;
import com.mannschaft.app.cms.media.BlogMediaScope;
import com.mannschaft.app.cms.service.BlogMediaAclService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.storage.quota.StorageScopeType;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.ScopeLifecycleRaceTestSupport;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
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
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.context.transaction.TestTransaction;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * CMP-261207-0832 掲載申請モデル PR1: チーム・組織のブログへ直接書けるのはスコープ管理者だけ（試練）。
 *
 * <p>正本は F06.1（CMP-261206-2032 改訂）。チーム・組織の記事の作成・書込の門（PUT・削除・公開・自動保存・復元・
 * 複製・プレビュー発行／無効化・編集用取得・一括操作）・画像アップロード・お知らせの {@code BLOG_POST} チャネルは、
 * スコープの ADMIN と {@code MANAGE_CONTENT} を持つ DEPUTY_ADMIN だけが通る。MEMBER は作者本人でも 403（閲覧できる
 * 記事）、{@code MANAGE_CONTENT} の無い DEPUTY_ADMIN・SUPPORTER・SYSTEM_ADMIN 単独・他テナントも書けない
 * （閲覧できる記事は 403 COMMON_002、閲覧できない記事は不存在と同一の 404。記事本体は CMS_001、
 * 画像アップロード URL 発行は STORAGE_005）。直接記事の状態遷移は表に
 * 無ければ 409 CMS_008（役割の判定が先）。個人ブログ（作者本人）は従来どおり。</p>
 *
 * <p>DEPUTY_ADMIN の {@code MANAGE_CONTENT} は権限グループで委任されたものだけ（CMP-261224-1218。
 * {@code role_permissions} の既定行の有無に依らない）。持つ DEPUTY_ADMIN には権限グループで個別に付与する。</p>
 *
 * <p>ロール: TA チーム ADMIN・TD チーム DEPUTY（MANAGE_CONTENT あり）・TDN チーム DEPUTY（なし）・M チーム／組織の
 * MEMBER（旧ワークフローで書いた記事の作者）・S チームの SUPPORTER・SA SYSTEM_ADMIN 単独・XA 他チーム ADMIN・
 * OA 組織 ADMIN・OD 組織 DEPUTY（MANAGE_CONTENT あり）。</p>
 */
@AutoConfigureMockMvc
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261207-0832 チーム・組織のブログへ直接書けるのはスコープ管理者だけ（試練）")
class BlogPostDirectWriteScopeManagerIT extends AbstractMySqlIntegrationTest {

    private static final String POSTS = "/api/v1/blog/posts";
    private static final String MY_POSTS = "/api/v1/users/me/blog/posts";
    private static final String MANAGE_CONTENT = "MANAGE_CONTENT";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private BlogMediaAclService mediaAclService;

    @PersistenceContext
    private EntityManager em;

    private String key;
    private Long teamId;
    private Long orgId;
    private Long otherTeamId;

    private Long teamAdminId;
    private Long teamDeputyId;
    private Long teamDeputyNoContentId;
    private Long memberId;
    private Long supporterId;
    private Long sysAdminId;
    private Long foreignAdminId;
    private Long orgAdminId;
    private Long orgDeputyId;

    /** 記事 ID を受ける書込系（書込の門を通る経路）。 */
    enum Op {
        PUT(200), DELETE(204), PUBLISH(200), AUTO_SAVE(200), DUPLICATE(201), RESTORE(200),
        PREVIEW_TOKEN_ISSUE(200), PREVIEW_TOKEN_REVOKE(200), EDIT_SOURCE(200),
        /** public-visible も書込の門と同じ（閲覧できて書けないときの 403 は PUBLIC_011）。 */
        PUBLIC_VISIBLE(200, "PUBLIC_011");

        final int success;
        /** 閲覧できるが書けないときの 403 のエラーコード。 */
        final String forbidden;

        Op(int success) {
            this(success, "COMMON_002");
        }

        Op(int success, String forbidden) {
            this.success = success;
            this.forbidden = forbidden;
        }
    }

    enum Scope { TEAM, ORGANIZATION }

    @Autowired private PlatformTransactionManager transactionManager;

    private void createCommittedScopes() {
        key = UUID.randomUUID().toString().substring(0, 8);
        var transaction = new TransactionTemplate(transactionManager);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        transaction.executeWithoutResult(status -> {
            teamId = TeamOrgFixtureHelper.insertTeam(em, "直接書込のチーム", "blog-dw-team-" + key);
            orgId = TeamOrgFixtureHelper.insertOrganization(em, "直接書込の組織", "blog-dw-org-" + key);
            otherTeamId = TeamOrgFixtureHelper.insertTeam(em, "他テナントのチーム", "blog-dw-other-" + key);
        });
    }

    @AfterEach
    void deleteCommittedScopes() {
        if (TestTransaction.isActive()) {
            TestTransaction.flagForRollback();
            TestTransaction.end();
        }
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            deleteParent("TEAM", "teams", teamId);
            deleteParent("ORGANIZATION", "organizations", orgId);
            deleteParent("TEAM", "teams", otherTeamId);
        });
    }

    private void deleteParent(String kind, String table, Long id) {
        if (id != null) {
            ScopeLifecycleRaceTestSupport.deleteOwnedLockIfPresent(em, kind, id);
            em.createNativeQuery("DELETE FROM " + table + " WHERE id = :id").setParameter("id", id).executeUpdate();
        }
    }

    @BeforeEach
    void setUp() {
        createCommittedScopes();

        teamAdminId = saveUser("team-admin");
        teamDeputyId = saveUser("team-deputy");
        teamDeputyNoContentId = saveUser("team-deputy-nc");
        memberId = saveUser("member");
        supporterId = saveUser("supporter");
        sysAdminId = saveUser("sysadmin");
        foreignAdminId = saveUser("foreign-admin");
        orgAdminId = saveUser("org-admin");
        orgDeputyId = saveUser("org-deputy");

        scopeRole(teamAdminId, "ADMIN", Scope.TEAM);
        scopeRole(teamDeputyId, "DEPUTY_ADMIN", Scope.TEAM);
        MembershipTestHelper.grantTeamDeputyPermission(em, teamDeputyId, teamId, MANAGE_CONTENT);
        scopeRole(teamDeputyNoContentId, "DEPUTY_ADMIN", Scope.TEAM);
        MembershipTestHelper.insertMembership(em, memberId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, memberId, ScopeType.ORGANIZATION, orgId, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, supporterId, ScopeType.TEAM, teamId, RoleKind.SUPPORTER);
        MembershipTestHelper.insertUserRole(em, sysAdminId, "SYSTEM_ADMIN", null, null);
        MembershipTestHelper.insertUserRole(em, foreignAdminId, "ADMIN", otherTeamId, null);
        MembershipTestHelper.insertMembership(em, foreignAdminId, ScopeType.TEAM, otherTeamId, RoleKind.MEMBER);
        scopeRole(orgAdminId, "ADMIN", Scope.ORGANIZATION);
        scopeRole(orgDeputyId, "DEPUTY_ADMIN", Scope.ORGANIZATION);
        MembershipTestHelper.grantOrganizationDeputyPermission(em, orgDeputyId, orgId, MANAGE_CONTENT);
        em.flush();
    }

    static Stream<Arguments> scopesAndOps() {
        return Arrays.stream(Scope.values())
                .flatMap(scope -> Arrays.stream(Op.values()).map(op -> Arguments.of(scope, op)));
    }

    // ═════════════════════════════════════════════════════════════════════
    // 作成
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("記事の作成（POST /blog/posts・個人経路で teamId 指定も同じ判定）")
    class Create {

        @Test
        @DisplayName("チーム記事を作れるのは ADMIN と MANAGE_CONTENT の DEPUTY だけ。MEMBER・MANAGE_CONTENT の無い DEPUTY・SUPPORTER・SYSTEM_ADMIN 単独・他テナント ADMIN は 403 で行を作らない")
        void チーム記事の作成() throws Exception {
            assertThat(create(POSTS, teamAdminId, "teamId", teamId).getResponse().getStatus()).isEqualTo(201);
            assertThat(create(POSTS, teamDeputyId, "teamId", teamId).getResponse().getStatus()).isEqualTo(201);

            long before = postCount();
            for (Long denied : List.of(memberId, teamDeputyNoContentId, supporterId, sysAdminId, foreignAdminId)) {
                assertThat(outcome(create(POSTS, denied, "teamId", teamId)))
                        .as("POST /blog/posts teamId user=" + denied).isEqualTo(new Outcome(403, "COMMON_002"));
                assertThat(outcome(create(MY_POSTS, denied, "teamId", teamId)))
                        .as("POST /users/me/blog/posts teamId user=" + denied)
                        .isEqualTo(new Outcome(403, "COMMON_002"));
            }
            assertThat(postCount()).as("拒否した作成は行を作らない").isEqualTo(before);
        }

        @Test
        @DisplayName("組織記事を作れるのは組織 ADMIN と MANAGE_CONTENT の組織 DEPUTY だけ。組織 MEMBER は 403")
        void 組織記事の作成() throws Exception {
            assertThat(create(POSTS, orgAdminId, "organizationId", orgId).getResponse().getStatus()).isEqualTo(201);
            assertThat(create(POSTS, orgDeputyId, "organizationId", orgId).getResponse().getStatus()).isEqualTo(201);
            assertThat(outcome(create(POSTS, memberId, "organizationId", orgId)))
                    .isEqualTo(new Outcome(403, "COMMON_002"));
            assertThat(outcome(create(MY_POSTS, memberId, "organizationId", orgId)))
                    .isEqualTo(new Outcome(403, "COMMON_002"));
            assertThat(outcome(create(POSTS, teamAdminId, "organizationId", orgId)))
                    .as("チームの ADMIN は組織の管理者ではない").isEqualTo(new Outcome(403, "COMMON_002"));
        }

        @Test
        @DisplayName("個人記事は従来どおり誰でも自分のブログに作れる（MEMBER も 201）")
        void 個人記事は従来どおり() throws Exception {
            assertThat(create(MY_POSTS, memberId, null, null).getResponse().getStatus()).isEqualTo(201);
            assertThat(create(POSTS, memberId, null, null).getResponse().getStatus()).isEqualTo(201);
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 書込の門
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("書込の門（記事 ID を受ける経路）")
    class WriteGate {

        @ParameterizedTest(name = "{0} {1}")
        @MethodSource("com.mannschaft.app.cms.BlogPostDirectWriteScopeManagerIT#scopesAndOps")
        @DisplayName("MEMBER は自分が作者のチーム・組織の記事でも書けない（閲覧できるので 403 COMMON_002）・DB 不変")
        void 作者のMEMBERは403(Scope scope, Op op) throws Exception {
            BlogPostEntity own = save(scope, memberId, Visibility.MEMBERS_ONLY, PostStatus.DRAFT);
            assertDenied(op, own, memberId, new Outcome(403, op.forbidden));
        }

        @ParameterizedTest(name = "{0}")
        @EnumSource(Op.class)
        @DisplayName("閲覧できる公開記事に MANAGE_CONTENT の無い DEPUTY は 403、閲覧できない SUPPORTER・他テナント ADMIN・非所属の SYSTEM_ADMIN 単独は同一 404（§3.6。SYSTEM_ADMIN は他テナント ADMIN と完全一致）・DB 不変")
        void 管理者でない者は書けない(Op op) throws Exception {
            BlogPostEntity published = save(Scope.TEAM, teamAdminId, Visibility.MEMBERS_ONLY, PostStatus.PUBLISHED);
            assertDenied(op, published, teamDeputyNoContentId, new Outcome(403, op.forbidden));
            assertDenied(op, published, supporterId, new Outcome(404, "CMS_001"));
            assertDenied(op, published, foreignAdminId, new Outcome(404, "CMS_001"));
            // 戦役 Z-A PR4（docs/security/03 §3.6）: 非所属の SYSTEM_ADMIN はメンバー限定記事を閲覧できず、
            // 「存在しない」と同一の 404 CMS_001。非所属の他テナント ADMIN の応答とステータス・本文まで完全一致する
            assertDenied(op, published, sysAdminId, new Outcome(404, "CMS_001"));
            Long revision = revisionOf(published);
            MvcResult sys = perform(op, published.getId(), revision, sysAdminId);
            MvcResult outsider = perform(op, published.getId(), revision, foreignAdminId);
            assertThat(sys.getResponse().getStatus()).as(op + " status").isEqualTo(outsider.getResponse().getStatus());
            assertThat(sys.getResponse().getContentAsString()).as(op + " body")
                    .isEqualTo(outsider.getResponse().getContentAsString());
        }

        @ParameterizedTest(name = "{0} {1}")
        @MethodSource("com.mannschaft.app.cms.BlogPostDirectWriteScopeManagerIT#scopesAndOps")
        @DisplayName("スコープ ADMIN と MANAGE_CONTENT の DEPUTY は他人（旧 MEMBER）の下書きも書ける")
        void スコープ管理者は書ける(Scope scope, Op op) throws Exception {
            Long admin = scope == Scope.TEAM ? teamAdminId : orgAdminId;
            Long deputy = scope == Scope.TEAM ? teamDeputyId : orgDeputyId;
            for (Long manager : List.of(admin, deputy)) {
                BlogPostEntity draft = save(scope, memberId, Visibility.MEMBERS_ONLY, PostStatus.DRAFT);
                assertThat(outcome(perform(op, draft.getId(), revisionOf(draft), manager)).status())
                        .as(scope + " " + op + " manager=" + manager).isEqualTo(op.success);
            }
        }

        @Test
        @DisplayName("一括操作: MEMBER は自分のチーム記事でも 403 で全体中断、MANAGE_CONTENT の DEPUTY は処理できる")
        void 一括操作() throws Exception {
            BlogPostEntity own = save(Scope.TEAM, memberId, Visibility.MEMBERS_ONLY, PostStatus.DRAFT);
            String before = snapshot(own.getId());

            JsonNode denied = bulk(memberId, "PUBLISH", own.getId());
            assertThat(denied.path("status").asInt()).isEqualTo(403);
            assertThat(denied.path("body").path("error").path("code").asText()).isEqualTo("COMMON_002");
            assertThat(snapshot(own.getId())).isEqualTo(before);

            JsonNode deniedDeputy = bulk(teamDeputyNoContentId, "PUBLISH", own.getId());
            assertThat(deniedDeputy.path("status").asInt()).as("下書きを閲覧できない DEPUTY は skip").isEqualTo(200);
            assertThat(deniedDeputy.path("body").path("data").path("processedCount").asInt()).isZero();
            assertThat(snapshot(own.getId())).isEqualTo(before);

            JsonNode allowed = bulk(teamDeputyId, "PUBLISH", own.getId());
            assertThat(allowed.path("status").asInt()).isEqualTo(200);
            assertThat(allowed.path("body").path("data").path("processedCount").asInt()).isEqualTo(1);
        }

        @Test
        @DisplayName("個人ブログの作者本人は従来どおり書ける（PUT・公開・複製）")
        void 個人ブログは従来どおり() throws Exception {
            BlogPostEntity personal = savePersonal(memberId, PostStatus.DRAFT);
            assertThat(outcome(perform(Op.PUT, personal.getId(), null, memberId)).status()).isEqualTo(200);
            assertThat(outcome(performPath(json(patch(MY_POSTS + "/{id}/publish", personal.getId()),
                    Map.of("status", "PUBLISHED")), memberId)).status()).isEqualTo(200);
            assertThat(outcome(perform(Op.DUPLICATE, personal.getId(), null, memberId)).status()).isEqualTo(201);
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 状態遷移表（409 CMS_008）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("直接記事の状態遷移表（表に無い遷移は 409 CMS_008、役割の判定が先）")
    class Transitions {

        @Test
        @DisplayName("ADMIN でも表に無い遷移（ARCHIVED→DRAFT・DRAFT→ARCHIVED・→PENDING_REVIEW・→REJECTED・PENDING_REVIEW→PUBLISHED）は 409 CMS_008 で記事を変えない")
        void 表に無い遷移は409() throws Exception {
            assertTransition(PostStatus.ARCHIVED, "DRAFT", teamAdminId, new Outcome(409, "CMS_008"));
            assertTransition(PostStatus.DRAFT, "ARCHIVED", teamAdminId, new Outcome(409, "CMS_008"));
            assertTransition(PostStatus.DRAFT, "PENDING_REVIEW", teamAdminId, new Outcome(409, "CMS_008"));
            assertTransition(PostStatus.PUBLISHED, "REJECTED", teamAdminId, new Outcome(409, "CMS_008"));
            assertTransition(PostStatus.PENDING_REVIEW, "PUBLISHED", teamAdminId, new Outcome(409, "CMS_008"));
            assertTransition(PostStatus.REJECTED, "PUBLISHED", teamAdminId, new Outcome(409, "CMS_008"));
            assertTransition(PostStatus.PUBLISHED, "PUBLISHED", teamAdminId, new Outcome(409, "CMS_008"));
        }

        @Test
        @DisplayName("旧ワークフローの残り（PENDING_REVIEW・REJECTED）は管理者が DRAFT へだけ戻せる")
        void 旧ワークフローの残りはDRAFTへ() throws Exception {
            assertTransition(PostStatus.PENDING_REVIEW, "DRAFT", teamAdminId, new Outcome(200, null));
            assertTransition(PostStatus.REJECTED, "DRAFT", teamDeputyId, new Outcome(200, null));
        }

        @Test
        @DisplayName("表にある遷移でも役割が足りなければ 403（作者の MEMBER の PUBLISHED→ARCHIVED・ARCHIVED→PUBLISHED・PENDING_REVIEW→DRAFT）")
        void 役割不足は403() throws Exception {
            assertTransition(PostStatus.PUBLISHED, "ARCHIVED", memberId, new Outcome(403, "COMMON_002"));
            // ARCHIVED は所属中の著者本人とスコープの DEPUTY_ADMIN 以上に閲覧可（マスター決定 2026-11-27、戦役 Z-A PR4。
            // 以前は SYSTEM_ADMIN だけが閲覧でき作者にも 404 だった）。閲覧できるが書けないので 403
            assertTransition(PostStatus.ARCHIVED, "PUBLISHED", memberId, new Outcome(403, "COMMON_002"));
            assertTransition(PostStatus.PENDING_REVIEW, "DRAFT", memberId, new Outcome(403, "COMMON_002"));
            assertTransition(PostStatus.DRAFT, "PENDING_REVIEW", memberId, new Outcome(403, "COMMON_002"));
        }

        @Test
        @DisplayName("旧ワークフローの残り（PENDING_REVIEW・REJECTED・PENDING_SELF_REVIEW）を DRAFT へ戻すと、未来の published_at も必ず消す（旧申請の予約で承認を迂回させない）")
        void 旧状態から下書きへ戻すと予約を消す() throws Exception {
            for (PostStatus from : List.of(PostStatus.PENDING_REVIEW, PostStatus.REJECTED, PostStatus.PENDING_SELF_REVIEW)) {
                BlogPostEntity post = save(Scope.TEAM, memberId, Visibility.MEMBERS_ONLY, from);
                em.createNativeQuery("UPDATE blog_posts SET published_at = '2099-01-01 00:00:00' WHERE id = :id")
                        .setParameter("id", post.getId()).executeUpdate();
                Outcome actual = outcome(performPath(json(patch(POSTS + "/{id}/publish", post.getId()),
                        Map.of("status", "DRAFT")), teamAdminId));
                assertThat(actual).as(from + " → DRAFT").isEqualTo(new Outcome(200, null));
                assertThat(statusOf(post.getId())).isEqualTo("DRAFT");
                assertThat(em.createNativeQuery("SELECT published_at FROM blog_posts WHERE id = :id")
                        .setParameter("id", post.getId()).getSingleResult()).as(from + " の予約は消える").isNull();
            }
        }

        @Test
        @DisplayName("DRAFT 以外（ARCHIVED）から PUBLISHED へ publishedAt を指定すると 400 COMMON_001。記事は変えない")
        void 下書き以外からの予約公開は400() throws Exception {
            BlogPostEntity post = save(Scope.TEAM, memberId, Visibility.MEMBERS_ONLY, PostStatus.ARCHIVED);
            String before = snapshot(post.getId());
            Outcome actual = outcome(performPath(json(patch(POSTS + "/{id}/publish", post.getId()),
                    Map.of("status", "PUBLISHED", "publishedAt", "2099-01-01T00:00:00")), teamAdminId));
            assertThat(actual).isEqualTo(new Outcome(400, "COMMON_001"));
            assertThat(snapshot(post.getId())).isEqualTo(before);
        }

        @Test
        @DisplayName("チーム・組織の記事のセルフレビューは管理者でも 409 CMS_008（旧データは publish で DRAFT へ戻す）。記事は変えない")
        void 直接記事のセルフレビューは409() throws Exception {
            for (Scope scope : Scope.values()) {
                BlogPostEntity post = save(scope, teamAdminId, Visibility.MEMBERS_ONLY, PostStatus.PENDING_SELF_REVIEW);
                Long admin = scope == Scope.TEAM ? teamAdminId : orgAdminId;
                String before = snapshot(post.getId());
                Outcome actual = outcome(performPath(json(patch(MY_POSTS + "/{id}/self-review", post.getId()),
                        Map.of("action", "PUBLISH")), admin));
                assertThat(actual).as(scope + " self-review").isEqualTo(new Outcome(409, "CMS_008"));
                assertThat(snapshot(post.getId())).isEqualTo(before);
            }
        }

        private void assertTransition(PostStatus from, String to, Long actor, Outcome expected) throws Exception {
            BlogPostEntity post = save(Scope.TEAM, memberId, Visibility.MEMBERS_ONLY, from);
            String before = snapshot(post.getId());
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("status", to);
            if ("REJECTED".equals(to)) {
                body.put("rejectionReason", "理由");
            }
            Outcome actual = outcome(performPath(json(patch(POSTS + "/{id}/publish", post.getId()), body), actor));
            assertThat(actual).as(from + " → " + to + " actor=" + actor).isEqualTo(expected);
            if (expected.status() != 200) {
                assertThat(snapshot(post.getId())).as(from + " → " + to + " DB 不変").isEqualTo(before);
            } else {
                assertThat(statusOf(post.getId())).isEqualTo(to);
            }
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 一覧の管理者判定（非公開記事を出す相手）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("一覧の管理者判定は書込の門と同じ（ADMIN・MANAGE_CONTENT の DEPUTY だけに UNPUBLISHED を出す）")
    class ListManager {

        @Test
        @DisplayName("チーム一覧の UNPUBLISHED は ADMIN と MANAGE_CONTENT の DEPUTY に出て、MANAGE_CONTENT の無い DEPUTY には出ない")
        void 非公開記事を出す相手() throws Exception {
            BlogPostEntity hidden = save(Scope.TEAM, memberId, Visibility.MEMBERS_ONLY, PostStatus.UNPUBLISHED);
            for (Long manager : List.of(teamAdminId, teamDeputyId)) {
                assertThat(listSlugs(manager)).as("manager=" + manager).contains(hidden.getSlug());
            }
            assertThat(listSlugs(teamDeputyNoContentId)).doesNotContain(hidden.getSlug());
        }

        private List<String> listSlugs(Long viewer) throws Exception {
            MvcResult res = performPath(get(POSTS).param("teamId", teamId.toString()), viewer);
            assertThat(res.getResponse().getStatus()).as(res.getResponse().getContentAsString()).isEqualTo(200);
            List<String> slugs = new java.util.ArrayList<>();
            for (JsonNode item : objectMapper.readTree(res.getResponse().getContentAsString()).path("data")) {
                slugs.add(item.path("content").path("slug").asText());
            }
            return slugs;
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 画像アップロード・お知らせの BLOG_POST チャネル
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("画像アップロードの保存スコープ判定と URL 発行の拒否応答")
    class MediaUpload {

        @Test
        @DisplayName("チームのスコープへのアップロードはスコープ管理者だけ。MEMBER・MANAGE_CONTENT の無い DEPUTY は 403。記事指定なら作者の MEMBER も 403")
        void チームへのアップロード() {
            assertThatCode(() -> mediaAclService.resolveUploadScope(teamAdminId, upload("TEAM", teamId, null)))
                    .doesNotThrowAnyException();
            assertThatCode(() -> mediaAclService.resolveUploadScope(teamDeputyId, upload("TEAM", teamId, null)))
                    .doesNotThrowAnyException();
            assertForbidden(memberId, upload("TEAM", teamId, null));
            assertForbidden(teamDeputyNoContentId, upload("TEAM", teamId, null));
            assertForbidden(supporterId, upload("TEAM", teamId, null));

            BlogPostEntity own = save(Scope.TEAM, memberId, Visibility.MEMBERS_ONLY, PostStatus.DRAFT);
            assertForbidden(memberId, upload("TEAM", teamId, own.getId()));
            assertThat(mediaAclService.resolveUploadScope(teamAdminId, upload("TEAM", teamId, own.getId())))
                    .isEqualTo(new BlogMediaScope(StorageScopeType.TEAM, teamId));
        }

        @Test
        @DisplayName("組織のスコープも同じ。個人スコープは本人なら従来どおり通る")
        void 組織と個人() {
            assertThatCode(() -> mediaAclService.resolveUploadScope(orgDeputyId, upload("ORGANIZATION", orgId, null)))
                    .doesNotThrowAnyException();
            assertForbidden(memberId, upload("ORGANIZATION", orgId, null));
            assertThatCode(() -> mediaAclService.resolveUploadScope(memberId, upload("PERSONAL", memberId, null)))
                    .doesNotThrowAnyException();
        }

        @Test
        @DisplayName("URL 発行は閲覧不可と不存在を同じストレージ 404 にし、閲覧可能な記事への書込拒否は 403")
        void URL発行の拒否応答() throws Exception {
            BlogPostEntity published = save(Scope.TEAM, teamAdminId, Visibility.MEMBERS_ONLY, PostStatus.PUBLISHED);
            BlogPostEntity draft = save(Scope.TEAM, teamAdminId, Visibility.MEMBERS_ONLY, PostStatus.DRAFT);

            MvcResult visible = requestUploadUrl(memberId, published.getId());
            MvcResult hidden = requestUploadUrl(memberId, draft.getId());
            MvcResult missing = requestUploadUrl(memberId, Long.MAX_VALUE);

            assertThat(outcome(visible)).isEqualTo(new Outcome(403, "COMMON_002"));
            assertThat(outcome(hidden)).isEqualTo(new Outcome(404, "STORAGE_005"));
            assertThat(outcome(missing)).isEqualTo(new Outcome(404, "STORAGE_005"));
            assertThat(objectMapper.readTree(hidden.getResponse().getContentAsString()))
                    .isEqualTo(objectMapper.readTree(missing.getResponse().getContentAsString()));
        }

        private MvcResult requestUploadUrl(Long actor, Long postId) throws Exception {
            return performPath(json(post("/api/v1/blog/media/upload-url"), Map.of(
                    "media_type", "IMAGE", "content_type", "image/png", "file_size", 1024,
                    "scope_type", "TEAM", "scope_id", teamId, "blog_post_id", postId)), actor);
        }

        private void assertForbidden(Long actor, BlogMediaUploadUrlRequest request) {
            assertThatThrownBy(() -> mediaAclService.resolveUploadScope(actor, request))
                    .as("actor=" + actor)
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getErrorCode().getCode())
                    .isEqualTo("COMMON_002");
        }
    }

    @Nested
    @DisplayName("お知らせの BLOG_POST チャネル（チーム記事を作るためスコープ管理者だけ）")
    class BroadcastBlogPost {

        @Test
        @DisplayName("MEMBER の BLOG_POST チャネルは 403 で記事もお知らせも作らない。ADMIN は 201")
        void ブログチャネル() throws Exception {
            long before = postCount();
            Outcome denied = outcome(performPath(json(post("/api/v1/teams/{teamId}/broadcast", teamId),
                    broadcastBody()), memberId));
            assertThat(denied).isEqualTo(new Outcome(403, "COMMON_002"));
            assertThat(postCount()).isEqualTo(before);

            Outcome deniedDeputy = outcome(performPath(json(post("/api/v1/teams/{teamId}/broadcast", teamId),
                    broadcastBody()), teamDeputyNoContentId));
            assertThat(deniedDeputy).isEqualTo(new Outcome(403, "COMMON_002"));
            assertThat(postCount()).isEqualTo(before);

            assertThat(outcome(performPath(json(post("/api/v1/teams/{teamId}/broadcast", teamId),
                    broadcastBody()), teamAdminId)).status()).isEqualTo(201);
            assertThat(postCount()).isEqualTo(before + 1);
        }

        private Map<String, Object> broadcastBody() {
            Map<String, Object> content = new LinkedHashMap<>();
            content.put("title", "告知ブログ " + key);
            content.put("body", "告知本文");
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("channel", "BLOG_POST");
            body.put("targetRole", "MEMBERS_AND_ABOVE");
            body.put("priority", "NORMAL");
            body.put("content", content);
            return body;
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 要求
    // ═════════════════════════════════════════════════════════════════════

    private void assertDenied(Op op, BlogPostEntity target, Long viewer, Outcome expected) throws Exception {
        Long revision = revisionOf(target);
        String before = snapshot(target.getId());
        Outcome actual = outcome(perform(op, target.getId(), revision, viewer));
        assertThat(actual).as(op + " viewer=" + viewer).isEqualTo(expected);
        assertThat(snapshot(target.getId())).as(op + " DB 不変 viewer=" + viewer).isEqualTo(before);
    }

    private MvcResult perform(Op op, long postId, Long revisionId, Long viewer) throws Exception {
        MockHttpServletRequestBuilder request = switch (op) {
            case PUT -> json(put(POSTS + "/{id}", postId), updateBody(postId));
            case DELETE -> delete(POSTS + "/{id}", postId);
            case PUBLISH -> json(patch(POSTS + "/{id}/publish", postId), Map.of("status", "PUBLISHED"));
            case AUTO_SAVE -> json(patch(POSTS + "/{id}/auto-save", postId), autoSaveBody(postId));
            case DUPLICATE -> post(POSTS + "/{id}/duplicate", postId);
            case RESTORE -> post(POSTS + "/{id}/revisions/{revisionId}/restore", postId, revisionId);
            case PREVIEW_TOKEN_ISSUE -> post(POSTS + "/{id}/preview-token", postId);
            case PREVIEW_TOKEN_REVOKE -> delete(POSTS + "/{id}/preview-token", postId);
            case EDIT_SOURCE -> get(POSTS + "/{id}/edit-source", postId);
            case PUBLIC_VISIBLE -> json(patch(POSTS + "/{id}/public-visible", postId), Map.of("publicVisible", false));
        };
        return performPath(request, viewer);
    }

    private MvcResult performPath(MockHttpServletRequestBuilder request, Long viewer) throws Exception {
        return mockMvc.perform(request.with(user(viewer.toString()))).andReturn();
    }

    private MvcResult create(String path, Long viewer, String scopeKey, Long scopeId) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        if (scopeKey != null) {
            body.put(scopeKey, String.valueOf(scopeId));
        }
        body.put("title", "直接書込 " + UUID.randomUUID());
        body.put("body", "本文");
        return performPath(json(post(path), body), viewer);
    }

    private Map<String, Object> updateBody(long postId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("title", "書き換え題");
        body.put("body", "書き換え本文");
        body.put("version", versionOf(postId));
        return body;
    }

    private Map<String, Object> autoSaveBody(long postId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("body", "自動保存本文");
        body.put("version", versionOf(postId));
        return body;
    }

    private int versionOf(long postId) {
        em.flush();
        return ((Number) em.createNativeQuery("SELECT version FROM blog_posts WHERE id = :id")
                .setParameter("id", postId).getSingleResult()).intValue();
    }

    private String statusOf(long postId) {
        em.flush();
        em.clear();
        return String.valueOf(em.createNativeQuery("SELECT status FROM blog_posts WHERE id = :id")
                .setParameter("id", postId).getSingleResult());
    }

    private JsonNode bulk(Long viewer, String action, Long... ids) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ids", List.of(ids));
        body.put("action", action);
        MvcResult result = performPath(json(patch(POSTS + "/bulk"), body), viewer);
        Map<String, Object> wrapped = new LinkedHashMap<>();
        wrapped.put("status", result.getResponse().getStatus());
        wrapped.put("body", objectMapper.readTree(result.getResponse().getContentAsString()));
        return objectMapper.valueToTree(wrapped);
    }

    private MockHttpServletRequestBuilder json(MockHttpServletRequestBuilder builder, Map<String, ?> body)
            throws Exception {
        return builder.contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(body));
    }

    private static BlogMediaUploadUrlRequest upload(String scopeType, Long scopeId, Long postId) {
        return new BlogMediaUploadUrlRequest("IMAGE", "image/png", 1024L, scopeType, scopeId, postId);
    }

    // ═════════════════════════════════════════════════════════════════════
    // ヘルパー
    // ═════════════════════════════════════════════════════════════════════

    record Outcome(int status, String code) {
    }

    private Outcome outcome(MvcResult result) throws Exception {
        String body = result.getResponse().getContentAsString();
        String code = null;
        if (!body.isBlank()) {
            JsonNode node = objectMapper.readTree(body).path("error").path("code");
            code = node.isMissingNode() || node.isNull() ? null : node.asText();
        }
        int status = result.getResponse().getStatus();
        return new Outcome(status, status < 400 ? null : code);
    }

    private long postCount() {
        em.flush();
        return ((Number) em.createNativeQuery("SELECT COUNT(*) FROM blog_posts").getSingleResult()).longValue();
    }

    /** 記事と子（リビジョン）・全記事件数を1行にまとめた DB の写し。書込が起きていないことの判定に使う。 */
    private String snapshot(Long postId) {
        em.flush();
        Object row = em.createNativeQuery(
                        "SELECT CONCAT_WS('|', p.title, p.body, p.status, IFNULL(p.deleted_at, '-'), "
                                + "IFNULL(p.preview_token_hash, '-'), IFNULL(p.preview_token_expires_at, '-'), p.version, IFNULL(p.rejection_reason, '-'), "
                                + "(SELECT COUNT(*) FROM blog_post_revisions r WHERE r.blog_post_id = p.id), "
                                + "(SELECT COUNT(*) FROM blog_posts)) "
                                + "FROM blog_posts p WHERE p.id = :id")
                .setParameter("id", postId)
                .getSingleResult();
        return String.valueOf(row);
    }

    private void scopeRole(Long userId, String role, Scope scope) {
        if (scope == Scope.TEAM) {
            MembershipTestHelper.insertUserRole(em, userId, role, teamId, null);
            MembershipTestHelper.insertMembership(em, userId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        } else {
            MembershipTestHelper.insertUserRole(em, userId, role, null, orgId);
            MembershipTestHelper.insertMembership(em, userId, ScopeType.ORGANIZATION, orgId, RoleKind.MEMBER);
        }
    }

    private BlogPostEntity save(Scope scope, Long author, Visibility visibility, PostStatus status) {
        String slug = "dw-" + UUID.randomUUID();
        BlogPostEntity post = BlogPostEntity.builder()
                .teamId(scope == Scope.TEAM ? teamId : null)
                .organizationId(scope == Scope.ORGANIZATION ? orgId : null)
                .authorId(author)
                .title("直接記事 " + slug).slug(slug).body("本文 " + slug)
                .postType(PostType.BLOG).visibility(visibility).status(status)
                .readingTimeMinutes((short) 1)
                .build();
        em.persist(post);
        em.flush();
        return post;
    }

    private BlogPostEntity savePersonal(Long author, PostStatus status) {
        String slug = "dwp-" + UUID.randomUUID();
        BlogPostEntity post = BlogPostEntity.builder()
                .userId(author).authorId(author)
                .title("個人記事 " + slug).slug(slug).body("本文 " + slug)
                .postType(PostType.BLOG).visibility(Visibility.PRIVATE).status(status)
                .readingTimeMinutes((short) 1)
                .build();
        em.persist(post);
        em.flush();
        return post;
    }

    private Long revisionOf(BlogPostEntity post) {
        em.flush();
        int next = ((Number) em.createNativeQuery(
                        "SELECT COALESCE(MAX(revision_number), 0) + 1 FROM blog_post_revisions WHERE blog_post_id = :id")
                .setParameter("id", post.getId())
                .getSingleResult()).intValue();
        BlogPostRevisionEntity revision = BlogPostRevisionEntity.builder()
                .blogPostId(post.getId()).revisionNumber(next)
                .title("旧題 " + post.getSlug()).body("旧本文").editorId(post.getAuthorId())
                .build();
        em.persist(revision);
        em.flush();
        return revision.getId();
    }

    private Long saveUser(String role) {
        UserEntity entity = UserEntity.builder().email("blog-dw-" + role + "-" + key + "@example.com")
                .lastName("試練").firstName(role).displayName("直接書込 " + role).isSearchable(true)
                .locale("ja").timezone("Asia/Tokyo").status(UserEntity.UserStatus.ACTIVE).build();
        em.persist(entity);
        return entity.getId();
    }
}
