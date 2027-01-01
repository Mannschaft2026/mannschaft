package com.mannschaft.app.cms;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.cms.entity.BlogPostEntity;
import com.mannschaft.app.cms.entity.BlogPostRevisionEntity;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.payment.PaymentItemType;
import com.mannschaft.app.payment.entity.ContentPaymentGateEntity;
import com.mannschaft.app.payment.entity.PaymentItemEntity;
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

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * CMP-261202-1047 非公開状態 UNPUBLISHED の HTTP 契約（試練）。
 *
 * <p>「一度公開した記事を作者か管理者が公開面から下げた状態」を下書き（DRAFT）と分け、スコープの
 * ADMIN/DEPUTY_ADMIN が一覧で扱えるようにする。実 Security フィルタ（addFilters=true）・実 F00 Resolver・
 * 実 PaymentGateService・実 MySQL を通す。ロールは {@link MembershipTestHelper} 経由で付与する
 * （roles へ直接書かない）。</p>
 *
 * <p>対応する受け入れ条件: AC-1・AC-2・AC-3・AC-5（version）・AC-8・AC-9・AC-10〜AC-14・AC-15（詳細）・
 * AC-17（発行済みトークンの消去）・AC-19（AC-18 の共有の 409 は旧共有 API とともに CMP-261216-1649 で撤去）。公開面（AC-4・AC-15・AC-16）は
 * {@code BlogPostUnpublishedPublicSurfaceIT}、遷移規則の単体は {@code BlogPostUnpublishedTransitionTest}。</p>
 */
@AutoConfigureMockMvc
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261202-1047 UNPUBLISHED の HTTP 契約（試練）")
class BlogPostUnpublishedStatusIT extends AbstractMySqlIntegrationTest {

    private static final String UNPUBLISHED = "UNPUBLISHED";
    private static final String LIST = "/api/v1/blog/posts";
    private static final String DETAIL = "/api/v1/blog/posts/{slug}";
    private static final String PUBLISH = "/api/v1/blog/posts/{id}/publish";
    private static final LocalDateTime ORIGINAL_PUBLISHED_AT = LocalDateTime.of(2026, 11, 1, 9, 30, 0);
    private static final Instant FIRST_PUBLISHED_AT = Instant.parse("2026-11-01T00:30:00Z");

    enum Scope { TEAM, ORGANIZATION }

    /** 書込マトリクスの閲覧者。 */
    enum Viewer { AUTHOR, ADMIN, DEPUTY, MEMBER, FOREIGN_ADMIN, SYSTEM_ADMIN, ANONYMOUS }

    /** 書込マトリクスの操作。 */
    enum Op { PUBLISH, PUT, AUTO_SAVE, EDIT_SOURCE }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @PersistenceContext
    private EntityManager em;

    private String key;
    private Long teamId;
    private Long orgId;
    private Long otherTeamId;
    private Long otherOrgId;
    private Long authorId;
    private Long memberId;
    private Long supporterId;
    private Long teamAdminId;
    private Long teamDeputyId;
    private Long orgAdminId;
    private Long orgDeputyId;
    private Long foreignAdminId;
    private Long sysAdminId;

    @Autowired private PlatformTransactionManager transactionManager;

    private void createCommittedScopes() {
        key = UUID.randomUUID().toString().substring(0, 8);
        var transaction = new TransactionTemplate(transactionManager);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        transaction.executeWithoutResult(status -> {
            teamId = TeamOrgFixtureHelper.insertTeam(em, "非公開のチーム", "blog-unpub-team-" + key);
            orgId = TeamOrgFixtureHelper.insertOrganization(em, "非公開の組織", "blog-unpub-org-" + key);
            otherTeamId = TeamOrgFixtureHelper.insertTeam(em, "他テナントのチーム", "blog-unpub-other-team-" + key);
            otherOrgId = TeamOrgFixtureHelper.insertOrganization(em, "他テナントの組織", "blog-unpub-other-org-" + key);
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
            deleteParent("ORGANIZATION", "organizations", otherOrgId);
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

        authorId = saveUser("author");
        memberId = saveUser("member");
        supporterId = saveUser("supporter");
        teamAdminId = saveUser("team-admin");
        teamDeputyId = saveUser("team-deputy");
        orgAdminId = saveUser("org-admin");
        orgDeputyId = saveUser("org-deputy");
        foreignAdminId = saveUser("foreign-admin");
        sysAdminId = saveUser("sysadmin");

        for (Long user : List.of(authorId, memberId)) {
            MembershipTestHelper.insertMembership(em, user, ScopeType.TEAM, teamId, RoleKind.MEMBER);
            MembershipTestHelper.insertMembership(em, user, ScopeType.ORGANIZATION, orgId, RoleKind.MEMBER);
        }
        MembershipTestHelper.insertMembership(em, supporterId, ScopeType.TEAM, teamId, RoleKind.SUPPORTER);
        MembershipTestHelper.insertMembership(em, supporterId, ScopeType.ORGANIZATION, orgId, RoleKind.SUPPORTER);

        MembershipTestHelper.insertUserRole(em, teamAdminId, "ADMIN", teamId, null);
        MembershipTestHelper.insertMembership(em, teamAdminId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, teamDeputyId, "DEPUTY_ADMIN", teamId, null);
        MembershipTestHelper.insertMembership(em, teamDeputyId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        // CMP-261207-0832: DEPUTY_ADMIN が記事を書けるのは MANAGE_CONTENT を持つときだけ
        MembershipTestHelper.grantTeamDeputyPermission(em, teamDeputyId, teamId, "MANAGE_CONTENT");
        MembershipTestHelper.insertUserRole(em, orgAdminId, "ADMIN", null, orgId);
        MembershipTestHelper.insertMembership(em, orgAdminId, ScopeType.ORGANIZATION, orgId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, orgDeputyId, "DEPUTY_ADMIN", null, orgId);
        MembershipTestHelper.insertMembership(em, orgDeputyId, ScopeType.ORGANIZATION, orgId, RoleKind.MEMBER);
        MembershipTestHelper.grantOrganizationDeputyPermission(em, orgDeputyId, orgId, "MANAGE_CONTENT");

        MembershipTestHelper.insertUserRole(em, foreignAdminId, "ADMIN", otherTeamId, null);
        MembershipTestHelper.insertMembership(em, foreignAdminId, ScopeType.TEAM, otherTeamId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, foreignAdminId, "ADMIN", null, otherOrgId);
        MembershipTestHelper.insertMembership(em, foreignAdminId, ScopeType.ORGANIZATION, otherOrgId, RoleKind.MEMBER);
        // SYSTEM_ADMIN だけを持つ人（スコープの user_roles は無い）
        MembershipTestHelper.insertUserRole(em, sysAdminId, "SYSTEM_ADMIN", null, null);
        em.flush();
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-1・AC-2・AC-3・AC-5: 非公開化と再公開
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("非公開化・再公開（PATCH publish）")
    class Transition {

        @ParameterizedTest(name = "{0}")
        @EnumSource(Scope.class)
        @DisplayName("AC-1: スコープの ADMIN が PUBLISHED を UNPUBLISHED にすると 200。公開日時・初回公開日時は不変、version +1、応答の audit.version も加算後（CMP-261207-0832 で作者から変更）")
        void ac1_スコープ管理者は公開記事を非公開にできる(Scope scope) throws Exception {
            BlogPostEntity post = newPost(scope, PostStatus.PUBLISHED);
            int before = versionOf(post.getId());

            MvcResult res = changeStatus(scope == Scope.TEAM ? teamAdminId : orgAdminId, post.getId(), UNPUBLISHED);

            assertThat(res.getResponse().getStatus()).as(body(res)).isEqualTo(200);
            JsonNode data = json(res).path("data");
            assertThat(data.path("meta").path("status").asText()).isEqualTo(UNPUBLISHED);
            assertThat(data.path("audit").path("version").asInt()).isEqualTo(before + 1);
            Map<String, Object> row = row(post.getId());
            assertThat(row.get("status")).isEqualTo(UNPUBLISHED);
            assertThat(row.get("published_at")).isEqualTo(ORIGINAL_PUBLISHED_AT);
            assertThat(row.get("first_published_at")).isNotNull();
            assertThat(em.find(BlogPostEntity.class, post.getId()).getFirstPublishedAt()).isEqualTo(FIRST_PUBLISHED_AT);
            assertThat(versionOf(post.getId())).isEqualTo(before + 1);
        }

        @ParameterizedTest(name = "{0}")
        @EnumSource(Scope.class)
        @DisplayName("CMP-261207-0832: 作者でも MEMBER は自分の PUBLISHED を UNPUBLISHED にできない（403 COMMON_002）。行は変わらない")
        void 作者のMEMBERは非公開にできない(Scope scope) throws Exception {
            BlogPostEntity post = newPost(scope, PostStatus.PUBLISHED);
            int before = versionOf(post.getId());

            MvcResult res = changeStatus(authorId, post.getId(), UNPUBLISHED);

            assertThat(outcome(res)).as(body(res)).isEqualTo("403 COMMON_002");
            assertThat(row(post.getId()).get("status")).isEqualTo("PUBLISHED");
            assertThat(versionOf(post.getId())).isEqualTo(before);
        }

        @ParameterizedTest(name = "{0} の {1}")
        @MethodSource("com.mannschaft.app.cms.BlogPostUnpublishedStatusIT#managers")
        @DisplayName("AC-2: スコープの ADMIN/DEPUTY_ADMIN は他人の PUBLISHED（チーム記事・組織記事）を UNPUBLISHED にできる")
        void ac2_スコープ管理者は他人の公開記事を非公開にできる(Scope scope, Viewer viewer) throws Exception {
            BlogPostEntity post = newPost(scope, PostStatus.PUBLISHED);

            MvcResult res = changeStatus(idOf(viewer, scope), post.getId(), UNPUBLISHED);

            assertThat(res.getResponse().getStatus()).as(body(res)).isEqualTo(200);
            assertThat(row(post.getId()).get("status")).isEqualTo(UNPUBLISHED);
        }

        @ParameterizedTest(name = "{0} → UNPUBLISHED")
        @EnumSource(value = PostStatus.class, names = {"DRAFT", "PENDING_REVIEW", "PENDING_SELF_REVIEW", "REJECTED", "ARCHIVED"})
        @DisplayName("AC-3: PUBLISHED 以外から UNPUBLISHED へは 409 CMS_008。行は変わらない")
        void ac3_公開中以外からは非公開にできない(PostStatus from) throws Exception {
            BlogPostEntity post = newPost(Scope.TEAM, from);
            int before = versionOf(post.getId());

            MvcResult res = changeStatus(teamAdminId, post.getId(), UNPUBLISHED);

            assertThat(outcome(res)).isEqualTo("409 CMS_008");
            assertThat(row(post.getId()).get("status")).isEqualTo(from.name());
            assertThat(versionOf(post.getId())).isEqualTo(before);
        }

        @ParameterizedTest(name = "UNPUBLISHED → {0}")
        @org.junit.jupiter.params.provider.ValueSource(strings = {UNPUBLISHED, "PENDING_REVIEW", "ARCHIVED", "REJECTED"})
        @DisplayName("AC-3: UNPUBLISHED から UNPUBLISHED・PENDING_REVIEW・ARCHIVED・REJECTED へは 409 CMS_008。行は変わらない")
        void ac3_非公開からは再公開と下書き以外へ遷移できない(String to) throws Exception {
            BlogPostEntity post = newPost(Scope.TEAM, unpublished());
            int before = versionOf(post.getId());

            Map<String, Object> body = new LinkedHashMap<>();
            body.put("status", to);
            body.put("rejectionReason", "理由");
            MvcResult res = perform(patch(PUBLISH, post.getId()).contentType(MediaType.APPLICATION_JSON)
                    .content(objectMapper.writeValueAsString(body)), teamAdminId);

            assertThat(outcome(res)).isEqualTo("409 CMS_008");
            assertThat(row(post.getId()).get("status")).isEqualTo(UNPUBLISHED);
            assertThat(versionOf(post.getId())).isEqualTo(before);
        }

        @Test
        @DisplayName("AC-5: 再公開は 200。PUBLISHED・published_at は元の値・version +1")
        void ac5_再公開は元の公開日時で公開に戻る() throws Exception {
            BlogPostEntity post = newPost(Scope.TEAM, unpublished());
            int before = versionOf(post.getId());

            MvcResult res = changeStatus(teamAdminId, post.getId(), "PUBLISHED");

            assertThat(res.getResponse().getStatus()).as(body(res)).isEqualTo(200);
            assertThat(json(res).path("data").path("audit").path("version").asInt()).isEqualTo(before + 1);
            Map<String, Object> row = row(post.getId());
            assertThat(row.get("status")).isEqualTo("PUBLISHED");
            assertThat(row.get("published_at")).isEqualTo(ORIGINAL_PUBLISHED_AT);
        }

        @Test
        @DisplayName("AC-5: 再公開で publishedAt を指定する（予約再公開）と 400 COMMON_001。行は変わらない")
        void ac5_予約再公開はできない() throws Exception {
            BlogPostEntity post = newPost(Scope.TEAM, unpublished());
            Map<String, Object> body = Map.of("status", "PUBLISHED", "publishedAt", "2099-01-01T00:00:00");

            MvcResult res = perform(patch(PUBLISH, post.getId()).contentType(MediaType.APPLICATION_JSON)
                    .content(objectMapper.writeValueAsString(body)), teamAdminId);

            assertThat(outcome(res)).isEqualTo("400 COMMON_001");
            assertThat(row(post.getId()).get("status")).isEqualTo(UNPUBLISHED);
            assertThat(row(post.getId()).get("published_at")).isEqualTo(ORIGINAL_PUBLISHED_AT);
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-8・AC-9: 書込の門と楽観ロック
    // ═════════════════════════════════════════════════════════════════════

    static Stream<Arguments> managers() {
        return Stream.of(
                Arguments.of(Scope.TEAM, Viewer.ADMIN), Arguments.of(Scope.TEAM, Viewer.DEPUTY),
                Arguments.of(Scope.ORGANIZATION, Viewer.ADMIN), Arguments.of(Scope.ORGANIZATION, Viewer.DEPUTY));
    }

    static Stream<Arguments> writeMatrix() {
        List<Arguments> args = new ArrayList<>();
        for (Scope scope : Scope.values()) {
            for (Op op : Op.values()) {
                // CMP-261207-0832: 作者でも MEMBER は書けない（自分の非公開記事は閲覧できるので 403）
                args.add(Arguments.of(scope, op, Viewer.AUTHOR, "403 COMMON_002"));
                args.add(Arguments.of(scope, op, Viewer.ADMIN, "2xx"));
                args.add(Arguments.of(scope, op, Viewer.DEPUTY, "2xx"));
                args.add(Arguments.of(scope, op, Viewer.MEMBER, "404 CMS_001"));
                args.add(Arguments.of(scope, op, Viewer.FOREIGN_ADMIN, "404 CMS_001"));
                args.add(Arguments.of(scope, op, Viewer.SYSTEM_ADMIN, "404 CMS_001"));
                args.add(Arguments.of(scope, op, Viewer.ANONYMOUS, "401"));
            }
        }
        return args.stream();
    }

    @ParameterizedTest(name = "{0} {1} {2} → {3}")
    @MethodSource("writeMatrix")
    @DisplayName("AC-8: UNPUBLISHED への publish・PUT・auto-save・edit-source は ADMIN・DEPUTY（MANAGE_CONTENT）だけ（作者の MEMBER は 403）。閲覧不可は 404 CMS_001、SYSTEM_ADMIN 単独も非所属と同一の 404（§3.6）、未ログインは 401")
    void ac8_非公開記事の書込の門(Scope scope, Op op, Viewer viewer, String expected) throws Exception {
        BlogPostEntity post = newPost(scope, unpublished());
        int version = versionOf(post.getId());

        MvcResult res = perform(writeRequest(op, post.getId(), version),
                viewer == Viewer.ANONYMOUS ? null : idOf(viewer, scope));

        if ("2xx".equals(expected)) {
            assertThat(res.getResponse().getStatus()).as(body(res)).isEqualTo(200);
        } else {
            assertThat(outcome(res)).as(body(res)).isEqualTo(expected);
            assertThat(res.getResponse().getContentAsString()).doesNotContain(post.getBody());
            assertThat(row(post.getId()).get("status")).isEqualTo(UNPUBLISHED);
            assertThat(versionOf(post.getId())).isEqualTo(version);
        }
        if (viewer == Viewer.SYSTEM_ADMIN) {
            // §3.6: 非所属の SYSTEM_ADMIN は「存在しない」と同一応答。非所属の他テナント ADMIN の応答と完全一致する
            MvcResult outsider = perform(writeRequest(op, post.getId(), version), foreignAdminId);
            assertThat(res.getResponse().getStatus()).isEqualTo(outsider.getResponse().getStatus());
            assertThat(body(res)).isEqualTo(body(outsider));
        }
    }

    private MockHttpServletRequestBuilder writeRequest(Op op, Long postId, int version) throws Exception {
        return switch (op) {
            case PUBLISH -> patch(PUBLISH, postId).contentType(MediaType.APPLICATION_JSON)
                    .content(objectMapper.writeValueAsString(Map.of("status", "PUBLISHED")));
            case PUT -> put(LIST + "/{id}", postId).contentType(MediaType.APPLICATION_JSON)
                    .content(objectMapper.writeValueAsString(
                            Map.of("title", "改題", "body", "改稿", "version", version)));
            case AUTO_SAVE -> patch(LIST + "/{id}/auto-save", postId).contentType(MediaType.APPLICATION_JSON)
                    .content(objectMapper.writeValueAsString(Map.of("body", "自動保存", "version", version)));
            case EDIT_SOURCE -> get(LIST + "/{id}/edit-source", postId);
        };
    }

    @Nested
    @DisplayName("AC-9: 楽観ロック")
    class OptimisticLock {

        @Test
        @DisplayName("UNPUBLISHED への PUT は version 不一致で 409 CMS_009、version 無しで 400")
        void put_versionは必須で不一致は409() throws Exception {
            BlogPostEntity post = newPost(Scope.TEAM, unpublished());
            int version = versionOf(post.getId());

            MvcResult mismatch = perform(put(LIST + "/{id}", post.getId()).contentType(MediaType.APPLICATION_JSON)
                    .content(objectMapper.writeValueAsString(
                            Map.of("title", "改題", "body", "改稿", "version", version + 5))), teamAdminId);
            MvcResult missing = perform(put(LIST + "/{id}", post.getId()).contentType(MediaType.APPLICATION_JSON)
                    .content(objectMapper.writeValueAsString(Map.of("title", "改題", "body", "改稿"))), teamAdminId);

            assertThat(outcome(mismatch)).isEqualTo("409 CMS_009");
            assertThat(missing.getResponse().getStatus()).isEqualTo(400);
            assertThat(row(post.getId()).get("status")).isEqualTo(UNPUBLISHED);
            assertThat(versionOf(post.getId())).isEqualTo(version);
        }

        @Test
        @DisplayName("UNPUBLISHED への auto-save は version 不一致で 409 CMS_009、version 無しで 400。一致すれば非公開のまま保存される")
        void autoSave_versionは必須で不一致は409() throws Exception {
            BlogPostEntity post = newPost(Scope.TEAM, unpublished());
            int version = versionOf(post.getId());

            MvcResult mismatch = perform(patch(LIST + "/{id}/auto-save", post.getId())
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(objectMapper.writeValueAsString(Map.of("body", "自動保存", "version", version + 5))),
                    teamAdminId);
            MvcResult missing = perform(patch(LIST + "/{id}/auto-save", post.getId())
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(objectMapper.writeValueAsString(Map.of("body", "自動保存"))), teamAdminId);
            assertThat(outcome(mismatch)).isEqualTo("409 CMS_009");
            assertThat(missing.getResponse().getStatus()).isEqualTo(400);

            MvcResult ok = perform(patch(LIST + "/{id}/auto-save", post.getId())
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(objectMapper.writeValueAsString(Map.of("body", "自動保存", "version", version))),
                    teamAdminId);
            assertThat(ok.getResponse().getStatus()).as(body(ok)).isEqualTo(200);
            assertThat(row(post.getId()).get("status")).isEqualTo(UNPUBLISHED);
            assertThat(versionOf(post.getId())).isEqualTo(version + 1);
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-10〜AC-14: 一覧
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("一覧")
    class Listing {

        @Test
        @DisplayName("AC-10: チーム一覧に UNPUBLISHED が含まれるのは作者・チームの ADMIN/DEPUTY（SYSTEM_ADMIN 単独は含まれない＝§3.6、AC-11）。meta.total も一致")
        void ac10_チーム一覧に非公開が出る閲覧者() throws Exception {
            String published = newPost(Scope.TEAM, PostStatus.PUBLISHED).getSlug();
            String hidden = newPost(Scope.TEAM, unpublished()).getSlug();
            em.flush();

            for (Long viewer : List.of(authorId, teamAdminId, teamDeputyId)) {
                JsonNode body = okList(viewer, "teamId", teamId.toString());
                assertThat(slugs(body)).as("viewer=%s", viewer).containsExactlyInAnyOrder(published, hidden);
                assertThat(body.path("meta").path("total").asLong()).as("viewer=%s", viewer).isEqualTo(2);
                JsonNode item = bySlug(body, hidden);
                assertThat(item.path("meta").path("status").asText()).isEqualTo(UNPUBLISHED);
                assertThat(item.path("content").path("body").isMissingNode() || item.path("content").path("body").isNull())
                        .as("一覧は本文を返さない").isTrue();
            }
        }

        @Test
        @DisplayName("AC-11: 同チームの一般メンバー・サポーター・他チーム ADMIN・非所属の SYSTEM_ADMIN の一覧には含まれず件数にも入らない。未ログインは 401")
        void ac11_チーム一覧に非公開が出ない閲覧者() throws Exception {
            // 比較の基準に、全員が見られる PUBLIC の公開記事を置く（MEMBERS_ONLY はサポーター・他チームに見えない）
            String published = save(teamId, null, null, Visibility.PUBLIC, PostStatus.PUBLISHED).getSlug();
            newPost(Scope.TEAM, unpublished());
            em.flush();

            for (Long viewer : List.of(memberId, supporterId, foreignAdminId, sysAdminId)) {
                JsonNode body = okList(viewer, "teamId", teamId.toString());
                assertThat(slugs(body)).as("viewer=%s", viewer).containsExactly(published);
                assertThat(body.path("meta").path("total").asLong()).as("viewer=%s", viewer).isEqualTo(1);
            }
            // §3.6: 非所属の SYSTEM_ADMIN の一覧は、非所属の他テナント ADMIN の一覧と完全一致する
            assertThat(okList(sysAdminId, "teamId", teamId.toString()))
                    .isEqualTo(okList(foreignAdminId, "teamId", teamId.toString()));
            MvcResult anonymous = perform(get(LIST).param("teamId", teamId.toString()), null);
            assertThat(anonymous.getResponse().getStatus()).isEqualTo(401);
        }

        @Test
        @DisplayName("AC-12: 組織一覧で組織の ADMIN/DEPUTY には team_id なしの UNPUBLISHED が含まれ、team_id ありは含まれない")
        void ac12_組織一覧は組織記事の非公開だけ出す() throws Exception {
            String published = newPost(Scope.ORGANIZATION, PostStatus.PUBLISHED).getSlug();
            String hidden = newPost(Scope.ORGANIZATION, unpublished()).getSlug();
            String teamOwned = save(teamId, orgId, null, Visibility.MEMBERS_ONLY, unpublished()).getSlug();
            em.flush();

            for (Long viewer : List.of(orgAdminId, orgDeputyId)) {
                JsonNode body = okList(viewer, "organizationId", orgId.toString());
                assertThat(slugs(body)).as("viewer=%s", viewer).containsExactlyInAnyOrder(published, hidden)
                        .doesNotContain(teamOwned);
                assertThat(body.path("meta").path("total").asLong()).as("viewer=%s", viewer).isEqualTo(2);
            }
            for (Long viewer : List.of(memberId, supporterId)) {
                JsonNode body = okList(viewer, "organizationId", orgId.toString());
                assertThat(slugs(body)).as("viewer=%s", viewer).doesNotContain(hidden, teamOwned);
            }
        }

        @Test
        @DisplayName("AC-13: 個人ブログの UNPUBLISHED は作者の /users/me/blog/posts に含まれ、他人の /users/{id}/blog/posts には含まれない")
        void ac13_個人ブログの非公開は作者だけに出る() throws Exception {
            String published = save(null, null, authorId, Visibility.PUBLIC, PostStatus.PUBLISHED).getSlug();
            String hidden = save(null, null, authorId, Visibility.PUBLIC, unpublished()).getSlug();
            em.flush();

            JsonNode mine = json(perform(get("/api/v1/users/me/blog/posts"), authorId));
            assertThat(slugs(mine)).contains(published, hidden);

            for (Long viewer : List.of(memberId, teamAdminId)) {
                MvcResult res = perform(get("/api/v1/users/{userId}/blog/posts", authorId), viewer);
                assertThat(res.getResponse().getStatus()).isEqualTo(200);
                assertThat(slugs(json(res))).as("viewer=%s", viewer).contains(published).doesNotContain(hidden);
            }
        }

        @Test
        @DisplayName("AC-14: 課金ゲート（タイトル非表示）付きの UNPUBLISHED もチーム管理者の一覧から落ちず、FULL で返る")
        void ac14_課金ゲート付きの非公開も管理者一覧に出る() throws Exception {
            BlogPostEntity hidden = newPost(Scope.TEAM, unpublished());
            addGate(hidden.getId(), teamId, true);
            em.flush();

            for (Long viewer : List.of(teamAdminId, teamDeputyId)) {
                JsonNode body = okList(viewer, "teamId", teamId.toString());
                JsonNode item = bySlug(body, hidden.getSlug());
                assertThat(item).as("viewer=%s", viewer).isNotNull();
                assertThat(item.path("accessState").asText()).isEqualTo("FULL");
                JsonNode listBody = item.path("content").path("body");
                assertThat(listBody.isMissingNode() || listBody.isNull()).as("一覧に本文を含めない viewer=%s: %s", viewer, item).isTrue();
                assertThat(body.path("meta").path("total").asLong()).isEqualTo(1);
            }
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-15（詳細）・AC-17・AC-18・AC-19
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-15: UNPUBLISHED の詳細（slug）は作者以外 404 CMS_001（非所属の SYSTEM_ADMIN も非所属と同一応答＝§3.6）")
    void ac15_非公開記事の詳細は作者だけ() throws Exception {
        BlogPostEntity post = newPost(Scope.TEAM, unpublished());
        em.flush();

        for (Long viewer : List.of(memberId, supporterId, teamAdminId, teamDeputyId, foreignAdminId, sysAdminId)) {
            MvcResult res = perform(get(DETAIL, post.getSlug()).param("teamId", teamId.toString()), viewer);
            assertThat(outcome(res)).as("viewer=%s", viewer).isEqualTo("404 CMS_001");
            assertThat(res.getResponse().getContentAsString()).doesNotContain(post.getBody());
        }
        // §3.6: 非所属の SYSTEM_ADMIN は非所属の他テナント ADMIN と完全に同一の応答
        MvcResult sys = perform(get(DETAIL, post.getSlug()).param("teamId", teamId.toString()), sysAdminId);
        MvcResult outsider = perform(get(DETAIL, post.getSlug()).param("teamId", teamId.toString()), foreignAdminId);
        assertThat(sys.getResponse().getStatus()).isEqualTo(outsider.getResponse().getStatus());
        assertThat(body(sys)).isEqualTo(body(outsider));

        MvcResult res = perform(get(DETAIL, post.getSlug()).param("teamId", teamId.toString()), authorId);
        assertThat(res.getResponse().getStatus()).as("viewer=%s", authorId).isEqualTo(200);
    }

    @Test
    @DisplayName("AC-17: 発行済みのプレビュートークンは非公開化で消える")
    void ac17_非公開化でプレビュートークンが消える() throws Exception {
        BlogPostEntity post = newPost(Scope.TEAM, PostStatus.PUBLISHED);
        em.createNativeQuery("UPDATE blog_posts SET preview_token_hash = SHA2(CONCAT('tok-', :k), 256),"
                        + " preview_token_expires_at = :exp WHERE id = :id")
                .setParameter("k", key)
                .setParameter("exp", LocalDateTime.now().plusHours(1))
                .setParameter("id", post.getId()).executeUpdate();
        em.flush();
        em.clear();

        MvcResult res = changeStatus(teamAdminId, post.getId(), UNPUBLISHED);

        assertThat(res.getResponse().getStatus()).as(body(res)).isEqualTo(200);
        Map<String, Object> row = row(post.getId());
        assertThat(row.get("preview_token_hash")).isNull();
        assertThat(row.get("preview_token_expires_at")).isNull();
    }

    @Test
    @DisplayName("AC-19: UNPUBLISHED でリビジョン復元しても UNPUBLISHED のまま（公開日時も保持）で、管理者一覧に残る")
    void ac19_非公開記事の復元は非公開を保つ() throws Exception {
        BlogPostEntity post = newPost(Scope.TEAM, unpublished());
        BlogPostRevisionEntity revision = BlogPostRevisionEntity.builder()
                .blogPostId(post.getId()).revisionNumber(1).title("旧題").body("旧本文").editorId(authorId).build();
        em.persist(revision);
        em.flush();

        MvcResult res = perform(post(LIST + "/{id}/revisions/{revisionId}/restore", post.getId(), revision.getId()),
                teamAdminId);

        assertThat(res.getResponse().getStatus()).as(body(res)).isEqualTo(200);
        Map<String, Object> row = row(post.getId());
        assertThat(row.get("status")).isEqualTo(UNPUBLISHED);
        assertThat(row.get("published_at")).isEqualTo(ORIGINAL_PUBLISHED_AT);
        assertThat(row.get("title")).isEqualTo("旧題");
        assertThat(slugs(okList(teamAdminId, "teamId", teamId.toString()))).contains(post.getSlug());
    }

    @ParameterizedTest(name = "一括 {0}")
    @org.junit.jupiter.params.provider.ValueSource(strings = {"PUBLISH", "ARCHIVE"})
    @DisplayName("一括操作: UNPUBLISHED は PUBLISH・ARCHIVE ともに skip され、行は変わらない")
    void bulk_非公開記事は一括操作でスキップされる(String action) throws Exception {
        BlogPostEntity post = newPost(Scope.TEAM, unpublished());
        int before = versionOf(post.getId());

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ids", List.of(post.getId()));
        body.put("action", action);
        MvcResult res = perform(patch(LIST + "/bulk").contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(body)), teamAdminId);

        assertThat(res.getResponse().getStatus()).as(body(res)).isEqualTo(200);
        JsonNode data = json(res).path("data");
        assertThat(data.path("processedCount").asInt()).isZero();
        assertThat(data.path("skippedIds").get(0).asLong()).isEqualTo(post.getId());
        assertThat(row(post.getId()).get("status")).isEqualTo(UNPUBLISHED);
        assertThat(versionOf(post.getId())).isEqualTo(before);
    }

    @Test
    @DisplayName("AC-19（CMP-261206-2116 で改訂）: PUBLISHED からの復元は PUBLISHED のまま（published_at も保持）。状態ごとの網羅は BlogPostRevisionRestoreKeepStatusIT")
    void ac19_公開記事の復元は公開のまま() throws Exception {
        BlogPostEntity post = newPost(Scope.TEAM, PostStatus.PUBLISHED);
        BlogPostRevisionEntity revision = BlogPostRevisionEntity.builder()
                .blogPostId(post.getId()).revisionNumber(1).title("旧題").body("旧本文").editorId(authorId).build();
        em.persist(revision);
        em.flush();

        MvcResult res = perform(post(LIST + "/{id}/revisions/{revisionId}/restore", post.getId(), revision.getId()),
                teamAdminId);

        assertThat(res.getResponse().getStatus()).as(body(res)).isEqualTo(200);
        Map<String, Object> row = row(post.getId());
        assertThat(row.get("status")).isEqualTo("PUBLISHED");
        assertThat(row.get("published_at")).isEqualTo(ORIGINAL_PUBLISHED_AT);
        assertThat(row.get("title")).isEqualTo("旧題");
    }

    // ═════════════════════════════════════════════════════════════════════
    // ヘルパー
    // ═════════════════════════════════════════════════════════════════════

    /** 試練の時点では列挙子が無いため名前で引く（実装後も同じ値を返す）。 */
    private static PostStatus unpublished() {
        return PostStatus.valueOf(UNPUBLISHED);
    }

    private Long idOf(Viewer viewer, Scope scope) {
        return switch (viewer) {
            case AUTHOR -> authorId;
            case ADMIN -> scope == Scope.TEAM ? teamAdminId : orgAdminId;
            case DEPUTY -> scope == Scope.TEAM ? teamDeputyId : orgDeputyId;
            case MEMBER -> memberId;
            case FOREIGN_ADMIN -> foreignAdminId;
            case SYSTEM_ADMIN -> sysAdminId;
            case ANONYMOUS -> null;
        };
    }

    private MvcResult changeStatus(Long viewer, Long postId, String status) throws Exception {
        return perform(patch(PUBLISH, postId).contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(Map.of("status", status))), viewer);
    }

    private MvcResult perform(MockHttpServletRequestBuilder request, Long viewer) throws Exception {
        MvcResult result = mockMvc.perform(viewer == null ? request : request.with(user(viewer.toString())))
                .andReturn();
        em.flush();
        em.clear();
        return result;
    }

    private JsonNode okList(Long viewer, String param, String value) throws Exception {
        MvcResult res = perform(get(LIST).param(param, value), viewer);
        assertThat(res.getResponse().getStatus()).as(body(res)).isEqualTo(200);
        return json(res);
    }

    private JsonNode json(MvcResult result) throws Exception {
        return objectMapper.readTree(result.getResponse().getContentAsString());
    }

    private static String body(MvcResult result) throws Exception {
        return result.getResponse().getContentAsString();
    }

    private String outcome(MvcResult result) throws Exception {
        int status = result.getResponse().getStatus();
        String content = result.getResponse().getContentAsString();
        if (content.isBlank()) {
            return Integer.toString(status);
        }
        JsonNode code = objectMapper.readTree(content).path("error").path("code");
        return code.isMissingNode() || code.isNull() ? Integer.toString(status) : status + " " + code.asText();
    }

    private static List<String> slugs(JsonNode body) {
        List<String> slugs = new ArrayList<>();
        for (JsonNode item : body.path("data")) {
            slugs.add(item.path("content").path("slug").asText());
        }
        return slugs;
    }

    private static JsonNode bySlug(JsonNode body, String slug) {
        for (JsonNode item : body.path("data")) {
            if (slug.equals(item.path("content").path("slug").asText())) {
                return item;
            }
        }
        return null;
    }

    private Map<String, Object> row(Long postId) {
        Object[] r = (Object[]) em.createNativeQuery(
                        "SELECT status, published_at, first_published_at, preview_token_hash, preview_token_expires_at, title "
                                + "FROM blog_posts WHERE id = :id")
                .setParameter("id", postId).getSingleResult();
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("status", r[0]);
        row.put("published_at", r[1] == null ? null : toLocalDateTime(r[1]));
        row.put("first_published_at", r[2]);
        row.put("preview_token_hash", r[3]);
        row.put("preview_token_expires_at", r[4]);
        row.put("title", r[5]);
        return row;
    }

    private static LocalDateTime toLocalDateTime(Object value) {
        if (value instanceof LocalDateTime ldt) {
            return ldt;
        }
        if (value instanceof java.sql.Timestamp ts) {
            return ts.toLocalDateTime();
        }
        throw new IllegalStateException("published_at の型が想定外: " + value.getClass());
    }

    private int versionOf(Long postId) {
        return ((Number) em.createNativeQuery("SELECT version FROM blog_posts WHERE id = :id")
                .setParameter("id", postId).getSingleResult()).intValue();
    }

    private BlogPostEntity newPost(Scope scope, PostStatus status) {
        return save(scope == Scope.TEAM ? teamId : null, scope == Scope.ORGANIZATION ? orgId : null, null,
                Visibility.MEMBERS_ONLY, status);
    }

    private BlogPostEntity save(Long team, Long org, Long user, Visibility visibility, PostStatus status) {
        String slug = "unpub-" + UUID.randomUUID();
        BlogPostEntity post = BlogPostEntity.builder()
                .teamId(team).organizationId(org).userId(user).authorId(authorId)
                .title("記事 " + slug).slug(slug).body("本文 " + slug)
                .postType(PostType.BLOG).visibility(visibility).status(status)
                .publishedAt(status == PostStatus.DRAFT ? null : ORIGINAL_PUBLISHED_AT)
                .firstPublishedAt(FIRST_PUBLISHED_AT).firstPublishedAuthorUserId(authorId)
                .readingTimeMinutes((short) 1)
                .build();
        em.persist(post);
        em.flush();
        return post;
    }

    private void addGate(Long postId, Long team, boolean titleHidden) {
        PaymentItemEntity item = PaymentItemEntity.builder().teamId(team)
                .name("記事購読 " + postId).type(PaymentItemType.MONTHLY_FEE)
                .amount(BigDecimal.valueOf(100)).build();
        em.persist(item);
        em.persist(ContentPaymentGateEntity.builder().paymentItemId(item.getId()).contentType("POST")
                .contentId(postId).isTitleHidden(titleHidden).createdBy(authorId).build());
    }

    private Long saveUser(String role) {
        UserEntity entity = UserEntity.builder().email("blog-unpub-" + role + "-" + key + "@example.com")
                .lastName("試練").firstName(role).displayName("非公開 " + role).isSearchable(true)
                .locale("ja").timezone("Asia/Tokyo").status(UserEntity.UserStatus.ACTIVE).build();
        em.persist(entity);
        return entity.getId();
    }
}
