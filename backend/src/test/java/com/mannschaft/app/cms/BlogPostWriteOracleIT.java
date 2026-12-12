package com.mannschaft.app.cms;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.cms.entity.BlogPostEntity;
import com.mannschaft.app.cms.entity.BlogPostRevisionEntity;
import com.mannschaft.app.cms.entity.BlogPostShareEntity;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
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
import org.springframework.transaction.annotation.Transactional;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * CMP-261125-2033 ブログ記事の書込系 ID 経路の存在オラクル（試練）。
 *
 * <p>書込系は従来「findById（無ければ 404 CMS_001）→ 書込認可（403）」の順で、閲覧できない記事にも 403 を
 * 返していたため、ID の存在が推測できた。読み取り系の是正（CMP-261124-2156・{@code BlogPostViewAccessGuard}）を
 * 書込系へ広げ、判定を3段（①書込可なら通す → ②書込不可で閲覧不可なら不存在と同一の 404 CMS_001 →
 * ③書込不可で閲覧可なら 403）にする。</p>
 *
 * <p>実 Security フィルタ（{@code @AutoConfigureMockMvc} 既定）・実 F00 Resolver・実 MySQL を通す。
 * 「同一404」は不存在 ID と status・{@code error.code}・{@code error.message} の完全一致で判定する
 * （手本: {@code BlogPostListScopeVisibilityIT#InvisibleIsIndistinguishableFromMissing}）。</p>
 *
 * <p>ロール: 作者 A・同スコープ一般 M・チーム ADMIN TA・組織 ADMIN OA・他スコープ ADMIN XA・他テナント一般 X・
 * SYSTEM_ADMIN SA・未ログイン U。牧場（ranchNative）経路は本クラスが {@code @Transactional} のため通らない。
 * そちらは {@link com.mannschaft.app.cms.service.BlogPostWriteOracleRanchIT} が受け持つ（AC-18）。</p>
 */
@AutoConfigureMockMvc
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261125-2033 ブログ書込系の存在オラクル（試練）")
class BlogPostWriteOracleIT extends AbstractMySqlIntegrationTest {

    private static final String POSTS = "/api/v1/blog/posts";
    private static final String MY_POSTS = "/api/v1/users/me/blog/posts";
    private static final long MISSING_ID = 999_999_999L;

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

    /** A: 作者（チーム・組織の MEMBER）。 */
    private Long authorId;
    /** M: 同チーム・同組織の一般メンバー。 */
    private Long memberId;
    /** TA: チームの ADMIN。 */
    private Long teamAdminId;
    /** OA: 組織の ADMIN。 */
    private Long orgAdminId;
    /** XA: 他チーム・他組織の ADMIN。 */
    private Long foreignAdminId;
    /** X: 他テナントの一般メンバー。 */
    private Long foreignId;
    /** SA: SYSTEM_ADMIN。 */
    private Long sysAdminId;

    /** 経路 E（記事 ID を受ける書込系。チーム・組織スコープ共通の {@code /blog/posts/{id}} 配下）。 */
    enum Op {
        PUT(200), DELETE(204), PUBLISH(200), AUTO_SAVE(200), DUPLICATE(201), RESTORE(200),
        PREVIEW_TOKEN_ISSUE(200), PREVIEW_TOKEN_REVOKE(204);

        final int success;

        Op(int success) {
            this.success = success;
        }
    }

    /** 個人ブログの書込系（{@code /users/me/blog/posts/{id}} 配下）。 */
    enum PersonalOp { PUT, DELETE, PUBLISH, SHARE, REVOKE_SHARE, SELF_REVIEW }

    enum Scope { TEAM, ORGANIZATION }

    @BeforeEach
    void setUp() {
        key = UUID.randomUUID().toString().substring(0, 8);
        teamId = TeamOrgFixtureHelper.insertTeam(em, "書込オラクルのチーム", "blog-wo-team-" + key);
        orgId = TeamOrgFixtureHelper.insertOrganization(em, "書込オラクルの組織", "blog-wo-org-" + key);
        otherTeamId = TeamOrgFixtureHelper.insertTeam(em, "他テナントのチーム", "blog-wo-other-team-" + key);
        otherOrgId = TeamOrgFixtureHelper.insertOrganization(em, "他テナントの組織", "blog-wo-other-org-" + key);

        authorId = saveUser("author");
        memberId = saveUser("member");
        teamAdminId = saveUser("team-admin");
        orgAdminId = saveUser("org-admin");
        foreignAdminId = saveUser("foreign-admin");
        foreignId = saveUser("foreign");
        sysAdminId = saveUser("sysadmin");

        for (Long user : List.of(authorId, memberId)) {
            MembershipTestHelper.insertMembership(em, user, ScopeType.TEAM, teamId, RoleKind.MEMBER);
            MembershipTestHelper.insertMembership(em, user, ScopeType.ORGANIZATION, orgId, RoleKind.MEMBER);
        }
        MembershipTestHelper.insertUserRole(em, teamAdminId, "ADMIN", teamId, null);
        MembershipTestHelper.insertMembership(em, teamAdminId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, orgAdminId, "ADMIN", null, orgId);
        MembershipTestHelper.insertMembership(em, orgAdminId, ScopeType.ORGANIZATION, orgId, RoleKind.MEMBER);

        MembershipTestHelper.insertUserRole(em, foreignAdminId, "ADMIN", otherTeamId, null);
        MembershipTestHelper.insertMembership(em, foreignAdminId, ScopeType.TEAM, otherTeamId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, foreignAdminId, "ADMIN", null, otherOrgId);
        MembershipTestHelper.insertMembership(em, foreignAdminId, ScopeType.ORGANIZATION, otherOrgId, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, foreignId, ScopeType.TEAM, otherTeamId, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, foreignId, ScopeType.ORGANIZATION, otherOrgId, RoleKind.MEMBER);

        MembershipTestHelper.insertUserRole(em, sysAdminId, "SYSTEM_ADMIN", null, null);
        em.flush();
    }

    static Stream<Arguments> scopesAndOps() {
        return Arrays.stream(Scope.values())
                .flatMap(scope -> Arrays.stream(Op.values()).map(op -> Arguments.of(scope, op)));
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-1〜AC-5・AC-12: 閲覧できない記事への E は不存在と同一の 404
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("閲覧できない記事への書込は不存在と同一の 404（AC-1〜AC-5・AC-10・AC-12）")
    class HiddenIsMissing {

        @ParameterizedTest(name = "{0}")
        @EnumSource(Op.class)
        @DisplayName("AC-1: 不存在 ID への E は 404 CMS_001")
        void ac1_不存在IDは404(Op op) throws Exception {
            Outcome missing = outcome(perform(op, MISSING_ID, MISSING_ID, memberId));
            assertThat(missing).isEqualTo(new Outcome(404, "CMS_001"));
        }

        @ParameterizedTest(name = "{0} {1}")
        @MethodSource("com.mannschaft.app.cms.BlogPostWriteOracleIT#scopesAndOps")
        @DisplayName("AC-2/AC-12: 他人の下書きに同スコープ一般メンバーが E → 同一404・DB 不変")
        void ac2_同スコープ一般メンバーと下書き(Scope scope, Op op) throws Exception {
            BlogPostEntity draft = newPost(scope, Visibility.MEMBERS_ONLY, PostStatus.DRAFT);
            assertHiddenAsMissing(op, draft, memberId);
        }

        @ParameterizedTest(name = "{0} {1}")
        @MethodSource("com.mannschaft.app.cms.BlogPostWriteOracleIT#scopesAndOps")
        @DisplayName("AC-3: 他人の下書きに他スコープ ADMIN・他テナント一般が E → 同一404・DB 不変")
        void ac3_他テナントと下書き(Scope scope, Op op) throws Exception {
            BlogPostEntity draft = newPost(scope, Visibility.MEMBERS_ONLY, PostStatus.DRAFT);
            assertHiddenAsMissing(op, draft, foreignAdminId);
            assertHiddenAsMissing(op, draft, foreignId);
        }

        @ParameterizedTest(name = "{0} {1}")
        @MethodSource("com.mannschaft.app.cms.BlogPostWriteOracleIT#scopesAndOps")
        @DisplayName("AC-4: PUBLISHED×MEMBERS_ONLY に他テナント一般・他スコープ ADMIN が E → 同一404・DB 不変")
        void ac4_メンバー限定公開と他テナント(Scope scope, Op op) throws Exception {
            BlogPostEntity published = newPost(scope, Visibility.MEMBERS_ONLY, PostStatus.PUBLISHED);
            assertHiddenAsMissing(op, published, foreignId);
            assertHiddenAsMissing(op, published, foreignAdminId);
        }

        @ParameterizedTest(name = "{0} {1}")
        @MethodSource("com.mannschaft.app.cms.BlogPostWriteOracleIT#scopesAndOps")
        @DisplayName("AC-5: PUBLISHED×PRIVATE に同スコープ一般メンバーが E → 同一404・DB 不変")
        void ac5_非公開と一般メンバー(Scope scope, Op op) throws Exception {
            BlogPostEntity privatePost = newPost(scope, Visibility.PRIVATE, PostStatus.PUBLISHED);
            assertHiddenAsMissing(op, privatePost, memberId);
        }

        /**
         * AC-10 を docs/security/03 §3.6 に合わせて反転: 所属の無い SYSTEM_ADMIN は他人の下書きを閲覧できない
         * （閲覧の素通しは戦役 Z-A PR4 で撤去）。部外者と同じく、書込は不在 ID と同一の 404・DB 不変になる。
         */
        @ParameterizedTest(name = "{0} {1}")
        @MethodSource("com.mannschaft.app.cms.BlogPostWriteOracleIT#scopesAndOps")
        @DisplayName("AC-10（§3.6）: 所属の無い SYSTEM_ADMIN は他人の下書きを閲覧できないため E は同一404・DB 不変")
        void ac10_所属の無いシステム管理者は不在と同一404(Scope scope, Op op) throws Exception {
            BlogPostEntity draft = newPost(scope, Visibility.MEMBERS_ONLY, PostStatus.DRAFT);
            assertHiddenAsMissing(op, draft, sysAdminId);
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-6・AC-7・AC-12: 閲覧できるが書込できない → 従来どおり 403（AC-10 は §3.6 により 404 側へ移した）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("閲覧できるが書込できない記事は従来どおり 403（AC-6・AC-7・AC-12）")
    class VisibleIsForbidden {

        @ParameterizedTest(name = "{0} {1}")
        @MethodSource("com.mannschaft.app.cms.BlogPostWriteOracleIT#scopesAndOps")
        @DisplayName("AC-6/AC-12: PUBLISHED×MEMBERS_ONLY に同スコープ一般メンバーが E → 403 COMMON_002・DB 不変")
        void ac6_メンバー限定公開と一般メンバー(Scope scope, Op op) throws Exception {
            BlogPostEntity published = newPost(scope, Visibility.MEMBERS_ONLY, PostStatus.PUBLISHED);
            assertForbidden(op, published, memberId);
        }

        @ParameterizedTest(name = "{0} {1}")
        @MethodSource("com.mannschaft.app.cms.BlogPostWriteOracleIT#scopesAndOps")
        @DisplayName("AC-7: PUBLISHED×PUBLIC に他スコープ ADMIN・他テナント一般が E → 403 COMMON_002")
        void ac7_全体公開と他テナント(Scope scope, Op op) throws Exception {
            BlogPostEntity published = newPost(scope, Visibility.PUBLIC, PostStatus.PUBLISHED);
            assertForbidden(op, published, foreignAdminId);
            assertForbidden(op, published, foreignId);
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-8・AC-9・AC-11・AC-12: 書込可は閲覧判定に関わらず成功（回帰防止の要）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("書込できる者は閲覧判定に関わらず成功（AC-8・AC-9・AC-11・AC-12）")
    class WritableSucceeds {

        @ParameterizedTest(name = "{0} {1}")
        @MethodSource("com.mannschaft.app.cms.BlogPostWriteOracleIT#scopesAndOps")
        @DisplayName("AC-8/AC-12: 作者の下書き（スコープ管理者は F00 上閲覧不可）にスコープ ADMIN が E → 成功")
        void ac8_スコープ管理者は他人の下書きを編集できる(Scope scope, Op op) throws Exception {
            BlogPostEntity draft = newPost(scope, Visibility.MEMBERS_ONLY, PostStatus.DRAFT);
            Long admin = scope == Scope.TEAM ? teamAdminId : orgAdminId;
            assertThat(outcome(perform(op, draft.getId(), revisionOf(draft), admin)).status())
                    .as(scope + " " + op).isEqualTo(op.success);
        }

        @ParameterizedTest(name = "{0} {1}")
        @MethodSource("com.mannschaft.app.cms.BlogPostWriteOracleIT#scopesAndOps")
        @DisplayName("AC-9（CMP-261207-0832 で改訂）: 作者本人でも MEMBER は E が 403 COMMON_002（自分の下書きは閲覧できる）")
        void ac9_作者本人でもMEMBERは403(Scope scope, Op op) throws Exception {
            BlogPostEntity draft = newPost(scope, Visibility.MEMBERS_ONLY, PostStatus.DRAFT);
            assertThat(outcome(perform(op, draft.getId(), revisionOf(draft), authorId)))
                    .as(scope + " " + op).isEqualTo(new Outcome(403, "COMMON_002"));
        }

        @ParameterizedTest(name = "{0}")
        @EnumSource(Op.class)
        @DisplayName("AC-11: 未ログインは 401")
        void ac11_未ログインは401(Op op) throws Exception {
            BlogPostEntity draft = newPost(Scope.TEAM, Visibility.MEMBERS_ONLY, PostStatus.DRAFT);
            assertThat(outcome(perform(op, draft.getId(), revisionOf(draft), null)).status()).isEqualTo(401);
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-13: 個人ブログ
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("個人ブログの書込（AC-13）")
    class PersonalBlog {

        @ParameterizedTest(name = "{0}")
        @EnumSource(PersonalOp.class)
        @DisplayName("AC-13: 個人の下書きに他人が書込 → 同一404・DB 不変")
        void ac13_個人の下書きは同一404(PersonalOp op) throws Exception {
            BlogPostEntity draft = personalPost(Visibility.PUBLIC, PostStatus.DRAFT);
            Long shareId = shareOf(draft);
            for (Long viewer : List.of(memberId, foreignId)) {
                String before = snapshot(draft.getId());
                Outcome missing = outcome(performPersonal(op, MISSING_ID, shareId, viewer));
                Outcome actual = outcome(performPersonal(op, draft.getId(), shareId, viewer));
                assertSameAsMissing(missing, actual, op + " viewer=" + viewer);
                assertThat(snapshot(draft.getId())).as(op + " DB 不変").isEqualTo(before);
            }
        }

        @ParameterizedTest(name = "{0}")
        @EnumSource(PersonalOp.class)
        @DisplayName("AC-13: 個人の PUBLISHED×PUBLIC に他人が書込 → 403 COMMON_002・DB 不変")
        void ac13_個人の全体公開は403(PersonalOp op) throws Exception {
            BlogPostEntity published = personalPost(Visibility.PUBLIC, PostStatus.PUBLISHED);
            Long shareId = shareOf(published);
            String before = snapshot(published.getId());
            Outcome actual = outcome(performPersonal(op, published.getId(), shareId, foreignId));
            assertThat(actual).as(op.name()).isEqualTo(new Outcome(403, "COMMON_002"));
            assertThat(snapshot(published.getId())).as(op + " DB 不変").isEqualTo(before);
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-14: public-visible
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("public-visible（AC-14）")
    class PublicVisible {

        @Test
        @DisplayName("AC-14（CMP-261207-0832 で改訂）: 他人の下書き → 同一404、MEMBER の公開記事 → 403 PUBLIC_011（作者本人でも）、スコープ管理者 → 200")
        void ac14_公開表示切替() throws Exception {
            BlogPostEntity draft = newPost(Scope.TEAM, Visibility.MEMBERS_ONLY, PostStatus.DRAFT);
            BlogPostEntity published = newPost(Scope.TEAM, Visibility.MEMBERS_ONLY, PostStatus.PUBLISHED);

            Outcome missing = outcome(publicVisible(MISSING_ID, memberId));
            String before = snapshot(draft.getId());
            assertSameAsMissing(missing, outcome(publicVisible(draft.getId(), memberId)), "public-visible draft");
            assertThat(snapshot(draft.getId())).isEqualTo(before);

            String beforePublished = snapshot(published.getId());
            assertThat(outcome(publicVisible(published.getId(), memberId))).isEqualTo(new Outcome(403, "PUBLIC_011"));
            assertThat(outcome(publicVisible(published.getId(), authorId))).isEqualTo(new Outcome(403, "PUBLIC_011"));
            assertThat(snapshot(published.getId())).isEqualTo(beforePublished);
            assertThat(outcome(publicVisible(published.getId(), teamAdminId)).status()).isEqualTo(200);
        }

        @Test
        @DisplayName("AC-14（CMP-261207-0832 で改訂）: public-visible もチーム・組織の記事は書込の門と同じ（スコープ ADMIN は他人の下書き・公開記事とも 200）")
        void ac14_スコープ管理者は切り替えられる() throws Exception {
            BlogPostEntity draft = newPost(Scope.TEAM, Visibility.MEMBERS_ONLY, PostStatus.DRAFT);
            BlogPostEntity published = newPost(Scope.TEAM, Visibility.MEMBERS_ONLY, PostStatus.PUBLISHED);
            BlogPostEntity orgDraft = newPost(Scope.ORGANIZATION, Visibility.MEMBERS_ONLY, PostStatus.DRAFT);
            BlogPostEntity orgPublished = newPost(Scope.ORGANIZATION, Visibility.MEMBERS_ONLY, PostStatus.PUBLISHED);

            assertThat(outcome(publicVisible(draft.getId(), teamAdminId)).status()).isEqualTo(200);
            assertThat(outcome(publicVisible(orgDraft.getId(), orgAdminId)).status()).isEqualTo(200);
            assertThat(outcome(publicVisible(published.getId(), teamAdminId)).status()).isEqualTo(200);
            assertThat(outcome(publicVisible(orgPublished.getId(), orgAdminId)).status()).isEqualTo(200);
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-15・AC-16: restore / revokeShare は記事の門が先
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("restore・revokeShare は記事の門が先に走る（AC-15・AC-16）")
    class ChildResources {

        @Test
        @DisplayName("AC-15: 閲覧不可記事への restore は存在する/しない revisionId とも同一404、書込可で他記事の revisionId は 404 CMS_004")
        void ac15_リビジョン復元() throws Exception {
            BlogPostEntity draft = newPost(Scope.TEAM, Visibility.MEMBERS_ONLY, PostStatus.DRAFT);
            BlogPostEntity other = newPost(Scope.TEAM, Visibility.MEMBERS_ONLY, PostStatus.DRAFT);
            Long revision = revisionOf(draft);
            Long otherRevision = revisionOf(other);

            Outcome missing = outcome(perform(Op.RESTORE, MISSING_ID, MISSING_ID, memberId));
            assertSameAsMissing(missing, outcome(perform(Op.RESTORE, draft.getId(), revision, memberId)),
                    "restore 存在する revisionId");
            assertSameAsMissing(missing, outcome(perform(Op.RESTORE, draft.getId(), MISSING_ID, memberId)),
                    "restore 存在しない revisionId");
            assertSameAsMissing(missing, outcome(perform(Op.RESTORE, draft.getId(), otherRevision, memberId)),
                    "restore 他記事の revisionId");

            // CMP-261207-0832: 作者でも MEMBER は書込不可。自分の下書きは閲覧できるので revisionId に関わらず 403
            assertThat(outcome(perform(Op.RESTORE, draft.getId(), otherRevision, authorId)))
                    .isEqualTo(new Outcome(403, "COMMON_002"));
            assertThat(outcome(perform(Op.RESTORE, draft.getId(), otherRevision, teamAdminId)))
                    .isEqualTo(new Outcome(404, "CMS_004"));
        }

        @Test
        @DisplayName("AC-16: 閲覧不可記事への revokeShare は存在する/しない shareId とも同一404、書込可で他記事の shareId は 404 CMS_019")
        void ac16_共有取消() throws Exception {
            BlogPostEntity draft = personalPost(Visibility.PUBLIC, PostStatus.DRAFT);
            BlogPostEntity other = personalPost(Visibility.PUBLIC, PostStatus.DRAFT);
            Long share = shareOf(draft);
            Long otherShare = shareOf(other);

            Outcome missing = outcome(performPersonal(PersonalOp.REVOKE_SHARE, MISSING_ID, MISSING_ID, foreignId));
            assertSameAsMissing(missing,
                    outcome(performPersonal(PersonalOp.REVOKE_SHARE, draft.getId(), share, foreignId)),
                    "revokeShare 存在する shareId");
            assertSameAsMissing(missing,
                    outcome(performPersonal(PersonalOp.REVOKE_SHARE, draft.getId(), MISSING_ID, foreignId)),
                    "revokeShare 存在しない shareId");
            assertSameAsMissing(missing,
                    outcome(performPersonal(PersonalOp.REVOKE_SHARE, draft.getId(), otherShare, foreignId)),
                    "revokeShare 他記事の shareId");

            assertThat(outcome(performPersonal(PersonalOp.REVOKE_SHARE, draft.getId(), otherShare, authorId)))
                    .isEqualTo(new Outcome(404, "CMS_019"));
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-17: bulk
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("一括操作（AC-17）")
    class Bulk {

        @Test
        @DisplayName("AC-17: 閲覧不可 ID は不存在 ID と同じく skipped（200）、DB 不変")
        void ac17_閲覧不可は不存在と同じくskip() throws Exception {
            BlogPostEntity draft = newPost(Scope.TEAM, Visibility.MEMBERS_ONLY, PostStatus.DRAFT);
            String before = snapshot(draft.getId());

            JsonNode missing = bulk(memberId, "DELETE", MISSING_ID);
            JsonNode hidden = bulk(memberId, "DELETE", draft.getId());

            assertThat(missing.path("status").asInt()).isEqualTo(200);
            assertThat(hidden.path("status").asInt()).isEqualTo(200);
            assertThat(hidden.path("body").path("data").path("processedCount").asInt())
                    .isEqualTo(missing.path("body").path("data").path("processedCount").asInt()).isZero();
            assertThat(hidden.path("body").path("data").path("skippedIds").get(0).asLong()).isEqualTo(draft.getId());
            assertThat(missing.path("body").path("data").path("skippedIds").get(0).asLong()).isEqualTo(MISSING_ID);
            assertThat(snapshot(draft.getId())).isEqualTo(before);

            JsonNode both = bulk(memberId, "DELETE", draft.getId(), MISSING_ID);
            assertThat(both.path("status").asInt()).isEqualTo(200);
            assertThat(both.path("body").path("data").path("skippedIds")).hasSize(2);
        }

        @Test
        @DisplayName("AC-17: 閲覧可・書込不可の ID が混ざれば 403 COMMON_002 で全体中断、DB 不変")
        void ac17_閲覧可で書込不可が混ざれば403() throws Exception {
            BlogPostEntity draft = newPost(Scope.TEAM, Visibility.MEMBERS_ONLY, PostStatus.DRAFT);
            BlogPostEntity visible = newPost(Scope.TEAM, Visibility.MEMBERS_ONLY, PostStatus.PUBLISHED);
            String beforeDraft = snapshot(draft.getId());
            String beforeVisible = snapshot(visible.getId());

            JsonNode result = bulk(memberId, "DELETE", draft.getId(), visible.getId());

            assertThat(result.path("status").asInt()).isEqualTo(403);
            assertThat(result.path("body").path("error").path("code").asText()).isEqualTo("COMMON_002");
            assertThat(snapshot(draft.getId())).isEqualTo(beforeDraft);
            assertThat(snapshot(visible.getId())).isEqualTo(beforeVisible);
        }

        @Test
        @DisplayName("AC-17（回帰）: スコープ ADMIN は閲覧不可の他人の下書きも一括処理できる")
        void ac17_スコープ管理者は一括処理できる() throws Exception {
            BlogPostEntity draft = newPost(Scope.TEAM, Visibility.MEMBERS_ONLY, PostStatus.DRAFT);

            JsonNode result = bulk(teamAdminId, "DELETE", draft.getId());

            assertThat(result.path("status").asInt()).isEqualTo(200);
            assertThat(result.path("body").path("data").path("processedCount").asInt()).isEqualTo(1);
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 推奨2（検分）: スコープが生きていない記事は、記事が公開でも「閲覧不可」＝不存在と同一の 404
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("論理削除されたチーム・組織の記事（読取の詳細経路と揃える）")
    class DeletedScope {

        @ParameterizedTest(name = "{0} {1}")
        @MethodSource("com.mannschaft.app.cms.BlogPostWriteOracleIT#scopesAndOps")
        @DisplayName("論理削除されたスコープの PUBLISHED×PUBLIC 記事に他人が E → 同一404・DB 不変（チーム削除で記事は連鎖削除されない）")
        void 論理削除スコープの公開記事は同一404(Scope scope, Op op) throws Exception {
            BlogPostEntity published = newPost(scope, Visibility.PUBLIC, PostStatus.PUBLISHED);
            softDeleteScope(scope);
            assertHiddenAsMissing(op, published, foreignId);
            assertHiddenAsMissing(op, published, memberId);
        }

        @Test
        @DisplayName("論理削除されたチームの記事でも、一括操作は閲覧不可として不存在 ID と同じく skip")
        void 論理削除チームの一括操作はskip() throws Exception {
            BlogPostEntity published = newPost(Scope.TEAM, Visibility.PUBLIC, PostStatus.PUBLISHED);
            softDeleteScope(Scope.TEAM);

            JsonNode result = bulk(foreignId, "DELETE", published.getId());

            assertThat(result.path("status").asInt()).isEqualTo(200);
            assertThat(result.path("body").path("data").path("processedCount").asInt()).isZero();
            assertThat(result.path("body").path("data").path("skippedIds").get(0).asLong()).isEqualTo(published.getId());
        }

        private void softDeleteScope(Scope scope) {
            em.flush();
            em.createNativeQuery(scope == Scope.TEAM
                            ? "UPDATE teams SET deleted_at = NOW() WHERE id = :id"
                            : "UPDATE organizations SET deleted_at = NOW() WHERE id = :id")
                    .setParameter("id", scope == Scope.TEAM ? teamId : orgId)
                    .executeUpdate();
            em.clear();
            // 記事は残っている（チーム・組織の論理削除で記事は連鎖削除されない＝ ID で到達できる）。
            assertThat(((Number) em.createNativeQuery("SELECT COUNT(*) FROM blog_posts WHERE "
                            + (scope == Scope.TEAM ? "team_id" : "organization_id") + " = :id AND deleted_at IS NULL")
                    .setParameter("id", scope == Scope.TEAM ? teamId : orgId)
                    .getSingleResult()).longValue()).isPositive();
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 共通の判定
    // ═════════════════════════════════════════════════════════════════════

    private void assertHiddenAsMissing(Op op, BlogPostEntity target, Long viewer) throws Exception {
        Long revision = revisionOf(target);
        String before = snapshot(target.getId());
        Outcome missing = outcome(perform(op, MISSING_ID, revision, viewer));
        Outcome actual = outcome(perform(op, target.getId(), revision, viewer));
        assertSameAsMissing(missing, actual, op + " viewer=" + viewer);
        assertThat(actual.body()).doesNotContain(target.getTitle());
        assertThat(snapshot(target.getId())).as(op + " DB 不変 viewer=" + viewer).isEqualTo(before);
    }

    private void assertForbidden(Op op, BlogPostEntity target, Long viewer) throws Exception {
        Long revision = revisionOf(target);
        String before = snapshot(target.getId());
        Outcome actual = outcome(perform(op, target.getId(), revision, viewer));
        assertThat(actual).as(op + " viewer=" + viewer).isEqualTo(new Outcome(403, "COMMON_002"));
        assertThat(snapshot(target.getId())).as(op + " DB 不変 viewer=" + viewer).isEqualTo(before);
    }

    private void assertSameAsMissing(Outcome missing, Outcome actual, String description) throws Exception {
        assertThat(missing).as(description + " (missing)").isEqualTo(new Outcome(404, "CMS_001"));
        String missingMessage = objectMapper.readTree(missing.body()).path("error").path("message").asText();
        assertThat(missingMessage).as(description + " (missing message)").isNotBlank();
        assertThat(actual).as(description).isEqualTo(missing);
        assertThat(objectMapper.readTree(actual.body()).path("error").path("message").asText())
                .as(description + " message").isEqualTo(missingMessage);
    }

    // ═════════════════════════════════════════════════════════════════════
    // 要求
    // ═════════════════════════════════════════════════════════════════════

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
        };
        return mockMvc.perform(viewer == null ? request : request.with(user(viewer.toString()))).andReturn();
    }

    private MvcResult performPersonal(PersonalOp op, long postId, Long shareId, Long viewer) throws Exception {
        MockHttpServletRequestBuilder request = switch (op) {
            case PUT -> json(put(MY_POSTS + "/{id}", postId), updateBody(postId));
            case DELETE -> delete(MY_POSTS + "/{id}", postId);
            case PUBLISH -> json(patch(MY_POSTS + "/{id}/publish", postId), Map.of("status", "PUBLISHED"));
            // 共有先は閲覧者が MEMBER で所属するチーム（共有先の門 CMP-261202-1737 を通し、記事の門の判定を見る）
            case SHARE -> json(post(MY_POSTS + "/{id}/share", postId),
                    Map.of("teamId", viewer.equals(foreignId) || viewer.equals(foreignAdminId) ? otherTeamId : teamId));
            case REVOKE_SHARE -> delete(MY_POSTS + "/{id}/shares/{shareId}", postId, shareId);
            case SELF_REVIEW -> json(patch(MY_POSTS + "/{id}/self-review", postId), Map.of("action", "PUBLISH"));
        };
        return mockMvc.perform(request.with(user(viewer.toString()))).andReturn();
    }

    /** PUT の本文。version は必須（CMP-261202-1739）なので、記事があれば保存済みの値、無ければ 1 を送る。 */
    private Map<String, Object> updateBody(long postId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("title", "乗っ取り題");
        body.put("body", "乗っ取り本文");
        body.put("version", versionOf(postId));
        return body;
    }

    private Map<String, Object> autoSaveBody(long postId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("body", "乗っ取り自動保存");
        body.put("version", versionOf(postId));
        return body;
    }

    private int versionOf(long postId) {
        em.flush();
        List<?> rows = em.createNativeQuery("SELECT version FROM blog_posts WHERE id = :id")
                .setParameter("id", postId).getResultList();
        return rows.isEmpty() ? 1 : ((Number) rows.get(0)).intValue();
    }

    private MvcResult publicVisible(long postId, Long viewer) throws Exception {
        return mockMvc.perform(json(patch(POSTS + "/{id}/public-visible", postId), Map.of("publicVisible", false))
                .with(user(viewer.toString()))).andReturn();
    }

    /** 一括操作を投げ、{@code {status, body}} を返す。 */
    private JsonNode bulk(Long viewer, String action, Long... ids) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ids", List.of(ids));
        body.put("action", action);
        MvcResult result = mockMvc.perform(json(patch(POSTS + "/bulk"), body).with(user(viewer.toString())))
                .andReturn();
        Map<String, Object> wrapped = new LinkedHashMap<>();
        wrapped.put("status", result.getResponse().getStatus());
        wrapped.put("body", objectMapper.readTree(result.getResponse().getContentAsString()));
        return objectMapper.valueToTree(wrapped);
    }

    private MockHttpServletRequestBuilder json(MockHttpServletRequestBuilder builder, Map<String, ?> body)
            throws Exception {
        return builder.contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(body));
    }

    // ═════════════════════════════════════════════════════════════════════
    // ヘルパー
    // ═════════════════════════════════════════════════════════════════════

    record Outcome(int status, String code, String body) {
        Outcome(int status, String code) {
            this(status, code, null);
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof Outcome other && status == other.status
                    && java.util.Objects.equals(code, other.code);
        }

        @Override
        public int hashCode() {
            return java.util.Objects.hash(status, code);
        }

        @Override
        public String toString() {
            return status + " " + code;
        }
    }

    private Outcome outcome(MvcResult result) throws Exception {
        String body = result.getResponse().getContentAsString();
        String code = null;
        if (!body.isBlank()) {
            JsonNode node = objectMapper.readTree(body).path("error").path("code");
            code = node.isMissingNode() || node.isNull() ? null : node.asText();
        }
        return new Outcome(result.getResponse().getStatus(), code, body);
    }

    /** 記事・その子（リビジョン・共有）・全記事件数を1行にまとめた DB の写し。書込が起きていないことの判定に使う。 */
    private String snapshot(Long postId) {
        em.flush();
        Object row = em.createNativeQuery(
                        "SELECT CONCAT_WS('|', p.title, p.body, p.status, IFNULL(p.deleted_at, '-'), "
                                + "IFNULL(p.preview_token_hash, '-'), p.public_visible, "
                                + "(SELECT COUNT(*) FROM blog_post_revisions r WHERE r.blog_post_id = p.id), "
                                + "(SELECT COUNT(*) FROM blog_post_shares s WHERE s.blog_post_id = p.id), "
                                + "(SELECT COUNT(*) FROM blog_posts)) "
                                + "FROM blog_posts p WHERE p.id = :id")
                .setParameter("id", postId)
                .getSingleResult();
        return String.valueOf(row);
    }

    private BlogPostEntity newPost(Scope scope, Visibility visibility, PostStatus status) {
        return save(scope == Scope.TEAM ? teamId : null, scope == Scope.ORGANIZATION ? orgId : null, null,
                visibility, status);
    }

    private BlogPostEntity personalPost(Visibility visibility, PostStatus status) {
        return save(null, null, authorId, visibility, status);
    }

    private BlogPostEntity save(Long team, Long org, Long user, Visibility visibility, PostStatus status) {
        String slug = "wo-" + UUID.randomUUID();
        BlogPostEntity post = BlogPostEntity.builder()
                .teamId(team).organizationId(org).userId(user).authorId(authorId)
                .title("秘匿記事 " + slug).slug(slug).body("秘匿本文 " + slug)
                .postType(PostType.BLOG).visibility(visibility).status(status)
                .readingTimeMinutes((short) 1)
                .build();
        em.persist(post);
        em.flush();
        return post;
    }

    /** 同じ記事に繰り返し呼ばれる（操作ごと）ので、(blog_post_id, revision_number) の一意制約に合わせて最大番号+1 で積む。 */
    private Long revisionOf(BlogPostEntity post) {
        em.flush();
        int next = ((Number) em.createNativeQuery(
                        "SELECT COALESCE(MAX(revision_number), 0) + 1 FROM blog_post_revisions WHERE blog_post_id = :id")
                .setParameter("id", post.getId())
                .getSingleResult()).intValue();
        BlogPostRevisionEntity revision = BlogPostRevisionEntity.builder()
                .blogPostId(post.getId()).revisionNumber(next)
                .title("旧題 " + post.getSlug()).body("旧本文").editorId(authorId)
                .build();
        em.persist(revision);
        em.flush();
        return revision.getId();
    }

    private Long shareOf(BlogPostEntity post) {
        BlogPostShareEntity share = BlogPostShareEntity.builder()
                .blogPostId(post.getId()).teamId(teamId).sharedBy(authorId)
                .build();
        em.persist(share);
        em.flush();
        return share.getId();
    }

    private Long saveUser(String role) {
        UserEntity entity = UserEntity.builder().email("blog-wo-" + role + "-" + key + "@example.com")
                .lastName("試練").firstName(role).displayName("書込オラクル " + role).isSearchable(true)
                .locale("ja").timezone("Asia/Tokyo").status(UserEntity.UserStatus.ACTIVE).build();
        em.persist(entity);
        return entity.getId();
    }
}
