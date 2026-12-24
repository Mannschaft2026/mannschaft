package com.mannschaft.app.timeline;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.ErrorCode;
import com.mannschaft.app.effortrecord.EffortErrorCode;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.organization.entity.OrganizationEntity;
import com.mannschaft.app.organization.repository.OrganizationRepository;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.timeline.controller.TimelinePostController;
import com.mannschaft.app.timeline.controller.TimelineReactionController;
import com.mannschaft.app.timeline.dto.CreatePostRequest;
import com.mannschaft.app.timeline.dto.PostResponse;
import com.mannschaft.app.timeline.dto.UpdatePostRequest;
import com.mannschaft.app.timeline.entity.TimelineEffortSourceEntity;
import com.mannschaft.app.timeline.entity.TimelinePostEntity;
import com.mannschaft.app.timeline.repository.TimelinePostReactionRepository;
import com.mannschaft.app.timeline.repository.TimelinePostRepository;
import com.mannschaft.app.timeline.service.TimelinePostService;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * CMP-261216-0922 / 0924 / T12: タイムラインの新規投稿・返信・編集・削除・ピン留め・リアクションの認可契約（試練）。
 *
 * <p>正本: 陣立て書 {@code 2026-12-22-authz-p1-gungi.md}（改訂1・改訂2）と、期待値表
 * {@code docs/features/F04.1_timeline.md}「タイムライン投稿の管理操作の期待値表」。
 * マスター裁定 D1（メンバーなら自由に投稿できる）・D2（委譲権限は MANAGE_POSTS）・
 * D3（見えない投稿は不在と同じ 404。本人の削除と管理者の HIDDEN 削除は残す）・D5（本人は権限なしで編集可）。</p>
 *
 * <p>本 IT はテストのトランザクション内で完結させるため、新規投稿は解決済み ID 版ではなく
 * {@link TimelinePostService#createPost(CreatePostRequest, Long)}（同じ判定を通る自己呼出し）で呼ぶ。
 * Controller の牧場ネイティブ経路（コミット済みの別トランザクション）は
 * {@code TimelineRanchNativeCreateAuthzIT} が固定する。</p>
 */
@DisplayName("timeline 投稿管理・新規投稿・リアクションの認可契約（CMP-261216-0922/0924）")
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class TimelinePostManagementAuthzContractIT extends AbstractMySqlIntegrationTest {

    private static final String MANAGE_POSTS = "MANAGE_POSTS";

    @Autowired private TimelinePostController postController;
    @Autowired private TimelineReactionController reactionController;
    @Autowired private TimelinePostService postService;
    @Autowired private TimelinePostRepository postRepository;
    @Autowired private TimelinePostReactionRepository reactionRepository;
    @Autowired private OrganizationRepository organizationRepository;
    @PersistenceContext private EntityManager em;

    // --- 主体（高位 ID。他の IT と衝突しない帯） ---
    private static final Long OWNER = 94_401L;          // TEAM_A の MEMBER（投稿者）
    private static final Long LEFT_OWNER = 94_402L;     // TEAM_A を脱退した投稿者
    private static final Long ADMIN = 94_403L;
    private static final Long DEPUTY_WITH = 94_404L;    // MANAGE_POSTS あり
    private static final Long DEPUTY_WITHOUT = 94_405L; // MANAGE_POSTS なし
    private static final Long OTHER_MEMBER = 94_406L;
    private static final Long SUPPORTER = 94_407L;
    private static final Long GUEST = 94_408L;
    private static final Long CROSS_ADMIN = 94_409L;    // TEAM_B の ADMIN
    private static final Long SYSTEM_ADMIN = 94_410L;
    private static final Long OUTSIDER = 94_411L;
    /** TEAM_A を脱退したが user_roles の ADMIN だけが残った元管理者（ロールだけ残った元管理者）。 */
    private static final Long ROLE_ONLY_EX_ADMIN = 94_412L;

    private static final Long TEAM_A = 72_401L;
    private static final Long TEAM_B = 72_402L;

    @BeforeEach
    void setUp() {
        for (Long id : List.of(OWNER, LEFT_OWNER, ADMIN, DEPUTY_WITH, DEPUTY_WITHOUT, OTHER_MEMBER,
                SUPPORTER, GUEST, CROSS_ADMIN, SYSTEM_ADMIN, OUTSIDER, ROLE_ONLY_EX_ADMIN)) {
            MembershipTestHelper.insertActiveUser(em, id);
        }
        member(OWNER, ScopeType.TEAM, TEAM_A, RoleKind.MEMBER);
        member(LEFT_OWNER, ScopeType.TEAM, TEAM_A, RoleKind.MEMBER);
        leave(LEFT_OWNER, ScopeType.TEAM, TEAM_A);
        member(ADMIN, ScopeType.TEAM, TEAM_A, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, ADMIN, "ADMIN", TEAM_A, null);
        member(DEPUTY_WITH, ScopeType.TEAM, TEAM_A, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, DEPUTY_WITH, "DEPUTY_ADMIN", TEAM_A, null);
        MembershipTestHelper.grantTeamDeputyPermission(em, DEPUTY_WITH, TEAM_A, MANAGE_POSTS);
        member(DEPUTY_WITHOUT, ScopeType.TEAM, TEAM_A, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, DEPUTY_WITHOUT, "DEPUTY_ADMIN", TEAM_A, null);
        member(OTHER_MEMBER, ScopeType.TEAM, TEAM_A, RoleKind.MEMBER);
        member(SUPPORTER, ScopeType.TEAM, TEAM_A, RoleKind.SUPPORTER);
        MembershipTestHelper.insertUserRole(em, GUEST, "GUEST", TEAM_A, null);
        member(CROSS_ADMIN, ScopeType.TEAM, TEAM_B, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, CROSS_ADMIN, "ADMIN", TEAM_B, null);
        MembershipTestHelper.insertUserRole(em, SYSTEM_ADMIN, "SYSTEM_ADMIN", null, null);
        member(ROLE_ONLY_EX_ADMIN, ScopeType.TEAM, TEAM_A, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, ROLE_ONLY_EX_ADMIN, "ADMIN", TEAM_A, null);
        leave(ROLE_ONLY_EX_ADMIN, ScopeType.TEAM, TEAM_A);
        em.flush();
    }

    // ═════════════════════════════════════════════════════════════════════
    // 共通ヘルパー
    // ═════════════════════════════════════════════════════════════════════

    private void member(Long userId, ScopeType scopeType, Long scopeId, RoleKind kind) {
        MembershipTestHelper.insertMembership(em, userId, scopeType, scopeId, kind);
    }

    private void leave(Long userId, ScopeType scopeType, Long scopeId) {
        em.createNativeQuery("UPDATE memberships SET left_at = NOW() WHERE user_id = :u AND scope_type = :t AND scope_id = :s")
                .setParameter("u", userId).setParameter("t", scopeType.name()).setParameter("s", scopeId)
                .executeUpdate();
    }

    private void as(Long userId) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(userId.toString(), null, List.of()));
    }

    private TimelinePostEntity post(PostScopeType scopeType, Long scopeId, Long author, PostStatus status) {
        TimelinePostEntity saved = postRepository.save(TimelinePostEntity.builder()
                .scopeType(scopeType)
                .scopeId(scopeId)
                .userId(author)
                .postedAsType(PostedAsType.USER)
                .content("契約投稿-" + status)
                .status(status)
                .scheduledAt(status == PostStatus.SCHEDULED ? LocalDateTime.now().plusDays(1) : null)
                .build());
        em.flush();
        return saved;
    }

    private Long teamPost(Long author, PostStatus status) {
        return post(PostScopeType.TEAM, TEAM_A, author, status).getId();
    }

    private Long deletedTeamPost(Long author) {
        TimelinePostEntity entity = post(PostScopeType.TEAM, TEAM_A, author, PostStatus.PUBLISHED);
        entity.softDelete();
        postRepository.save(entity);
        em.flush();
        em.clear();
        return entity.getId();
    }

    private Long effortTeamPost(Long author) {
        Long id = teamPost(author, PostStatus.PUBLISHED);
        em.persist(TimelineEffortSourceEntity.builder()
                .teamId(TEAM_A)
                .timelinePostId(id)
                .shareUuid(UUID.randomUUID())
                .grantMembershipId(1L)
                .shareVersion(1L)
                .contentRevision(1L)
                .build());
        em.flush();
        return id;
    }

    private Long absentPostId() {
        return 987_654_321L;
    }

    private BusinessException fail(ThrowingCallable call) {
        Throwable thrown = catchThrowable(call);
        assertThat(thrown).as("拒否されるはず").isInstanceOf(BusinessException.class);
        return (BusinessException) thrown;
    }

    /** 不在の投稿への同じ操作と、エラーコード・文言・ステータス上書き・項目エラーまで一致すること。 */
    private void assertSameAsAbsent(Op op, Long userId, Long postId) {
        as(userId);
        BusinessException actual = fail(() -> op.run(this, postId));
        BusinessException absent = fail(() -> op.run(this, absentPostId()));
        assertThat(actual.getErrorCode()).isEqualTo(TimelineErrorCode.POST_NOT_FOUND);
        assertThat(actual.getErrorCode()).isEqualTo(absent.getErrorCode());
        assertThat(actual.getMessage()).isEqualTo(absent.getMessage());
        assertThat(actual.getHttpStatusOverride()).isEqualTo(absent.getHttpStatusOverride());
        assertThat(actual.getFieldErrors()).isEqualTo(absent.getFieldErrors());
    }

    private void assertDenied(Op op, Long userId, Long postId, ErrorCode expected) {
        as(userId);
        assertThat(fail(() -> op.run(this, postId)).getErrorCode()).isEqualTo(expected);
    }

    private void assertAllowed(Op op, Long userId, Long postId) {
        as(userId);
        HttpStatus status = op.run(this, postId);
        assertThat(status).isEqualTo(op.success);
    }

    private TimelinePostEntity reload(Long id) {
        em.flush();
        em.clear();
        return postRepository.findById(id).orElse(null);
    }

    /** 管理操作。HTTP の成功ステータスを返す。 */
    enum Op {
        EDIT(HttpStatus.OK), DELETE(HttpStatus.NO_CONTENT), PIN(HttpStatus.OK);

        final HttpStatus success;

        Op(HttpStatus success) {
            this.success = success;
        }

        HttpStatus run(TimelinePostManagementAuthzContractIT it, Long postId) {
            return switch (this) {
                case EDIT -> (HttpStatus) it.postController.updatePost(postId, new UpdatePostRequest("編集後")).getStatusCode();
                case DELETE -> (HttpStatus) it.postController.deletePost(postId).getStatusCode();
                case PIN -> (HttpStatus) it.postController.togglePin(postId, true).getStatusCode();
            };
        }
    }

    private long count(String sql) {
        return ((Number) em.createNativeQuery(sql).getSingleResult()).longValue();
    }

    private CreatePostRequest newPost(String scopeType, Long scopeId) {
        return new CreatePostRequest("新規投稿", scopeType, scopeId, "USER", null, null, null, null, null, null);
    }

    private CreatePostRequest reply(Long parentId, String declaredScopeType, Long declaredScopeId) {
        return new CreatePostRequest("返信", declaredScopeType, declaredScopeId, "USER", null, parentId,
                null, null, null, null);
    }

    private CreatePostRequest deliveryPost(Long orgId, PostDeliveryScope deliveryScope) {
        return new CreatePostRequest("配信範囲つき", "ORGANIZATION", String.valueOf(orgId), "USER",
                null, null, null, null, null, null, null, null, deliveryScope);
    }

    private int orgSeq = 0;

    private Long org(Long parentId) {
        return organizationRepository.save(OrganizationEntity.builder()
                .slug("tl0922o" + (orgSeq++) + "-" + (System.nanoTime() % 1_000_000L))
                .name("認可契約組織")
                .orgType(OrganizationEntity.OrgType.ASSOCIATION)
                .parentOrganizationId(parentId)
                .visibility(OrganizationEntity.Visibility.PUBLIC)
                .hierarchyVisibility(OrganizationEntity.HierarchyVisibility.FULL)
                .supporterEnabled(false)
                .build()).getId();
    }

    private Long orgPost(Long orgId, Long author, PostDeliveryScope deliveryScope) {
        TimelinePostEntity saved = postRepository.save(TimelinePostEntity.builder()
                .scopeType(PostScopeType.ORGANIZATION)
                .scopeId(orgId)
                .userId(author)
                .postedAsType(PostedAsType.USER)
                .content("組織投稿")
                .status(PostStatus.PUBLISHED)
                .deliveryScope(deliveryScope)
                .build());
        em.flush();
        return saved.getId();
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-1 / AC-2 / AC-5 / AC-27: 新規投稿
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("AC-1/2/5/27 新規投稿")
    class CreatePost {

        @Test
        @DisplayName("AC-1 TEAM: MANAGE_POSTS を持たない MEMBER・ADMIN・DEPUTY は 201 で投稿できる")
        void ac1_team_member_admin_deputy_canPost() {
            for (Long user : List.of(OTHER_MEMBER, ADMIN, DEPUTY_WITHOUT, DEPUTY_WITH)) {
                as(user);
                PostResponse created = postService.createPost(newPost("TEAM", TEAM_A), user);
                assertThat(postRepository.findById(created.getId())).isPresent();
            }
        }

        @Test
        @DisplayName("AC-1/27 ORG: MANAGE_POSTS を持たない MEMBER は DIRECT の新規投稿ができる")
        void ac1_org_member_canPostDirect() {
            Long orgId = org(null);
            member(OTHER_MEMBER, ScopeType.ORGANIZATION, orgId, RoleKind.MEMBER);
            em.flush();
            as(OTHER_MEMBER);
            PostResponse created = postService.createPost(deliveryPost(orgId, PostDeliveryScope.DIRECT), OTHER_MEMBER);
            assertThat(postRepository.findById(created.getId())).isPresent();
        }

        @Test
        @DisplayName("AC-27 ORG: MEMBER の CHILDREN・DESCENDANTS の新規指定は 403 COMMON_002")
        void ac27_org_member_cannotDeliverToChildren() {
            Long orgId = org(null);
            member(OTHER_MEMBER, ScopeType.ORGANIZATION, orgId, RoleKind.MEMBER);
            em.flush();
            as(OTHER_MEMBER);
            for (PostDeliveryScope scope : List.of(PostDeliveryScope.CHILDREN, PostDeliveryScope.DESCENDANTS)) {
                long before = count("SELECT COUNT(*) FROM timeline_posts");
                assertThat(fail(() -> postService.createPost(deliveryPost(orgId, scope), OTHER_MEMBER)).getErrorCode())
                        .isEqualTo(CommonErrorCode.COMMON_002);
                assertThat(count("SELECT COUNT(*) FROM timeline_posts")).isEqualTo(before);
            }
        }

        @Test
        @DisplayName("AC-2 TEAM: SUPPORTER・GUEST の新規投稿は 403 で、投稿・添付が1件も増えない")
        void ac2_team_supporter_guest_denied_withoutSideEffects() {
            for (Long user : List.of(SUPPORTER, GUEST)) {
                long posts = count("SELECT COUNT(*) FROM timeline_posts");
                long attachments = count("SELECT COUNT(*) FROM timeline_post_attachments");
                as(user);
                assertThat(fail(() -> postService.createPost(newPost("TEAM", TEAM_A), user)).getErrorCode())
                        .isEqualTo(CommonErrorCode.COMMON_002);
                assertThat(count("SELECT COUNT(*) FROM timeline_posts")).isEqualTo(posts);
                assertThat(count("SELECT COUNT(*) FROM timeline_post_attachments")).isEqualTo(attachments);
            }
        }

        @Test
        @DisplayName("AC-2 ORG: SUPPORTER・GUEST の新規投稿は 403 で、投稿が1件も増えない")
        void ac2_org_supporter_guest_denied() {
            Long orgId = org(null);
            member(SUPPORTER, ScopeType.ORGANIZATION, orgId, RoleKind.SUPPORTER);
            MembershipTestHelper.insertUserRole(em, GUEST, "GUEST", null, orgId);
            em.flush();
            for (Long user : List.of(SUPPORTER, GUEST)) {
                long posts = count("SELECT COUNT(*) FROM timeline_posts");
                as(user);
                assertThat(fail(() -> postService.createPost(newPost("ORGANIZATION", orgId), user)).getErrorCode())
                        .isEqualTo(CommonErrorCode.COMMON_002);
                assertThat(count("SELECT COUNT(*) FROM timeline_posts")).isEqualTo(posts);
            }
        }

        @Test
        @DisplayName("AC-5 PUBLIC は所属を問わず、PERSONAL は本人だけ投稿できる（回帰）")
        void ac5_public_personal_unchanged() {
            as(OUTSIDER);
            assertThat(postService.createPost(newPost("PUBLIC", 0L), OUTSIDER).getId()).isNotNull();
            assertThat(postService.createPost(newPost("PERSONAL", OUTSIDER), OUTSIDER).getId()).isNotNull();
            assertThat(fail(() -> postService.createPost(newPost("PERSONAL", OWNER), OUTSIDER)).getErrorCode())
                    .isEqualTo(CommonErrorCode.COMMON_002);
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-3 / AC-28 / AC-29: 返信は親のスコープで判定する
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("AC-3/28/29 返信")
    class Reply {

        @Test
        @DisplayName("AC-3 SUPPORTER は申告 scopeType の省略・偽装に関係なく、親のスコープで返信できる")
        void ac3_supporter_replies_judgedByParent() {
            Long parent = teamPost(OWNER, PostStatus.PUBLISHED);
            as(SUPPORTER);
            PostResponse omitted = postService.createPost(reply(parent, null, null), SUPPORTER);
            PostResponse forgedPublic = postService.createPost(reply(parent, "PUBLIC", 0L), SUPPORTER);
            PostResponse forgedOtherTeam = postService.createPost(reply(parent, "TEAM", TEAM_B), SUPPORTER);
            for (PostResponse created : List.of(omitted, forgedPublic, forgedOtherTeam)) {
                TimelinePostEntity saved = postRepository.findById(created.getId()).orElseThrow();
                assertThat(saved.getScopeType()).isEqualTo(PostScopeType.TEAM);
                assertThat(saved.getScopeId()).isEqualTo(TEAM_A);
            }
        }

        @Test
        @DisplayName("AC-3 MEMBER は別チームを申告しても親のスコープで返信できる（申告スコープで拒否しない）")
        void ac3_member_forgedScope_judgedByParent() {
            Long parent = teamPost(OWNER, PostStatus.PUBLISHED);
            as(OTHER_MEMBER);
            PostResponse created = postService.createPost(reply(parent, "TEAM", TEAM_B), OTHER_MEMBER);
            assertThat(postRepository.findById(created.getId()).orElseThrow().getScopeId()).isEqualTo(TEAM_A);
        }

        @Test
        @DisplayName("AC-3 GUEST・非所属は自分の権限が及ぶスコープを申告しても返信できない（不在と同じ 404）・返信数不変")
        void ac3_guest_outsider_cannotReply() {
            Long parent = teamPost(OWNER, PostStatus.PUBLISHED);
            for (Long user : List.of(GUEST, OUTSIDER, CROSS_ADMIN)) {
                long before = count("SELECT COUNT(*) FROM timeline_posts WHERE parent_id = " + parent);
                as(user);
                BusinessException ex = fail(() -> postService.createPost(reply(parent, "TEAM", TEAM_B), user));
                assertThat(ex.getErrorCode()).isEqualTo(TimelineErrorCode.POST_NOT_FOUND);
                assertThat(count("SELECT COUNT(*) FROM timeline_posts WHERE parent_id = " + parent)).isEqualTo(before);
            }
            assertThat(reload(parent).getReplyCount()).isZero();
        }

        @Test
        @DisplayName("AC-28 配下配信で届いた投稿へ直接所属していない MEMBER が返信でき、親のスコープ・配信範囲を継ぐ")
        void ac28_deliveredMember_canReply_inheritsDelivery() {
            Long parentOrg = org(null);
            Long childOrg = org(parentOrg);
            member(OTHER_MEMBER, ScopeType.ORGANIZATION, childOrg, RoleKind.MEMBER);
            Long parent = orgPost(parentOrg, OWNER, PostDeliveryScope.DESCENDANTS);
            as(OTHER_MEMBER);
            PostResponse created = postService.createPost(reply(parent, null, null), OTHER_MEMBER);
            TimelinePostEntity saved = postRepository.findById(created.getId()).orElseThrow();
            assertThat(saved.getScopeType()).isEqualTo(PostScopeType.ORGANIZATION);
            assertThat(saved.getScopeId()).isEqualTo(parentOrg);
            assertThat(saved.getDeliveryScope()).isEqualTo(PostDeliveryScope.DESCENDANTS);
        }

        @Test
        @DisplayName("AC-29 到達範囲外の親（距離2 の CHILDREN）への返信は不在と同じ 404・返信行と返信数は不変")
        void ac29_outOfReachParent_is404() {
            Long parentOrg = org(null);
            Long childOrg = org(parentOrg);
            Long grandChildOrg = org(childOrg);
            member(OTHER_MEMBER, ScopeType.ORGANIZATION, grandChildOrg, RoleKind.MEMBER);
            Long parent = orgPost(parentOrg, OWNER, PostDeliveryScope.CHILDREN);
            as(OTHER_MEMBER);
            BusinessException ex = fail(() -> postService.createPost(reply(parent, null, null), OTHER_MEMBER));
            BusinessException absent = fail(() -> postService.createPost(reply(absentPostId(), null, null), OTHER_MEMBER));
            assertThat(ex.getErrorCode()).isEqualTo(TimelineErrorCode.POST_NOT_FOUND).isEqualTo(absent.getErrorCode());
            assertThat(ex.getMessage()).isEqualTo(absent.getMessage());
            assertThat(count("SELECT COUNT(*) FROM timeline_posts WHERE parent_id = " + parent)).isZero();
            assertThat(reload(parent).getReplyCount()).isZero();
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-6〜11: 編集・削除・ピン留め（期待値表の各セル）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("AC-6/7/8 公開済み（PUBLISHED）")
    class Published {

        @Test
        @DisplayName("AC-6 編集は本人のみ（MANAGE_POSTS 不要）。見える他人は ADMIN・DEPUTY を含め 403")
        void ac6_edit() {
            Long id = teamPost(OWNER, PostStatus.PUBLISHED);
            for (Long user : List.of(ADMIN, DEPUTY_WITH, DEPUTY_WITHOUT, OTHER_MEMBER, SUPPORTER)) {
                assertDenied(Op.EDIT, user, id, TimelineErrorCode.NOT_POST_OWNER);
            }
            assertAllowed(Op.EDIT, OWNER, id);
            assertThat(reload(id).getContent()).isEqualTo("編集後");
        }

        @Test
        @DisplayName("AC-6 SUPPORTER は自分の投稿（返信）を MANAGE_POSTS なしで編集できる")
        void ac6_supporterEditsOwn() {
            Long id = teamPost(SUPPORTER, PostStatus.PUBLISHED);
            assertAllowed(Op.EDIT, SUPPORTER, id);
        }

        @Test
        @DisplayName("AC-7 削除は本人・ADMIN・MANAGE_POSTS 付き DEPUTY。権限なし DEPUTY・他人 MEMBER・SUPPORTER は 403")
        void ac7_delete() {
            for (Long user : List.of(DEPUTY_WITHOUT, OTHER_MEMBER, SUPPORTER)) {
                assertDenied(Op.DELETE, user, teamPost(OWNER, PostStatus.PUBLISHED), TimelineErrorCode.NOT_POST_OWNER);
            }
            for (Long user : List.of(OWNER, ADMIN, DEPUTY_WITH)) {
                Long id = teamPost(OWNER, PostStatus.PUBLISHED);
                assertAllowed(Op.DELETE, user, id);
                assertThat(reload(id)).as("論理削除後は取得できない").isNull();
            }
        }

        @Test
        @DisplayName("AC-8 ピン留め・解除は ADMIN と MANAGE_POSTS 付き DEPUTY のみ。本人 MEMBER は 403")
        void ac8_pin() {
            Long id = teamPost(OWNER, PostStatus.PUBLISHED);
            for (Long user : List.of(OWNER, DEPUTY_WITHOUT, OTHER_MEMBER, SUPPORTER)) {
                assertDenied(Op.PIN, user, id, TimelineErrorCode.NOT_POST_OWNER);
            }
            assertThat(reload(id).getIsPinned()).isFalse();
            for (Long user : List.of(ADMIN, DEPUTY_WITH)) {
                assertAllowed(Op.PIN, user, id);
                as(user);
                assertThat(postController.togglePin(id, false).getStatusCode()).isEqualTo(HttpStatus.OK);
            }
        }

        @Test
        @DisplayName("AC-9/10 GUEST・別テナント ADMIN・SYSTEM_ADMIN・非所属は全操作が不在と同じ 404")
        void ac9_invisible_is404() {
            Long id = teamPost(OWNER, PostStatus.PUBLISHED);
            for (Long user : List.of(GUEST, CROSS_ADMIN, SYSTEM_ADMIN, OUTSIDER)) {
                for (Op op : Op.values()) {
                    assertSameAsAbsent(op, user, id);
                }
            }
            TimelinePostEntity after = reload(id);
            assertThat(after.getContent()).isEqualTo("契約投稿-PUBLISHED");
            assertThat(after.getIsPinned()).isFalse();
        }
    }

    @Nested
    @DisplayName("AC-10 脱退後の本人")
    class LeftOwner {

        @Test
        @DisplayName("AC-10 脱退後の本人は自分の投稿を削除できる")
        void ac10_leftOwnerDeletes() {
            Long id = teamPost(LEFT_OWNER, PostStatus.PUBLISHED);
            assertAllowed(Op.DELETE, LEFT_OWNER, id);
            assertThat(reload(id)).isNull();
        }

        @Test
        @DisplayName("AC-10 脱退後の本人の編集・ピンは、見えなければ不在と同じ 404")
        void ac10_leftOwnerEditPin_invisible_is404() {
            Long id = teamPost(LEFT_OWNER, PostStatus.PUBLISHED);
            assertSameAsAbsent(Op.EDIT, LEFT_OWNER, id);
            assertSameAsAbsent(Op.PIN, LEFT_OWNER, id);
        }

        @Test
        @DisplayName("AC-10 脱退後の本人の編集・ピンは、配下配信で見えれば 403")
        void ac10_leftOwnerEditPin_visibleViaDelivery_is403() {
            Long parentOrg = org(null);
            Long childOrg = org(parentOrg);
            member(LEFT_OWNER, ScopeType.ORGANIZATION, parentOrg, RoleKind.MEMBER);
            leave(LEFT_OWNER, ScopeType.ORGANIZATION, parentOrg);
            member(LEFT_OWNER, ScopeType.ORGANIZATION, childOrg, RoleKind.MEMBER);
            Long id = orgPost(parentOrg, LEFT_OWNER, PostDeliveryScope.DESCENDANTS);
            assertDenied(Op.EDIT, LEFT_OWNER, id, TimelineErrorCode.NOT_POST_OWNER);
            assertDenied(Op.PIN, LEFT_OWNER, id, TimelineErrorCode.NOT_POST_OWNER);
            assertAllowed(Op.DELETE, LEFT_OWNER, id);
        }
    }

    @Nested
    @DisplayName("AC-10 下書き・予約（DRAFT・SCHEDULED）")
    class DraftAndScheduled {

        @Test
        @DisplayName("AC-10 他人の DRAFT・SCHEDULED は ADMIN・DEPUTY を含め全操作が不在と同じ 404")
        void ac10_othersDraft_is404() {
            for (PostStatus status : List.of(PostStatus.DRAFT, PostStatus.SCHEDULED)) {
                Long id = teamPost(OWNER, status);
                for (Long user : List.of(ADMIN, DEPUTY_WITH, DEPUTY_WITHOUT, OTHER_MEMBER, SUPPORTER, GUEST, CROSS_ADMIN, SYSTEM_ADMIN)) {
                    for (Op op : Op.values()) {
                        assertSameAsAbsent(op, user, id);
                    }
                }
            }
        }

        @Test
        @DisplayName("AC-10 自分の DRAFT・SCHEDULED は本人が編集・削除できる")
        void ac10_ownDraft_editDelete() {
            for (PostStatus status : List.of(PostStatus.DRAFT, PostStatus.SCHEDULED)) {
                Long id = teamPost(OWNER, status);
                assertAllowed(Op.EDIT, OWNER, id);
                assertAllowed(Op.DELETE, OWNER, id);
            }
        }

        @Test
        @DisplayName("AC-10 自分の DRAFT・SCHEDULED のピン（実測で固定）: MEMBER 本人は 403、ADMIN 本人は 200")
        void ac10_ownDraft_pin_measured() {
            for (PostStatus status : List.of(PostStatus.DRAFT, PostStatus.SCHEDULED)) {
                assertDenied(Op.PIN, OWNER, teamPost(OWNER, status), TimelineErrorCode.NOT_POST_OWNER);
                assertAllowed(Op.PIN, ADMIN, teamPost(ADMIN, status));
            }
        }
    }

    @Nested
    @DisplayName("AC-10 非表示（HIDDEN）")
    class Hidden {

        @Test
        @DisplayName("AC-10 本人（在籍・脱退後）は HIDDEN を削除できるが、在籍中の本人の編集・ピンは 403")
        void ac10_ownerOnHidden() {
            Long id = teamPost(OWNER, PostStatus.HIDDEN);
            assertDenied(Op.EDIT, OWNER, id, TimelineErrorCode.NOT_POST_OWNER);
            assertDenied(Op.PIN, OWNER, id, TimelineErrorCode.NOT_POST_OWNER);
            assertAllowed(Op.DELETE, OWNER, id);
            assertAllowed(Op.DELETE, LEFT_OWNER, teamPost(LEFT_OWNER, PostStatus.HIDDEN));
        }

        @Test
        @DisplayName("AC-10 本人（ADMIN）の自分の HIDDEN（実測で固定）: 削除 204・編集 403・ピンは管理資格で 200")
        void ac10_adminOwnerOnHidden_measured() {
            // 期待値表の「HIDDEN×本人の編集・ピン 403」は MEMBER の本人の行。ピンの資格は本人性ではなく管理資格で決まる
            // （TimelinePostAccessGuard#checkCanPin）ので、本人が ADMIN なら自分の HIDDEN もピンできる（挙動は変えない）。
            Long id = teamPost(ADMIN, PostStatus.HIDDEN);
            assertDenied(Op.EDIT, ADMIN, id, TimelineErrorCode.NOT_POST_OWNER);
            assertAllowed(Op.PIN, ADMIN, id);
            assertThat(reload(id).getIsPinned()).isTrue();
            assertAllowed(Op.DELETE, ADMIN, id);
            assertThat(reload(id)).isNull();
        }

        @Test
        @DisplayName("AC-10 脱退後の本人の HIDDEN への編集・ピンは、見えないので不在と同じ 404")
        void ac10_leftOwnerOnHidden_editPin_is404() {
            Long id = teamPost(LEFT_OWNER, PostStatus.HIDDEN);
            assertSameAsAbsent(Op.EDIT, LEFT_OWNER, id);
            assertSameAsAbsent(Op.PIN, LEFT_OWNER, id);
        }

        @Test
        @DisplayName("AC-10 ADMIN・MANAGE_POSTS 付き DEPUTY は他人の HIDDEN を削除できる。編集は 403、ピンは実測どおり 200")
        void ac10_adminOnHidden() {
            for (Long user : List.of(ADMIN, DEPUTY_WITH)) {
                Long id = teamPost(OWNER, PostStatus.HIDDEN);
                assertDenied(Op.EDIT, user, id, TimelineErrorCode.NOT_POST_OWNER);
                assertAllowed(Op.PIN, user, id);
                assertAllowed(Op.DELETE, user, id);
            }
        }

        @Test
        @DisplayName("AC-10 それ以外（権限なし DEPUTY・他人・SUPPORTER・GUEST・別テナント・SYSTEM_ADMIN）は HIDDEN に全操作 404")
        void ac10_othersOnHidden_is404() {
            Long id = teamPost(OWNER, PostStatus.HIDDEN);
            for (Long user : List.of(DEPUTY_WITHOUT, OTHER_MEMBER, SUPPORTER, GUEST, CROSS_ADMIN, SYSTEM_ADMIN, OUTSIDER)) {
                for (Op op : Op.values()) {
                    assertSameAsAbsent(op, user, id);
                }
            }
        }
    }

    @Nested
    @DisplayName("AC-10 削除済み・努力由来")
    class DeletedAndEffort {

        @Test
        @DisplayName("AC-10 削除済みへの再操作は本人・ADMIN を含め誰でも不在と同じ 404")
        void ac10_deleted_is404() {
            Long id = deletedTeamPost(OWNER);
            for (Long user : List.of(OWNER, ADMIN, DEPUTY_WITH)) {
                for (Op op : Op.values()) {
                    assertSameAsAbsent(op, user, id);
                }
            }
        }

        @Test
        @DisplayName("AC-10 努力由来: 資格者には EFFORT_003、資格のない見える者には 403、見えない者には 404")
        void ac10_effort_order() {
            Long id = effortTeamPost(OWNER);
            assertDenied(Op.EDIT, OWNER, id, EffortErrorCode.EFFORT_003);
            assertDenied(Op.DELETE, OWNER, id, EffortErrorCode.EFFORT_003);
            assertDenied(Op.DELETE, ADMIN, id, EffortErrorCode.EFFORT_003);
            assertDenied(Op.PIN, ADMIN, id, EffortErrorCode.EFFORT_003);
            assertDenied(Op.EDIT, OTHER_MEMBER, id, TimelineErrorCode.NOT_POST_OWNER);
            assertDenied(Op.PIN, OWNER, id, TimelineErrorCode.NOT_POST_OWNER);
            for (Op op : Op.values()) {
                assertSameAsAbsent(op, CROSS_ADMIN, id);
            }
        }
    }

    @Nested
    @DisplayName("AC-11 境界")
    class Boundary {

        @Test
        @DisplayName("AC-11 MANAGE_POSTS を剥奪された直後の DEPUTY は削除・ピンを 403 で拒否される")
        void ac11_revokedDeputy() {
            Long id = teamPost(OWNER, PostStatus.PUBLISHED);
            em.createNativeQuery("DELETE FROM user_permission_groups WHERE user_id = :u")
                    .setParameter("u", DEPUTY_WITH).executeUpdate();
            em.flush();
            assertDenied(Op.DELETE, DEPUTY_WITH, id, TimelineErrorCode.NOT_POST_OWNER);
            assertDenied(Op.PIN, DEPUTY_WITH, id, TimelineErrorCode.NOT_POST_OWNER);
            assertThat(reload(id)).isNotNull();
        }

        @Test
        @DisplayName("AC-11 ロールだけ残った元管理者（TEAM_A を脱退し user_roles の ADMIN だけ残る）は、"
                + "他人の公開済み・HIDDEN の投稿の削除・ピン・編集が不在と同じ 404 で、投稿は変わらない")
        void ac11_roleOnlyFormerAdmin_is404() {
            Long published = teamPost(OWNER, PostStatus.PUBLISHED);
            Long hidden = teamPost(OWNER, PostStatus.HIDDEN);
            for (Long id : List.of(published, hidden)) {
                for (Op op : Op.values()) {
                    assertSameAsAbsent(op, ROLE_ONLY_EX_ADMIN, id);
                }
                TimelinePostEntity after = reload(id);
                assertThat(after).as("削除されていない").isNotNull();
                assertThat(after.getIsPinned()).isFalse();
                assertThat(after.getContent()).startsWith("契約投稿-");
            }
        }

        @Test
        @DisplayName("AC-11 ロールだけ残った元管理者は、配下配信で投稿が見えても管理資格が無いので編集・削除・ピンが 403")
        void ac11_roleOnlyFormerAdmin_visibleViaDelivery_is403() {
            Long parentOrg = org(null);
            Long childOrg = org(parentOrg);
            member(ROLE_ONLY_EX_ADMIN, ScopeType.ORGANIZATION, parentOrg, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, ROLE_ONLY_EX_ADMIN, "ADMIN", null, parentOrg);
            leave(ROLE_ONLY_EX_ADMIN, ScopeType.ORGANIZATION, parentOrg);
            member(ROLE_ONLY_EX_ADMIN, ScopeType.ORGANIZATION, childOrg, RoleKind.MEMBER);
            Long id = orgPost(parentOrg, OWNER, PostDeliveryScope.DESCENDANTS);
            for (Op op : Op.values()) {
                assertDenied(op, ROLE_ONLY_EX_ADMIN, id, TimelineErrorCode.NOT_POST_OWNER);
            }
            TimelinePostEntity after = reload(id);
            assertThat(after).isNotNull();
            assertThat(after.getIsPinned()).isFalse();
        }

        @Test
        @DisplayName("AC-11 ORG: 組織 ADMIN は他人の投稿を削除でき、別組織の ADMIN は 404")
        void ac11_org_admin_and_crossTenant() {
            Long orgA = org(null);
            Long orgB = org(null);
            member(OWNER, ScopeType.ORGANIZATION, orgA, RoleKind.MEMBER);
            member(ADMIN, ScopeType.ORGANIZATION, orgA, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, ADMIN, "ADMIN", null, orgA);
            member(CROSS_ADMIN, ScopeType.ORGANIZATION, orgB, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, CROSS_ADMIN, "ADMIN", null, orgB);
            member(OTHER_MEMBER, ScopeType.ORGANIZATION, orgA, RoleKind.MEMBER);
            Long id = orgPost(orgA, OWNER, PostDeliveryScope.DIRECT);
            for (Op op : Op.values()) {
                assertSameAsAbsent(op, CROSS_ADMIN, id);
            }
            assertDenied(Op.DELETE, OTHER_MEMBER, id, TimelineErrorCode.NOT_POST_OWNER);
            assertAllowed(Op.PIN, ADMIN, id);
            assertAllowed(Op.DELETE, ADMIN, id);
        }

        @Test
        @DisplayName("AC-10 配下配信で見える配下の MEMBER は、他人の投稿の編集・削除・ピンが 403（見えるので 404 ではない）")
        void ac10_deliveredMember_is403() {
            Long parentOrg = org(null);
            Long childOrg = org(parentOrg);
            member(OTHER_MEMBER, ScopeType.ORGANIZATION, childOrg, RoleKind.MEMBER);
            Long id = orgPost(parentOrg, OWNER, PostDeliveryScope.DESCENDANTS);
            for (Op op : Op.values()) {
                assertDenied(op, OTHER_MEMBER, id, TimelineErrorCode.NOT_POST_OWNER);
            }
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-26: リアクション
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("AC-26 リアクション")
    class Reaction {

        @Test
        @DisplayName("AC-26 直接所属の MEMBER・SUPPORTER・ADMIN・DEPUTY はリアクションできる")
        void ac26_directMembers_canReact() {
            Long id = teamPost(OWNER, PostStatus.PUBLISHED);
            for (Long user : List.of(OTHER_MEMBER, SUPPORTER, ADMIN, DEPUTY_WITHOUT)) {
                as(user);
                assertThat(reactionController.addReaction(id).getStatusCode()).isEqualTo(HttpStatus.CREATED);
            }
            assertThat(reactionRepository.countByTimelinePostId(id)).isEqualTo(4L);
        }

        @Test
        @DisplayName("AC-26 GUEST・非所属・別テナント ADMIN は拒否（見えないので不在と同じ 404）・リアクション行と件数は不変")
        void ac26_guest_outsider_denied() {
            Long id = teamPost(OWNER, PostStatus.PUBLISHED);
            for (Long user : List.of(GUEST, OUTSIDER, CROSS_ADMIN, SYSTEM_ADMIN)) {
                as(user);
                BusinessException ex = fail(() -> reactionController.addReaction(id));
                BusinessException absent = fail(() -> reactionController.addReaction(absentPostId()));
                assertThat(ex.getErrorCode()).isEqualTo(TimelineErrorCode.POST_NOT_FOUND).isEqualTo(absent.getErrorCode());
                assertThat(ex.getMessage()).isEqualTo(absent.getMessage());
            }
            assertThat(reactionRepository.countByTimelinePostId(id)).isZero();
            assertThat(reload(id).getReactionCount()).isZero();
        }

        @Test
        @DisplayName("AC-26 配下配信: 距離1 CHILDREN は届く・距離2 CHILDREN は届かず 404・距離2 DESCENDANTS は届く")
        void ac26_delivery() {
            Long parentOrg = org(null);
            Long childOrg = org(parentOrg);
            Long grandChildOrg = org(childOrg);
            Long childMember = OTHER_MEMBER;
            Long grandChildMember = SUPPORTER;
            member(childMember, ScopeType.ORGANIZATION, childOrg, RoleKind.MEMBER);
            member(grandChildMember, ScopeType.ORGANIZATION, grandChildOrg, RoleKind.MEMBER);
            Long children = orgPost(parentOrg, OWNER, PostDeliveryScope.CHILDREN);
            Long descendants = orgPost(parentOrg, OWNER, PostDeliveryScope.DESCENDANTS);

            as(childMember);
            assertThat(reactionController.addReaction(children).getStatusCode()).isEqualTo(HttpStatus.CREATED);
            as(grandChildMember);
            assertThat(fail(() -> reactionController.addReaction(children)).getErrorCode())
                    .isEqualTo(TimelineErrorCode.POST_NOT_FOUND);
            assertThat(reactionController.addReaction(descendants).getStatusCode()).isEqualTo(HttpStatus.CREATED);
            assertThat(reactionRepository.countByTimelinePostId(children)).isEqualTo(1L);
        }
    }
}
