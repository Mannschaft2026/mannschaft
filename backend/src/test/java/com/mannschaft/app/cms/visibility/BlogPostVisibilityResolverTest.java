package com.mannschaft.app.cms.visibility;

import com.mannschaft.app.auth.service.AuditLogService;
import com.mannschaft.app.cms.PostStatus;
import com.mannschaft.app.cms.Visibility;
import com.mannschaft.app.cms.repository.BlogPostRepository;
import com.mannschaft.app.common.visibility.ContentStatus;
import com.mannschaft.app.common.visibility.DenyReason;
import com.mannschaft.app.common.visibility.FollowBatchService;
import com.mannschaft.app.common.visibility.MembershipBatchQueryService;
import com.mannschaft.app.common.visibility.ReferenceType;
import com.mannschaft.app.common.visibility.ScopeKey;
import com.mannschaft.app.common.visibility.StandardVisibility;
import com.mannschaft.app.common.visibility.UserScopeRoleSnapshot;
import com.mannschaft.app.common.visibility.VisibilityDecision;
import com.mannschaft.app.common.visibility.VisibilityMetrics;
import com.mannschaft.app.payment.dto.GateCheckResponse;
import com.mannschaft.app.payment.spi.ContentGateTarget;
import com.mannschaft.app.payment.service.PaymentGateService;
import com.mannschaft.app.visibility.service.VisibilityTemplateEvaluator;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

/**
 * {@link BlogPostVisibilityResolver} の単体テスト。
 *
 * <p>F00 Phase B BlogPost — Resolver の以下を検証する:
 * <ul>
 *   <li>{@link ReferenceType#BLOG_POST} を返す</li>
 *   <li>{@link Visibility} → {@link StandardVisibility} の正規化</li>
 *   <li>{@link PostStatus} → {@link ContentStatus} の正規化</li>
 *   <li>scope (TEAM/ORGANIZATION/個人ブログ) 決定ロジック</li>
 *   <li>基底クラスとの結合 (PUBLIC / MEMBERS_ONLY / PRIVATE / SystemAdmin / status ガード)</li>
 * </ul>
 *
 * <p>{@link com.mannschaft.app.common.visibility.AbstractContentVisibilityResolver}
 * の判定パイプライン全網羅は本クラスの責務外（{@code AbstractContentVisibilityResolverTest}
 * が 38 件で網羅済み）。本クラスは BlogPost 固有部分とエンドツーエンドの結線確認に絞る。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("BlogPostVisibilityResolver — F00 Phase B")
class BlogPostVisibilityResolverTest {

    @Mock
    private BlogPostRepository blogPostRepository;
    @Mock
    private MembershipBatchQueryService membershipBatchQueryService;
    @Mock
    private VisibilityTemplateEvaluator templateEvaluator;
    @Mock
    private FollowBatchService followBatchService;
    @Mock
    private AuditLogService auditLogService;
    @Mock
    private PaymentGateService paymentGateService;

    private VisibilityMetrics visibilityMetrics;
    private BlogPostVisibilityResolver resolver;

    private static final Long TEAM_ID = 100L;
    private static final Long ORG_ID = 200L;
    private static final Long AUTHOR_ID = 1L;
    private static final Long VIEWER_ID = 2L;
    private static final Long ADMIN_ID = 99L;
    private static final Long POST_ID = 10L;

    @BeforeEach
    void setUp() {
        visibilityMetrics = new VisibilityMetrics(new SimpleMeterRegistry());
        resolver = new BlogPostVisibilityResolver(
                blogPostRepository,
                paymentGateService,
                org.mockito.Mockito.mock(com.mannschaft.app.common.featuregate.ExtendedScopeGate.class),
                membershipBatchQueryService,
                templateEvaluator,
                visibilityMetrics,
                followBatchService,
                auditLogService);
    }

    private BlogPostVisibilityProjection projection(
            Long id, Long teamId, Long organizationId,
            Visibility visibility, PostStatus status) {
        return BlogPostVisibilityProjection.of(
                id, teamId, organizationId, AUTHOR_ID, null, visibility, status, null);
    }

    // ========================================================================
    // referenceType
    // ========================================================================

    @Test
    @DisplayName("referenceType() は BLOG_POST を返す")
    void referenceType_blogPost() {
        assertThat(resolver.referenceType()).isEqualTo(ReferenceType.BLOG_POST);
    }

    // ========================================================================
    // BlogPostVisibilityProjection — scope 決定
    // ========================================================================

    @Nested
    @DisplayName("BlogPostVisibilityProjection — scope 決定ロジック")
    class ProjectionScopeRules {

        @Test
        @DisplayName("teamId 指定 → scopeType=TEAM, scopeId=teamId")
        void teamScope() {
            BlogPostVisibilityProjection p = BlogPostVisibilityProjection.of(
                    POST_ID, TEAM_ID, null, AUTHOR_ID, null,
                    Visibility.MEMBERS_ONLY, PostStatus.PUBLISHED, null);
            assertThat(p.scopeType()).isEqualTo("TEAM");
            assertThat(p.scopeId()).isEqualTo(TEAM_ID);
        }

        @Test
        @DisplayName("organizationId 指定 → scopeType=ORGANIZATION, scopeId=organizationId")
        void orgScope() {
            BlogPostVisibilityProjection p = BlogPostVisibilityProjection.of(
                    POST_ID, null, ORG_ID, AUTHOR_ID, null,
                    Visibility.MEMBERS_ONLY, PostStatus.PUBLISHED, null);
            assertThat(p.scopeType()).isEqualTo("ORGANIZATION");
            assertThat(p.scopeId()).isEqualTo(ORG_ID);
        }

        @Test
        @DisplayName("teamId/orgId 両方 null (個人ブログ) → scopeType=null, scopeId=null")
        void personalBlogScope() {
            BlogPostVisibilityProjection p = BlogPostVisibilityProjection.of(
                    POST_ID, null, null, AUTHOR_ID, null,
                    Visibility.PRIVATE, PostStatus.PUBLISHED, null);
            assertThat(p.scopeType()).isNull();
            assertThat(p.scopeId()).isNull();
        }

        @Test
        @DisplayName("teamId 優先: teamId と organizationId 両方非 null なら teamId 採用")
        void teamPreferredOverOrg() {
            BlogPostVisibilityProjection p = BlogPostVisibilityProjection.of(
                    POST_ID, TEAM_ID, ORG_ID, AUTHOR_ID, null,
                    Visibility.MEMBERS_ONLY, PostStatus.PUBLISHED, null);
            assertThat(p.scopeType()).isEqualTo("TEAM");
            assertThat(p.scopeId()).isEqualTo(TEAM_ID);
        }
    }

    // ========================================================================
    // canView 結合 — PUBLIC / MEMBERS_ONLY / PRIVATE
    // ========================================================================

    @Nested
    @DisplayName("canView 結合 — 基本パス")
    class CanViewIntegration {

        @Test
        @DisplayName("PUBLIC + PUBLISHED は未認証ユーザーでも可視")
        void publicPublished_anonymous_allowed() {
            BlogPostVisibilityProjection p = projection(
                    POST_ID, TEAM_ID, null, Visibility.PUBLIC, PostStatus.PUBLISHED);
            when(blogPostRepository.findVisibilityProjectionsByIdIn(any()))
                    .thenReturn(List.of(p));
            // 匿名ユーザー → snapshot は empty
            when(membershipBatchQueryService.snapshotForUser(
                    any(), any(), any())).thenReturn(UserScopeRoleSnapshot.empty());
            when(paymentGateService.checkAccessBatch(eq("POST"), any(), eq(null), any(Map.class)))
                    .thenReturn(Map.of(POST_ID, new GateCheckResponse(true, false, List.of())));

            assertThat(resolver.canView(POST_ID, null)).isTrue();
        }

        @Test
        @DisplayName("MEMBERS_ONLY + PUBLISHED + メンバー → 可視")
        void membersOnly_member_allowed() {
            BlogPostVisibilityProjection p = projection(
                    POST_ID, TEAM_ID, null, Visibility.MEMBERS_ONLY, PostStatus.PUBLISHED);
            when(blogPostRepository.findVisibilityProjectionsByIdIn(any()))
                    .thenReturn(List.of(p));
            UserScopeRoleSnapshot snapshot = new UserScopeRoleSnapshot(
                    false,
                    Map.of(new ScopeKey("TEAM", TEAM_ID), "MEMBER"),
                    Map.of(),
                    Set.of(),
                    Set.of());
            when(membershipBatchQueryService.snapshotForUser(any(), any(), any()))
                    .thenReturn(snapshot);
            when(paymentGateService.checkAccessBatch(eq("POST"), any(), eq(VIEWER_ID), any(Map.class)))
                    .thenReturn(Map.of(POST_ID, new GateCheckResponse(true, false, List.of())));

            assertThat(resolver.canView(POST_ID, VIEWER_ID)).isTrue();
        }

        @Test
        @DisplayName("MEMBERS_ONLY + 非メンバー → 不可視")
        void membersOnly_nonMember_denied() {
            BlogPostVisibilityProjection p = projection(
                    POST_ID, TEAM_ID, null, Visibility.MEMBERS_ONLY, PostStatus.PUBLISHED);
            when(blogPostRepository.findVisibilityProjectionsByIdIn(any()))
                    .thenReturn(List.of(p));
            when(membershipBatchQueryService.snapshotForUser(any(), any(), any()))
                    .thenReturn(UserScopeRoleSnapshot.empty());

            assertThat(resolver.canView(POST_ID, VIEWER_ID)).isFalse();
        }

        @Test
        @DisplayName("PRIVATE は作成者のみ可視")
        void privatePublished_authorOnly() {
            BlogPostVisibilityProjection p = projection(
                    POST_ID, null, null, Visibility.PRIVATE, PostStatus.PUBLISHED);
            when(blogPostRepository.findVisibilityProjectionsByIdIn(any()))
                    .thenReturn(List.of(p));
            when(membershipBatchQueryService.snapshotForUser(any(), any(), any()))
                    .thenReturn(UserScopeRoleSnapshot.empty());

            when(paymentGateService.checkAccessBatch(eq("POST"), any(), eq(AUTHOR_ID), any(Map.class)))
                    .thenReturn(Map.of(POST_ID, new GateCheckResponse(true, false, List.of())));
            when(paymentGateService.checkAccessBatch(eq("POST"), any(), eq(VIEWER_ID), any(Map.class)))
                    .thenReturn(Map.of(POST_ID, new GateCheckResponse(true, false, List.of())));
            assertThat(resolver.canView(POST_ID, AUTHOR_ID)).isTrue();
            assertThat(resolver.canView(POST_ID, VIEWER_ID)).isFalse();
        }

        @Test
        @DisplayName("SystemAdmin 単独は PUBLISHED でも MEMBERS_ONLY を見られない（高速パス撤去）")
        void systemAdmin_publishedNotAlwaysAllowed() {
            BlogPostVisibilityProjection p = projection(
                    POST_ID, TEAM_ID, null, Visibility.MEMBERS_ONLY, PostStatus.PUBLISHED);
            when(blogPostRepository.findVisibilityProjectionsByIdIn(any()))
                    .thenReturn(List.of(p));
            when(membershipBatchQueryService.snapshotForUser(any(), any(), any()))
                    .thenReturn(new UserScopeRoleSnapshot(true, java.util.Map.of(), java.util.Map.of(), java.util.Set.of(), java.util.Set.of()));

            assertThat(resolver.canView(POST_ID, ADMIN_ID)).isFalse();
        }

        @Test
        @DisplayName("実存しない ID → 空 Set (loadProjections が空)")
        void notFound_empty() {
            when(blogPostRepository.findVisibilityProjectionsByIdIn(any()))
                    .thenReturn(List.of());

            assertThat(resolver.canView(POST_ID, VIEWER_ID)).isFalse();
        }
    }

    // ========================================================================
    // status × visibility 合成 (§7.5)
    // ========================================================================

    @Nested
    @DisplayName("status ガード (§7.5)")
    class StatusGuard {

        @Test
        @DisplayName("DRAFT + PUBLIC: 作成者は可視")
        void draft_authorAllowed() {
            BlogPostVisibilityProjection p = projection(
                    POST_ID, TEAM_ID, null, Visibility.PUBLIC, PostStatus.DRAFT);
            when(blogPostRepository.findVisibilityProjectionsByIdIn(any()))
                    .thenReturn(List.of(p));
            when(membershipBatchQueryService.snapshotForUser(any(), any(), any()))
                    .thenReturn(UserScopeRoleSnapshot.empty());

            assertThat(resolver.canView(POST_ID, AUTHOR_ID)).isTrue();
        }

        @Test
        @DisplayName("DRAFT + PUBLIC: 第三者は不可視")
        void draft_othersDenied() {
            BlogPostVisibilityProjection p = projection(
                    POST_ID, TEAM_ID, null, Visibility.PUBLIC, PostStatus.DRAFT);
            when(blogPostRepository.findVisibilityProjectionsByIdIn(any()))
                    .thenReturn(List.of(p));
            when(membershipBatchQueryService.snapshotForUser(any(), any(), any()))
                    .thenReturn(UserScopeRoleSnapshot.empty());

            assertThat(resolver.canView(POST_ID, VIEWER_ID)).isFalse();
        }

        @Test
        @DisplayName("PENDING_REVIEW は DRAFT 扱い (作成者のみ可視)")
        void pendingReview_authorOnly() {
            BlogPostVisibilityProjection p = projection(
                    POST_ID, TEAM_ID, null, Visibility.PUBLIC, PostStatus.PENDING_REVIEW);
            when(blogPostRepository.findVisibilityProjectionsByIdIn(any()))
                    .thenReturn(List.of(p));
            when(membershipBatchQueryService.snapshotForUser(any(), any(), any()))
                    .thenReturn(UserScopeRoleSnapshot.empty());

            assertThat(resolver.canView(POST_ID, AUTHOR_ID)).isTrue();
            assertThat(resolver.canView(POST_ID, VIEWER_ID)).isFalse();
        }

        @Test
        @DisplayName("REJECTED は DRAFT 扱い (作成者のみ可視)")
        void rejected_authorOnly() {
            BlogPostVisibilityProjection p = projection(
                    POST_ID, TEAM_ID, null, Visibility.PUBLIC, PostStatus.REJECTED);
            when(blogPostRepository.findVisibilityProjectionsByIdIn(any()))
                    .thenReturn(List.of(p));
            when(membershipBatchQueryService.snapshotForUser(any(), any(), any()))
                    .thenReturn(UserScopeRoleSnapshot.empty());

            assertThat(resolver.canView(POST_ID, AUTHOR_ID)).isTrue();
        }

        @Test
        @DisplayName("ARCHIVED は SystemAdmin 単独には見えない（著者でも所属を離れていれば不可視）")
        void archived_systemAdminDenied() {
            BlogPostVisibilityProjection p = projection(
                    POST_ID, TEAM_ID, null, Visibility.PUBLIC, PostStatus.ARCHIVED);
            when(blogPostRepository.findVisibilityProjectionsByIdIn(any()))
                    .thenReturn(List.of(p));
            // 作成者でも不可視
            when(membershipBatchQueryService.snapshotForUser(any(), any(), any()))
                    .thenReturn(UserScopeRoleSnapshot.empty());
            assertThat(resolver.canView(POST_ID, AUTHOR_ID)).isFalse();

            // SystemAdmin 単独も不可視
            when(membershipBatchQueryService.snapshotForUser(any(), any(), any()))
                    .thenReturn(new UserScopeRoleSnapshot(true, java.util.Map.of(), java.util.Map.of(), java.util.Set.of(), java.util.Set.of()));
            assertThat(resolver.canView(POST_ID, ADMIN_ID)).isFalse();
        }
    }

    // ========================================================================
    // filterAccessible — バッチ判定
    // ========================================================================

    @Nested
    @DisplayName("filterAccessible — バッチ判定")
    class BatchFilter {

        @Test
        @DisplayName("PUBLIC と MEMBERS_ONLY 混在 → メンバーは PUBLIC + MEMBERS_ONLY 両方可視")
        void mixedVisibility_member() {
            BlogPostVisibilityProjection p1 = projection(
                    1L, TEAM_ID, null, Visibility.PUBLIC, PostStatus.PUBLISHED);
            BlogPostVisibilityProjection p2 = projection(
                    2L, TEAM_ID, null, Visibility.MEMBERS_ONLY, PostStatus.PUBLISHED);
            BlogPostVisibilityProjection p3 = projection(
                    3L, TEAM_ID, null, Visibility.PRIVATE, PostStatus.PUBLISHED);
            when(blogPostRepository.findVisibilityProjectionsByIdIn(any()))
                    .thenReturn(List.of(p1, p2, p3));
            when(membershipBatchQueryService.snapshotForUser(any(), any(), any()))
                    .thenReturn(new UserScopeRoleSnapshot(
                            false,
                            Map.of(new ScopeKey("TEAM", TEAM_ID), "MEMBER"),
                            Map.of(), Set.of(), Set.of()));

            when(paymentGateService.checkAccessBatch(eq("POST"), any(), eq(VIEWER_ID), any(Map.class)))
                    .thenReturn(Map.of(1L, new GateCheckResponse(true, false, List.of()),
                            2L, new GateCheckResponse(true, false, List.of()),
                            3L, new GateCheckResponse(false, true, List.of())));
            Set<Long> result = resolver.filterAccessible(List.of(1L, 2L, 3L), VIEWER_ID);
            assertThat(result).containsExactlyInAnyOrder(1L, 2L);
        }
    }

    // ========================================================================
    // F08.9 P4b — CUSTOM visibility（ペイウォール）判定
    // ========================================================================

    @Nested
    @DisplayName("F08.9 P4b — CUSTOM visibility（ペイウォール）判定")
    class PaywallEvaluateCustom {

        private static final Long GATE_POST_ID = 99L;

        private BlogPostVisibilityProjection customProjection() {
            return BlogPostVisibilityProjection.of(
                    GATE_POST_ID, TEAM_ID, null, AUTHOR_ID, null,
                    Visibility.CUSTOM, PostStatus.PUBLISHED, null);
        }

        private BlogPostVisibilityProjection publicProjection() {
            return BlogPostVisibilityProjection.of(
                    GATE_POST_ID, TEAM_ID, null, AUTHOR_ID, null,
                    Visibility.PUBLIC, PostStatus.PUBLISHED, null);
        }

        @Test
        @DisplayName("PUBLICでも未払いゲートは独立軸としてLOCKED相当（一覧には残る）")
        void publicVisibility_unpaidGate_remainsVisibleAsLocked() {
            when(blogPostRepository.findVisibilityProjectionsByIdIn(any()))
                    .thenReturn(List.of(publicProjection()));
            when(membershipBatchQueryService.snapshotForUser(any(), any(), any()))
                    .thenReturn(UserScopeRoleSnapshot.empty());
when(paymentGateService.checkAccessBatch(eq("POST"), any(), eq(VIEWER_ID), any(Map.class)))
                    .thenReturn(Map.of(GATE_POST_ID, new GateCheckResponse(false, false, List.of())));

            assertThat(resolver.canView(GATE_POST_ID, VIEWER_ID)).isTrue();
        }

        @Test
        @DisplayName("MEMBERS_ONLYでも未充足titleHiddenゲートはHIDDEN相当で除外")
        void membersVisibility_hiddenGate_isExcluded() {
            BlogPostVisibilityProjection members = BlogPostVisibilityProjection.of(
                    GATE_POST_ID, TEAM_ID, null, AUTHOR_ID, null,
                    Visibility.MEMBERS_ONLY, PostStatus.PUBLISHED, null);
            when(blogPostRepository.findVisibilityProjectionsByIdIn(any())).thenReturn(List.of(members));
            when(membershipBatchQueryService.snapshotForUser(any(), any(), any()))
                    .thenReturn(UserScopeRoleSnapshot.empty());
when(paymentGateService.checkAccessBatch(eq("POST"), any(), eq(VIEWER_ID), any(Map.class)))
                    .thenReturn(Map.of(GATE_POST_ID, new GateCheckResponse(false, true, List.of())));

            assertThat(resolver.canView(GATE_POST_ID, VIEWER_ID)).isFalse();
        }

        @Test
        @DisplayName("対象scope ADMINは課金ゲートをバイパスするがDEPUTY_ADMINは不可")
        void onlyExactAdminBypassesGate() {
            when(blogPostRepository.findVisibilityProjectionsByIdIn(any()))
                    .thenReturn(List.of(publicProjection()));
            ScopeKey scope = new ScopeKey("TEAM", TEAM_ID);
            when(paymentGateService.checkAccessBatch(eq("POST"), any(), eq(VIEWER_ID), any(Map.class)))
                    .thenReturn(Map.of(GATE_POST_ID, new GateCheckResponse(false, true, List.of())));

            when(membershipBatchQueryService.snapshotForUser(any(), any(), any()))
                    .thenReturn(new UserScopeRoleSnapshot(false, Map.of(scope, "ADMIN"),
                            Map.of(), Set.of(), Set.of()));
            assertThat(resolver.canView(GATE_POST_ID, VIEWER_ID)).isTrue();

            when(membershipBatchQueryService.snapshotForUser(any(), any(), any()))
                    .thenReturn(new UserScopeRoleSnapshot(false, Map.of(scope, "DEPUTY_ADMIN"),
                            Map.of(), Set.of(), Set.of()));
            assertThat(resolver.canView(GATE_POST_ID, VIEWER_ID)).isFalse();
        }

        @Test
        @DisplayName("ペイウォールあり + 支払い済み → 閲覧可")
        void paywall_paid_accessible() {
            when(blogPostRepository.findVisibilityProjectionsByIdIn(any()))
                    .thenReturn(List.of(customProjection()));
            when(membershipBatchQueryService.snapshotForUser(any(), any(), any()))
                    .thenReturn(UserScopeRoleSnapshot.empty());
            // ゲートあり・支払い済み → accessible=true
when(paymentGateService.checkAccess(eq("POST"), eq(GATE_POST_ID), eq(VIEWER_ID), any(ContentGateTarget.class)))
                    .thenReturn(new GateCheckResponse(true, false, List.of()));

            assertThat(resolver.canView(GATE_POST_ID, VIEWER_ID)).isTrue();
        }

        @Test
        @DisplayName("ペイウォールあり + 未払い → 閲覧不可")
        void paywall_unpaid_denied() {
            when(blogPostRepository.findVisibilityProjectionsByIdIn(any()))
                    .thenReturn(List.of(customProjection()));
            when(membershipBatchQueryService.snapshotForUser(any(), any(), any()))
                    .thenReturn(UserScopeRoleSnapshot.empty());
            // ゲートあり・未払い → accessible=false
when(paymentGateService.checkAccess(eq("POST"), eq(GATE_POST_ID), eq(VIEWER_ID), any(ContentGateTarget.class)))
                    .thenReturn(new GateCheckResponse(false, false, List.of()));

            assertThat(resolver.canView(GATE_POST_ID, VIEWER_ID)).isFalse();
        }

        @Test
        @DisplayName("ペイウォールなし（ゲートなし）→ accessible=true → 閲覧可")
        void paywall_noGate_accessible() {
            when(blogPostRepository.findVisibilityProjectionsByIdIn(any()))
                    .thenReturn(List.of(customProjection()));
            when(membershipBatchQueryService.snapshotForUser(any(), any(), any()))
                    .thenReturn(UserScopeRoleSnapshot.empty());
            // ゲートなし → accessible=true（PaymentGateService 設計: ゲートなし = 誰でも閲覧可）
when(paymentGateService.checkAccess(eq("POST"), eq(GATE_POST_ID), eq(VIEWER_ID), any(ContentGateTarget.class)))
                    .thenReturn(new GateCheckResponse(true, false, List.of()));

            assertThat(resolver.canView(GATE_POST_ID, VIEWER_ID)).isTrue();
        }

        @Test
        @DisplayName("viewerUserId == null（未認証）→ fail-closed → 閲覧不可")
        void paywall_anonymousViewer_denied() {
            when(blogPostRepository.findVisibilityProjectionsByIdIn(any()))
                    .thenReturn(List.of(customProjection()));
            when(membershipBatchQueryService.snapshotForUser(any(), any(), any()))
                    .thenReturn(UserScopeRoleSnapshot.empty());
            // 未認証 → evaluateCustom が false を返すため PaymentGateService は呼ばれない

            assertThat(resolver.canView(GATE_POST_ID, null)).isFalse();
        }

        @Test
        @DisplayName("SystemAdmin 単独も CUSTOM は課金結果に従う（未払いは閲覧不可）")
        void paywall_systemAdmin_followsGateResult() {
            when(blogPostRepository.findVisibilityProjectionsByIdIn(any()))
                    .thenReturn(List.of(customProjection()));
            when(membershipBatchQueryService.snapshotForUser(any(), any(), any()))
                    .thenReturn(new UserScopeRoleSnapshot(true, java.util.Map.of(), java.util.Map.of(), java.util.Set.of(), java.util.Set.of()));
            // 戦役 Z-A PR4: 運営アカウントも evaluateCustom に到達し、未払いなら課金結果どおり不可視
            when(paymentGateService.checkAccess(eq("POST"), eq(GATE_POST_ID), eq(ADMIN_ID), any(ContentGateTarget.class)))
                    .thenReturn(new GateCheckResponse(false, false, List.of()));

            assertThat(resolver.canView(GATE_POST_ID, ADMIN_ID)).isFalse();
        }
    }

    // ========================================================================
    // decide — DenyReason の分類
    // ========================================================================

    @Nested
    @DisplayName("decide — DenyReason 分類")
    class DecideClassification {

        @Test
        @DisplayName("実存しない ID は NOT_FOUND")
        void notFound() {
            when(blogPostRepository.findVisibilityProjectionsByIdIn(any()))
                    .thenReturn(List.of());

            VisibilityDecision decision = resolver.decide(POST_ID, VIEWER_ID);
            assertThat(decision.allowed()).isFalse();
            assertThat(decision.denyReason()).isEqualTo(DenyReason.NOT_FOUND);
        }

        @Test
        @DisplayName("PRIVATE 不可視 → NOT_OWNER")
        void privateDeniedNotOwner() {
            BlogPostVisibilityProjection p = projection(
                    POST_ID, null, null, Visibility.PRIVATE, PostStatus.PUBLISHED);
            when(blogPostRepository.findVisibilityProjectionsByIdIn(any()))
                    .thenReturn(List.of(p));
            when(membershipBatchQueryService.snapshotForUser(any(), any(), any()))
                    .thenReturn(UserScopeRoleSnapshot.empty());

            VisibilityDecision decision = resolver.decide(POST_ID, VIEWER_ID);
            assertThat(decision.allowed()).isFalse();
            assertThat(decision.denyReason()).isEqualTo(DenyReason.NOT_OWNER);
            assertThat(decision.resolvedLevel()).isEqualTo(StandardVisibility.PRIVATE);
        }

        @Test
        @DisplayName("MEMBERS_ONLY 非メンバー → NOT_A_MEMBER")
        void membersOnlyNotMember() {
            BlogPostVisibilityProjection p = projection(
                    POST_ID, TEAM_ID, null, Visibility.MEMBERS_ONLY, PostStatus.PUBLISHED);
            when(blogPostRepository.findVisibilityProjectionsByIdIn(any()))
                    .thenReturn(List.of(p));
            when(membershipBatchQueryService.snapshotForUser(any(), any(), any()))
                    .thenReturn(UserScopeRoleSnapshot.empty());

            VisibilityDecision decision = resolver.decide(POST_ID, VIEWER_ID);
            assertThat(decision.allowed()).isFalse();
            assertThat(decision.denyReason()).isEqualTo(DenyReason.NOT_A_MEMBER);
            // W2: cms.MEMBERS_ONLY は正準ラダー MEMBERS_AND_ABOVE（内輪=応援者除外）へ写像
            assertThat(decision.resolvedLevel()).isEqualTo(StandardVisibility.MEMBERS_AND_ABOVE);
        }

        @Test
        @DisplayName("allow 時の Decision に resolvedLevel が載る")
        void allowedDecisionResolvedLevel() {
            BlogPostVisibilityProjection p = projection(
                    POST_ID, TEAM_ID, null, Visibility.MEMBERS_ONLY, PostStatus.PUBLISHED);
            when(blogPostRepository.findVisibilityProjectionsByIdIn(any()))
                    .thenReturn(List.of(p));
            when(membershipBatchQueryService.snapshotForUser(any(), any(), any()))
                    .thenReturn(new UserScopeRoleSnapshot(
                            false,
                            Map.of(new ScopeKey("TEAM", TEAM_ID), "MEMBER"),
                            Map.of(), Set.of(), Set.of()));
            when(paymentGateService.checkAccessBatch(eq("POST"), any(), eq(VIEWER_ID), any(Map.class)))
                    .thenReturn(Map.of(POST_ID, new GateCheckResponse(true, false, List.of())));

            VisibilityDecision decision = resolver.decide(POST_ID, VIEWER_ID);
            assertThat(decision.allowed()).isTrue();
            // W2: cms.MEMBERS_ONLY は正準ラダー MEMBERS_AND_ABOVE（内輪=応援者除外）へ写像
            assertThat(decision.resolvedLevel()).isEqualTo(StandardVisibility.MEMBERS_AND_ABOVE);
        }
    }
}
