package com.mannschaft.app.common.visibility;

import com.mannschaft.app.auth.service.AuditLogService;
import com.mannschaft.app.visibility.service.VisibilityTemplateEvaluator;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * {@link AbstractContentVisibilityResolver} の単体テスト。
 *
 * <p>F00 Phase A-1c — Resolver 共通テンプレートの判定パイプライン
 * （SystemAdmin 高速パス・status ガード・親 ORG 連鎖・各 StandardVisibility 値・
 * 監査ログ・メトリクス）を、サブクラスのモック実装を使って網羅的に検証する。</p>
 *
 * <p>サブクラス {@link FakeResolver} は本テスト内に閉じた最小実装で、
 * loadProjections / toStandard / toContentStatus / evaluateCustom を
 * フィールドで差し替え可能にしてある。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("AbstractContentVisibilityResolver — Resolver 共通テンプレート")
class AbstractContentVisibilityResolverTest {

    private static final ReferenceType REF_TYPE = ReferenceType.BLOG_POST;

    @Mock
    private MembershipBatchQueryService membershipBatchQueryService;

    @Mock
    private VisibilityTemplateEvaluator templateEvaluator;

    @Mock
    private FollowBatchService followBatchService;

    @Mock
    private AuditLogService auditLogService;

    private VisibilityMetrics visibilityMetrics;
    private MeterRegistry meterRegistry;

    private FakeResolver resolver;

    @BeforeEach
    void setUp() {
        meterRegistry = new SimpleMeterRegistry();
        visibilityMetrics = new VisibilityMetrics(meterRegistry);
        resolver = new FakeResolver(
                membershipBatchQueryService,
                templateEvaluator,
                visibilityMetrics,
                followBatchService,
                auditLogService);
    }

    // ========================================================================
    // canView / filterAccessible 入口
    // ========================================================================

    @Nested
    @DisplayName("入口ガード — null/空入力")
    class EntryGuard {

        @Test
        @DisplayName("contentId=null の canView は false を返し DB アクセスしない")
        void canView_nullId_false() {
            assertThat(resolver.canView(null, 1L)).isFalse();
            verifyNoInteractions(membershipBatchQueryService);
        }

        @Test
        @DisplayName("空コレクションの filterAccessible は空 Set を返し DB アクセスしない")
        void filterAccessible_empty_emptySet() {
            assertThat(resolver.filterAccessible(List.of(), 1L)).isEmpty();
            verifyNoInteractions(membershipBatchQueryService);
        }

        @Test
        @DisplayName("loadProjections が空を返したら空 Set（IDOR 防止）")
        void filterAccessible_noProjection_empty() {
            resolver.projections = List.of();
            Set<Long> result = resolver.filterAccessible(List.of(1L, 2L), 1L);
            assertThat(result).isEmpty();
            verifyNoInteractions(membershipBatchQueryService);
        }

        @Test
        @DisplayName("assertCanViewDelegated は委任ロールが null・空白なら判定前に拒否し DB アクセスしない")
        void assertCanViewDelegated_blankRole_rejectedBeforeEvaluation() {
            for (String role : new String[] {null, "", "   "}) {
                org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> resolver.assertCanViewDelegated(1L, 1L, role))
                        .isInstanceOf(IllegalArgumentException.class);
            }
            verifyNoInteractions(membershipBatchQueryService);
        }
    }

    // ========================================================================
    // SystemAdmin 高速パス（§15 D-13）
    // ========================================================================

    @Nested
    @DisplayName("SystemAdmin 高速パスの撤去（§15 D-13・戦役 Z-A PR4）")
    class SystemAdminFastPath {

        @Test
        @DisplayName("SystemAdmin 単独は PUBLISHED でも非所属と同じ（PRIVATE は不可視）")
        void sysAdmin_published_private_denied() {
            FakeProjection p = projection(1L, "TEAM", 100L, 999L, FakeVisibility.PRIVATE);
            resolver.projections = List.of(p);
            when(membershipBatchQueryService.snapshotForUser(eq(1L), anySet(), anySet()))
                    .thenReturn(new UserScopeRoleSnapshot(true, java.util.Map.of(), java.util.Map.of(), java.util.Set.of(), java.util.Set.of()));

            Set<Long> result = resolver.filterAccessible(List.of(1L), 1L);
            assertThat(result).isEmpty();
        }

        @Test
        @DisplayName("SystemAdmin でも DELETED は不可視（fail-closed）")
        void sysAdmin_deleted_blocked() {
            FakeProjection p = projection(1L, "TEAM", 100L, 999L, FakeVisibility.PUBLIC);
            resolver.projections = List.of(p);
            resolver.statusOverride = ContentStatus.DELETED;
            when(membershipBatchQueryService.snapshotForUser(any(), anySet(), anySet()))
                    .thenReturn(new UserScopeRoleSnapshot(true, java.util.Map.of(), java.util.Map.of(), java.util.Set.of(), java.util.Set.of()));

            assertThat(resolver.filterAccessible(List.of(1L), 1L)).isEmpty();
        }

        @Test
        @DisplayName("SystemAdmin 単独は ARCHIVED も見られない（著者でも所属中でも DEPUTY_ADMIN 以上でもない）")
        void sysAdmin_archived_denied() {
            FakeProjection p = projection(1L, "TEAM", 100L, 999L, FakeVisibility.PUBLIC);
            resolver.projections = List.of(p);
            resolver.statusOverride = ContentStatus.ARCHIVED;
            when(membershipBatchQueryService.snapshotForUser(any(), anySet(), anySet()))
                    .thenReturn(new UserScopeRoleSnapshot(true, java.util.Map.of(), java.util.Map.of(), java.util.Set.of(), java.util.Set.of()));

            assertThat(resolver.filterAccessible(List.of(1L), 1L)).isEmpty();
        }
    }

    // ========================================================================
    // status ガード（§7.5）
    // ========================================================================

    @Nested
    @DisplayName("status ガード（§7.5）")
    class StatusGuard {

        @Test
        @DisplayName("ARCHIVED は著者（所属中）と DEPUTY_ADMIN 以上以外には不可視")
        void archived_blocked_for_non_admin() {
            FakeProjection p = projection(1L, "TEAM", 100L, 999L, FakeVisibility.PUBLIC);
            resolver.projections = List.of(p);
            resolver.statusOverride = ContentStatus.ARCHIVED;
            when(membershipBatchQueryService.snapshotForUser(any(), anySet(), anySet()))
                    .thenReturn(UserScopeRoleSnapshot.empty());

            assertThat(resolver.filterAccessible(List.of(1L), 5L)).isEmpty();
        }

        @Test
        @DisplayName("DRAFT は作成者本人のみ可視")
        void draft_visible_only_to_author() {
            FakeProjection p = projection(1L, "TEAM", 100L, 999L, FakeVisibility.PUBLIC);
            resolver.projections = List.of(p);
            resolver.statusOverride = ContentStatus.DRAFT;
            when(membershipBatchQueryService.snapshotForUser(any(), anySet(), anySet()))
                    .thenReturn(UserScopeRoleSnapshot.empty());

            assertThat(resolver.filterAccessible(List.of(1L), 999L)).containsExactly(1L);
            assertThat(resolver.filterAccessible(List.of(1L), 5L)).isEmpty();
        }

        @Test
        @DisplayName("SCHEDULED は作成者本人のみ可視（SystemAdmin に特権は無い）")
        void scheduled_author_only_sysadmin_denied() {
            FakeProjection p = projection(1L, "TEAM", 100L, 999L, FakeVisibility.PUBLIC);
            resolver.projections = List.of(p);
            resolver.statusOverride = ContentStatus.SCHEDULED;
            when(membershipBatchQueryService.snapshotForUser(any(), anySet(), anySet()))
                    .thenReturn(UserScopeRoleSnapshot.empty());

            assertThat(resolver.filterAccessible(List.of(1L), 999L)).containsExactly(1L);
            assertThat(resolver.filterAccessible(List.of(1L), 5L)).isEmpty();
        }

        @Test
        @DisplayName("DELETED は誰も可視ではない（未認証含む）")
        void deleted_invisible_to_all() {
            FakeProjection p = projection(1L, "TEAM", 100L, 999L, FakeVisibility.PUBLIC);
            resolver.projections = List.of(p);
            resolver.statusOverride = ContentStatus.DELETED;
            when(membershipBatchQueryService.snapshotForUser(any(), anySet(), anySet()))
                    .thenReturn(UserScopeRoleSnapshot.empty());

            assertThat(resolver.filterAccessible(List.of(1L), 999L)).isEmpty();
            assertThat(resolver.filterAccessible(List.of(1L), null)).isEmpty();
        }
    }

    // ========================================================================
    // visibility 評価（§5.1 / §11.6）
    // ========================================================================

    @Nested
    @DisplayName("visibility 評価")
    class VisibilityEvaluation {

        @Test
        @DisplayName("PUBLIC は未認証でも可視")
        void publicVisibility_anon() {
            FakeProjection p = projection(1L, "TEAM", 100L, 999L, FakeVisibility.PUBLIC);
            resolver.projections = List.of(p);
            when(membershipBatchQueryService.snapshotForUser(isNull(), anySet(), anySet()))
                    .thenReturn(UserScopeRoleSnapshot.empty());

            assertThat(resolver.filterAccessible(List.of(1L), null)).containsExactly(1L);
        }

        @Test
        @DisplayName("SUPPORTERS_AND_ABOVE は SUPPORTER 以上のみ可視")
        void supportersAndAbove() {
            FakeProjection p = projection(1L, "TEAM", 100L, 999L,
                    FakeVisibility.SUPPORTERS_AND_ABOVE);
            resolver.projections = List.of(p);
            ScopeKey scope = new ScopeKey("TEAM", 100L);
            when(membershipBatchQueryService.snapshotForUser(eq(5L), anySet(), anySet()))
                    .thenReturn(new UserScopeRoleSnapshot(false,
                            Map.of(scope, "SUPPORTER"), Map.of(), Set.of(), Set.of()));
            when(membershipBatchQueryService.snapshotForUser(eq(6L), anySet(), anySet()))
                    .thenReturn(new UserScopeRoleSnapshot(false,
                            Map.of(scope, "GUEST"), Map.of(), Set.of(), Set.of()));

            assertThat(resolver.filterAccessible(List.of(1L), 5L)).containsExactly(1L);
            assertThat(resolver.filterAccessible(List.of(1L), 6L)).isEmpty();
        }

        // ====================================================================
        // 新ラダー 3 値（MEMBERS_AND_ABOVE / ADMINS_AND_ABOVE /
        //            SCOPE_AFFILIATED）。判定は §5.1 新ラダー準拠。
        // 旧 MEMBERS_ONLY = SCOPE_AFFILIATED、旧 ADMINS_ONLY = ADMINS_AND_ABOVE
        // と同一挙動（W6 Contract で旧値撤去）。
        // ====================================================================

        @Test
        @DisplayName("MEMBERS_AND_ABOVE は MEMBER 以上のみ可視・SUPPORTER/GUEST は不可視")
        void membersAndAbove() {
            FakeProjection p = projection(1L, "TEAM", 100L, 999L,
                    FakeVisibility.MEMBERS_AND_ABOVE);
            resolver.projections = List.of(p);
            ScopeKey scope = new ScopeKey("TEAM", 100L);
            // MEMBER / DEPUTY_ADMIN / ADMIN は可視
            when(membershipBatchQueryService.snapshotForUser(eq(4L), anySet(), anySet()))
                    .thenReturn(new UserScopeRoleSnapshot(false,
                            Map.of(scope, "ADMIN"), Map.of(), Set.of(), Set.of()));
            when(membershipBatchQueryService.snapshotForUser(eq(3L), anySet(), anySet()))
                    .thenReturn(new UserScopeRoleSnapshot(false,
                            Map.of(scope, "DEPUTY_ADMIN"), Map.of(), Set.of(), Set.of()));
            when(membershipBatchQueryService.snapshotForUser(eq(5L), anySet(), anySet()))
                    .thenReturn(new UserScopeRoleSnapshot(false,
                            Map.of(scope, "MEMBER"), Map.of(), Set.of(), Set.of()));
            // SUPPORTER は不可視（旧 MEMBERS_ONLY との差分）
            when(membershipBatchQueryService.snapshotForUser(eq(6L), anySet(), anySet()))
                    .thenReturn(new UserScopeRoleSnapshot(false,
                            Map.of(scope, "SUPPORTER"), Map.of(), Set.of(), Set.of()));
            // GUEST は不可視
            when(membershipBatchQueryService.snapshotForUser(eq(7L), anySet(), anySet()))
                    .thenReturn(new UserScopeRoleSnapshot(false,
                            Map.of(scope, "GUEST"), Map.of(), Set.of(), Set.of()));
            // 非所属は不可視
            when(membershipBatchQueryService.snapshotForUser(eq(8L), anySet(), anySet()))
                    .thenReturn(UserScopeRoleSnapshot.empty());

            assertThat(resolver.filterAccessible(List.of(1L), 4L)).containsExactly(1L);
            assertThat(resolver.filterAccessible(List.of(1L), 3L)).containsExactly(1L);
            assertThat(resolver.filterAccessible(List.of(1L), 5L)).containsExactly(1L);
            assertThat(resolver.filterAccessible(List.of(1L), 6L)).isEmpty();
            assertThat(resolver.filterAccessible(List.of(1L), 7L)).isEmpty();
            assertThat(resolver.filterAccessible(List.of(1L), 8L)).isEmpty();
        }

        @Test
        @DisplayName("ADMINS_AND_ABOVE は hasRoleOrAbove(ADMIN) と同等（ADMIN 可視・MEMBER 不可視。旧 ADMINS_ONLY と同挙動）")
        void adminsAndAbove() {
            FakeProjection p = projection(1L, "TEAM", 100L, 999L,
                    FakeVisibility.ADMINS_AND_ABOVE);
            resolver.projections = List.of(p);
            ScopeKey scope = new ScopeKey("TEAM", 100L);
            // ADMIN は可視
            when(membershipBatchQueryService.snapshotForUser(eq(2L), anySet(), anySet()))
                    .thenReturn(new UserScopeRoleSnapshot(false,
                            Map.of(scope, "ADMIN"), Map.of(), Set.of(), Set.of()));
            // MEMBER は不可視
            when(membershipBatchQueryService.snapshotForUser(eq(5L), anySet(), anySet()))
                    .thenReturn(new UserScopeRoleSnapshot(false,
                            Map.of(scope, "MEMBER"), Map.of(), Set.of(), Set.of()));
            // SystemAdmin 単独は高速パスが無いので不可視（戦役 Z-A PR4）
            when(membershipBatchQueryService.snapshotForUser(eq(1L), anySet(), anySet()))
                    .thenReturn(new UserScopeRoleSnapshot(true, java.util.Map.of(), java.util.Map.of(), java.util.Set.of(), java.util.Set.of()));

            assertThat(resolver.filterAccessible(List.of(1L), 2L)).containsExactly(1L);
            assertThat(resolver.filterAccessible(List.of(1L), 5L)).isEmpty();
            assertThat(resolver.filterAccessible(List.of(1L), 1L)).isEmpty();
        }

        @Test
        @DisplayName("CMP-017b: ADMINS_AND_ABOVE は DEPUTY_ADMIN を弾く（設計書の『ADMIN/DEPUTY_ADMIN 包含』は誤記だった）")
        void adminsAndAbove_はDEPUTY_ADMINを弾く() {
            FakeProjection p = projection(1L, "TEAM", 100L, 999L,
                    FakeVisibility.ADMINS_AND_ABOVE);
            resolver.projections = List.of(p);
            ScopeKey scope = new ScopeKey("TEAM", 100L);
            when(membershipBatchQueryService.snapshotForUser(eq(3L), anySet(), anySet()))
                    .thenReturn(new UserScopeRoleSnapshot(false,
                            Map.of(scope, "DEPUTY_ADMIN"), Map.of(), Set.of(), Set.of()));

            // priority(DEPUTY_ADMIN)=3 <= priority(ADMIN)=2 は偽 → 不可視
            assertThat(resolver.filterAccessible(List.of(1L), 3L)).isEmpty();
        }

        @Test
        @DisplayName("CMP-017b: DEPUTY_ADMINS_AND_ABOVE は ADMIN/DEPUTY_ADMIN 可視・MEMBER 以下は不可視")
        void deputyAdminsAndAbove() {
            FakeProjection p = projection(1L, "TEAM", 100L, 999L,
                    FakeVisibility.DEPUTY_ADMINS_AND_ABOVE);
            resolver.projections = List.of(p);
            ScopeKey scope = new ScopeKey("TEAM", 100L);
            // ADMIN(2) / DEPUTY_ADMIN(3) は可視
            when(membershipBatchQueryService.snapshotForUser(eq(2L), anySet(), anySet()))
                    .thenReturn(new UserScopeRoleSnapshot(false,
                            Map.of(scope, "ADMIN"), Map.of(), Set.of(), Set.of()));
            when(membershipBatchQueryService.snapshotForUser(eq(3L), anySet(), anySet()))
                    .thenReturn(new UserScopeRoleSnapshot(false,
                            Map.of(scope, "DEPUTY_ADMIN"), Map.of(), Set.of(), Set.of()));
            // MEMBER(4) / SUPPORTER(5) は不可視
            when(membershipBatchQueryService.snapshotForUser(eq(4L), anySet(), anySet()))
                    .thenReturn(new UserScopeRoleSnapshot(false,
                            Map.of(scope, "MEMBER"), Map.of(), Set.of(), Set.of()));
            when(membershipBatchQueryService.snapshotForUser(eq(5L), anySet(), anySet()))
                    .thenReturn(new UserScopeRoleSnapshot(false,
                            Map.of(scope, "SUPPORTER"), Map.of(), Set.of(), Set.of()));
            // SystemAdmin 単独は高速パスが無いので不可視（戦役 Z-A PR4）
            when(membershipBatchQueryService.snapshotForUser(eq(1L), anySet(), anySet()))
                    .thenReturn(new UserScopeRoleSnapshot(true, java.util.Map.of(), java.util.Map.of(), java.util.Set.of(), java.util.Set.of()));

            assertThat(resolver.filterAccessible(List.of(1L), 2L)).containsExactly(1L);
            assertThat(resolver.filterAccessible(List.of(1L), 3L)).containsExactly(1L);
            assertThat(resolver.filterAccessible(List.of(1L), 4L)).isEmpty();
            assertThat(resolver.filterAccessible(List.of(1L), 5L)).isEmpty();
            assertThat(resolver.filterAccessible(List.of(1L), 1L)).isEmpty();
        }

        @Test
        @DisplayName("CMP-017b: DEPUTY_ADMINS_AND_ABOVE の deny は閾値軸として INSUFFICIENT_ROLE / NOT_A_MEMBER に分類される")
        void deputyAdminsAndAbove_denyReason分類() {
            FakeProjection p = projection(1L, "TEAM", 100L, 999L,
                    FakeVisibility.DEPUTY_ADMINS_AND_ABOVE);
            resolver.projections = List.of(p);
            ScopeKey scope = new ScopeKey("TEAM", 100L);
            // スコープに居るが役職不足 → INSUFFICIENT_ROLE
            when(membershipBatchQueryService.snapshotForUser(eq(4L), anySet(), anySet()))
                    .thenReturn(new UserScopeRoleSnapshot(false,
                            Map.of(scope, "MEMBER"), Map.of(), Set.of(), Set.of()));
            // 非所属 → NOT_A_MEMBER
            when(membershipBatchQueryService.snapshotForUser(eq(9L), anySet(), anySet()))
                    .thenReturn(new UserScopeRoleSnapshot(false,
                            Map.of(), Map.of(), Set.of(), Set.of()));

            VisibilityDecision insufficient = resolver.decide(1L, 4L);
            assertThat(insufficient.allowed()).isFalse();
            assertThat(insufficient.denyReason()).isEqualTo(DenyReason.INSUFFICIENT_ROLE);
            assertThat(insufficient.resolvedLevel())
                    .isEqualTo(StandardVisibility.DEPUTY_ADMINS_AND_ABOVE);

            VisibilityDecision notMember = resolver.decide(1L, 9L);
            assertThat(notMember.denyReason()).isEqualTo(DenyReason.NOT_A_MEMBER);
        }

        @Test
        @DisplayName("SCOPE_AFFILIATED は所属者なら SUPPORTER/GUEST も可視・JOBBER 並行ロールは不可視（旧 MEMBERS_ONLY と同挙動）")
        void scopeAffiliated() {
            FakeProjection p = projection(1L, "TEAM", 100L, 999L,
                    FakeVisibility.SCOPE_AFFILIATED);
            resolver.projections = List.of(p);
            ScopeKey scope = new ScopeKey("TEAM", 100L);
            // SUPPORTER は可視
            when(membershipBatchQueryService.snapshotForUser(eq(5L), anySet(), anySet()))
                    .thenReturn(new UserScopeRoleSnapshot(false,
                            Map.of(scope, "SUPPORTER"), Map.of(), Set.of(), Set.of()));
            // GUEST（登録ロール）は可視
            when(membershipBatchQueryService.snapshotForUser(eq(6L), anySet(), anySet()))
                    .thenReturn(new UserScopeRoleSnapshot(false,
                            Map.of(scope, "GUEST"), Map.of(), Set.of(), Set.of()));
            // JOBBER 等の並行ロール（RolePriority 未登録）は不可視
            when(membershipBatchQueryService.snapshotForUser(eq(7L), anySet(), anySet()))
                    .thenReturn(new UserScopeRoleSnapshot(false,
                            Map.of(scope, "JOBBER"), Map.of(), Set.of(), Set.of()));
            // 非所属は不可視
            when(membershipBatchQueryService.snapshotForUser(eq(8L), anySet(), anySet()))
                    .thenReturn(UserScopeRoleSnapshot.empty());

            assertThat(resolver.filterAccessible(List.of(1L), 5L)).containsExactly(1L);
            assertThat(resolver.filterAccessible(List.of(1L), 6L)).containsExactly(1L);
            assertThat(resolver.filterAccessible(List.of(1L), 7L)).isEmpty();
            assertThat(resolver.filterAccessible(List.of(1L), 8L)).isEmpty();
        }

        @Test
        @DisplayName("PRIVATE は作成者本人のみ可視")
        void privateVisibility() {
            FakeProjection p = projection(1L, "TEAM", 100L, 999L, FakeVisibility.PRIVATE);
            resolver.projections = List.of(p);
            when(membershipBatchQueryService.snapshotForUser(any(), anySet(), anySet()))
                    .thenReturn(UserScopeRoleSnapshot.empty());

            assertThat(resolver.filterAccessible(List.of(1L), 999L)).containsExactly(1L);
            assertThat(resolver.filterAccessible(List.of(1L), 5L)).isEmpty();
            assertThat(resolver.filterAccessible(List.of(1L), null)).isEmpty();
        }

        @Test
        @DisplayName("ORGANIZATION_WIDE は親 ORG 所属者のみ可視")
        void organizationWide() {
            FakeProjection p = projection(1L, "TEAM", 100L, 999L,
                    FakeVisibility.ORGANIZATION_WIDE);
            resolver.projections = List.of(p);
            ScopeKey teamScope = new ScopeKey("TEAM", 100L);
            ScopeKey parentOrg = new ScopeKey("ORGANIZATION", 10L);
            when(membershipBatchQueryService.snapshotForUser(eq(5L), anySet(), anySet()))
                    .thenReturn(new UserScopeRoleSnapshot(false, Map.of(),
                            Map.of(teamScope, Set.of(10L)), Set.of(parentOrg), Set.of()));
            when(membershipBatchQueryService.snapshotForUser(eq(6L), anySet(), anySet()))
                    .thenReturn(new UserScopeRoleSnapshot(false, Map.of(),
                            Map.of(teamScope, Set.of(10L)), Set.of(), Set.of()));

            assertThat(resolver.filterAccessible(List.of(1L), 5L)).containsExactly(1L);
            assertThat(resolver.filterAccessible(List.of(1L), 6L)).isEmpty();
        }

        @Test
        @DisplayName("CUSTOM_TEMPLATE は templateEvaluator に委譲")
        void customTemplate() {
            FakeProjection p = projection(1L, "TEAM", 100L, 999L,
                    FakeVisibility.CUSTOM_TEMPLATE);
            p.visibilityTemplateId = 555L;
            resolver.projections = List.of(p);
            when(membershipBatchQueryService.snapshotForUser(any(), anySet(), anySet()))
                    .thenReturn(UserScopeRoleSnapshot.empty());
            when(templateEvaluator.canView(eq(5L), eq(555L), eq(999L))).thenReturn(true);
            when(templateEvaluator.canView(eq(6L), eq(555L), eq(999L))).thenReturn(false);

            assertThat(resolver.filterAccessible(List.of(1L), 5L)).containsExactly(1L);
            assertThat(resolver.filterAccessible(List.of(1L), 6L)).isEmpty();
        }

        @Test
        @DisplayName("CUSTOM_TEMPLATE で templateId が null なら fail-closed")
        void customTemplate_nullId_failClosed() {
            FakeProjection p = projection(1L, "TEAM", 100L, 999L,
                    FakeVisibility.CUSTOM_TEMPLATE);
            p.visibilityTemplateId = null;
            resolver.projections = List.of(p);
            when(membershipBatchQueryService.snapshotForUser(any(), anySet(), anySet()))
                    .thenReturn(UserScopeRoleSnapshot.empty());

            assertThat(resolver.filterAccessible(List.of(1L), 5L)).isEmpty();
            verifyNoInteractions(templateEvaluator);
        }

        @Test
        @DisplayName("FOLLOWERS_ONLY（個人記事）は followBatchService の一括照会に委譲")
        void followersOnly() {
            FakeProjection p = projection(1L, null, null, 999L,
                    FakeVisibility.FOLLOWERS_ONLY);
            resolver.projections = List.of(p);
            when(membershipBatchQueryService.snapshotForUser(any(), anySet(), anySet()))
                    .thenReturn(UserScopeRoleSnapshot.empty());
            when(followBatchService.findReadableAuthorIds(eq(5L), anyCollection())).thenReturn(Set.of(999L));
            when(followBatchService.findReadableAuthorIds(eq(6L), anyCollection())).thenReturn(Set.of());

            assertThat(resolver.filterAccessible(List.of(1L), 5L)).containsExactly(1L);
            assertThat(resolver.filterAccessible(List.of(1L), 6L)).isEmpty();
        }

        @Test
        @DisplayName("FOLLOWERS_ONLY（TEAM 記事）はフォロワーにも拒否され、照会も発行されない")
        void followersOnly_team_closedWithoutQuery() {
            FakeProjection p = projection(1L, "TEAM", 100L, 999L,
                    FakeVisibility.FOLLOWERS_ONLY);
            resolver.projections = List.of(p);
            when(membershipBatchQueryService.snapshotForUser(any(), anySet(), anySet()))
                    .thenReturn(UserScopeRoleSnapshot.empty());

            assertThat(resolver.filterAccessible(List.of(1L), 5L)).isEmpty();
            verifyNoInteractions(followBatchService);
        }

        @Test
        @DisplayName("FOLLOWERS_ONLY で followBatchService が null なら fail-closed")
        void followersOnly_noService_failClosed() {
            FakeProjection p = projection(1L, null, null, 999L,
                    FakeVisibility.FOLLOWERS_ONLY);
            resolver.projections = List.of(p);
            FakeResolver noFollow = new FakeResolver(
                    membershipBatchQueryService, templateEvaluator, visibilityMetrics,
                    null, auditLogService);
            noFollow.projections = List.of(p);
            when(membershipBatchQueryService.snapshotForUser(any(), anySet(), anySet()))
                    .thenReturn(UserScopeRoleSnapshot.empty());

            assertThat(noFollow.filterAccessible(List.of(1L), 5L)).isEmpty();
        }

        @Test
        @DisplayName("CUSTOM は evaluateCustom に委譲し、recordCustomDispatch が呼ばれる")
        void custom_evaluateCustom() {
            FakeProjection p = projection(1L, "TEAM", 100L, 999L, FakeVisibility.CUSTOM);
            resolver.projections = List.of(p);
            resolver.customResult = true;
            when(membershipBatchQueryService.snapshotForUser(any(), anySet(), anySet()))
                    .thenReturn(UserScopeRoleSnapshot.empty());

            assertThat(resolver.filterAccessible(List.of(1L), 5L)).containsExactly(1L);
            // recordCustomDispatch は内部メトリクスとして Counter が +1 されている
            assertThat(meterRegistry.get("content_visibility.custom_dispatch_count")
                    .tag("referenceType", REF_TYPE.name())
                    .tag("customSubType", "CUSTOM")
                    .counter().count()).isGreaterThanOrEqualTo(1.0);
        }
    }

    // ========================================================================
    // 親 ORG 連鎖ガード（§11.6）
    // ========================================================================

    @Nested
    @DisplayName("親 ORG 連鎖ガード（§11.6）")
    class ParentOrgChain {

        @Test
        @DisplayName("親 ORG が SUSPENDED/DELETED の TEAM コンテンツは全員不可視")
        void inactiveParentOrg_blocked() {
            FakeProjection p = projection(1L, "TEAM", 100L, 999L, FakeVisibility.PUBLIC);
            resolver.projections = List.of(p);
            ScopeKey teamScope = new ScopeKey("TEAM", 100L);
            when(membershipBatchQueryService.snapshotForUser(any(), anySet(), anySet()))
                    .thenReturn(new UserScopeRoleSnapshot(false, Map.of(),
                            Map.of(teamScope, Set.of(10L)), Set.of(), Set.of(10L)));

            assertThat(resolver.filterAccessible(List.of(1L), 5L)).isEmpty();
        }

        @Test
        @DisplayName("親 ORG が SUSPENDED のとき SystemAdmin 単独も不可視（非所属と同じ）")
        void inactiveParentOrg_sysadmin_denied() {
            FakeProjection p = projection(1L, "TEAM", 100L, 999L, FakeVisibility.PUBLIC);
            resolver.projections = List.of(p);
            // 早期 return 撤去後の実サービスは SystemAdmin でも親 ORG の停止情報を解決する（systemAdmin 値だけ true）
            ScopeKey teamScope = new ScopeKey("TEAM", 100L);
            when(membershipBatchQueryService.snapshotForUser(any(), anySet(), anySet()))
                    .thenReturn(new UserScopeRoleSnapshot(true, Map.of(),
                            Map.of(teamScope, Set.of(10L)), Set.of(), Set.of(10L)));

            assertThat(resolver.filterAccessible(List.of(1L), 5L)).isEmpty();
        }
    }

    // ========================================================================
    // decide() — VisibilityDecision の組み立て
    // ========================================================================

    @Nested
    @DisplayName("decide() — VisibilityDecision 組み立て")
    class DecideBehavior {

        @Test
        @DisplayName("contentId=null は NOT_FOUND を返す")
        void decide_nullId() {
            VisibilityDecision d = resolver.decide(null, 1L);
            assertThat(d.allowed()).isFalse();
            assertThat(d.denyReason()).isEqualTo(DenyReason.NOT_FOUND);
        }

        @Test
        @DisplayName("実存しない ID は NOT_FOUND を返す")
        void decide_notFound() {
            resolver.projections = List.of();
            VisibilityDecision d = resolver.decide(1L, 5L);
            assertThat(d.allowed()).isFalse();
            assertThat(d.denyReason()).isEqualTo(DenyReason.NOT_FOUND);
        }

        @Test
        @DisplayName("PRIVATE で他人が見たら NOT_OWNER + resolvedLevel=PRIVATE")
        void decide_private_denied_with_level() {
            FakeProjection p = projection(1L, "TEAM", 100L, 999L, FakeVisibility.PRIVATE);
            resolver.projections = List.of(p);
            when(membershipBatchQueryService.snapshotForUser(any(), anySet(), anySet()))
                    .thenReturn(UserScopeRoleSnapshot.empty());

            VisibilityDecision d = resolver.decide(1L, 5L);
            assertThat(d.allowed()).isFalse();
            assertThat(d.denyReason()).isEqualTo(DenyReason.NOT_OWNER);
            assertThat(d.resolvedLevel()).isEqualTo(StandardVisibility.PRIVATE);
        }

        @Test
        @DisplayName("ADMINS_AND_ABOVE で SUPPORTER は INSUFFICIENT_ROLE（旧 ADMINS_ONLY 相当）")
        void decide_adminsAndAbove_insufficientRole() {
            FakeProjection p = projection(1L, "TEAM", 100L, 999L,
                    FakeVisibility.ADMINS_AND_ABOVE);
            resolver.projections = List.of(p);
            ScopeKey scope = new ScopeKey("TEAM", 100L);
            when(membershipBatchQueryService.snapshotForUser(any(), anySet(), anySet()))
                    .thenReturn(new UserScopeRoleSnapshot(false,
                            Map.of(scope, "SUPPORTER"), Map.of(), Set.of(), Set.of()));

            VisibilityDecision d = resolver.decide(1L, 5L);
            assertThat(d.allowed()).isFalse();
            assertThat(d.denyReason()).isEqualTo(DenyReason.INSUFFICIENT_ROLE);
            assertThat(d.resolvedLevel()).isEqualTo(StandardVisibility.ADMINS_AND_ABOVE);
        }

        @Test
        @DisplayName("W1: MEMBERS_AND_ABOVE で非所属は NOT_A_MEMBER")
        void decide_membersAndAbove_notMember() {
            FakeProjection p = projection(1L, "TEAM", 100L, 999L,
                    FakeVisibility.MEMBERS_AND_ABOVE);
            resolver.projections = List.of(p);
            when(membershipBatchQueryService.snapshotForUser(any(), anySet(), anySet()))
                    .thenReturn(UserScopeRoleSnapshot.empty());

            VisibilityDecision d = resolver.decide(1L, 5L);
            assertThat(d.allowed()).isFalse();
            assertThat(d.denyReason()).isEqualTo(DenyReason.NOT_A_MEMBER);
            assertThat(d.resolvedLevel()).isEqualTo(StandardVisibility.MEMBERS_AND_ABOVE);
        }

        @Test
        @DisplayName("W1: SCOPE_AFFILIATED で非所属は NOT_A_MEMBER（旧 MEMBERS_ONLY 相当）")
        void decide_scopeAffiliated_notMember() {
            FakeProjection p = projection(1L, "TEAM", 100L, 999L,
                    FakeVisibility.SCOPE_AFFILIATED);
            resolver.projections = List.of(p);
            when(membershipBatchQueryService.snapshotForUser(any(), anySet(), anySet()))
                    .thenReturn(UserScopeRoleSnapshot.empty());

            VisibilityDecision d = resolver.decide(1L, 5L);
            assertThat(d.allowed()).isFalse();
            assertThat(d.denyReason()).isEqualTo(DenyReason.NOT_A_MEMBER);
            assertThat(d.resolvedLevel()).isEqualTo(StandardVisibility.SCOPE_AFFILIATED);
        }

        @Test
        @DisplayName("CUSTOM_TEMPLATE rule 不一致は TEMPLATE_RULE_NO_MATCH")
        void decide_customTemplate_noMatch() {
            FakeProjection p = projection(1L, "TEAM", 100L, 999L,
                    FakeVisibility.CUSTOM_TEMPLATE);
            p.visibilityTemplateId = 555L;
            resolver.projections = List.of(p);
            when(membershipBatchQueryService.snapshotForUser(any(), anySet(), anySet()))
                    .thenReturn(UserScopeRoleSnapshot.empty());
            when(templateEvaluator.canView(any(), eq(555L), eq(999L))).thenReturn(false);

            VisibilityDecision d = resolver.decide(1L, 5L);
            assertThat(d.allowed()).isFalse();
            assertThat(d.denyReason()).isEqualTo(DenyReason.TEMPLATE_RULE_NO_MATCH);
            assertThat(d.resolvedLevel()).isEqualTo(StandardVisibility.CUSTOM_TEMPLATE);
        }

        @Test
        @DisplayName("status=DELETED は NOT_FOUND を返す")
        void decide_deleted_notFound() {
            FakeProjection p = projection(1L, "TEAM", 100L, 999L, FakeVisibility.PUBLIC);
            resolver.projections = List.of(p);
            resolver.statusOverride = ContentStatus.DELETED;
            when(membershipBatchQueryService.snapshotForUser(any(), anySet(), anySet()))
                    .thenReturn(UserScopeRoleSnapshot.empty());

            VisibilityDecision d = resolver.decide(1L, 5L);
            assertThat(d.allowed()).isFalse();
            assertThat(d.denyReason()).isEqualTo(DenyReason.NOT_FOUND);
        }

        @Test
        @DisplayName("allow 時は denyReason=null かつ resolvedLevel が埋まる")
        void decide_publicAllow() {
            FakeProjection p = projection(1L, "TEAM", 100L, 999L, FakeVisibility.PUBLIC);
            resolver.projections = List.of(p);
            when(membershipBatchQueryService.snapshotForUser(any(), anySet(), anySet()))
                    .thenReturn(UserScopeRoleSnapshot.empty());

            VisibilityDecision d = resolver.decide(1L, 5L);
            assertThat(d.allowed()).isTrue();
            assertThat(d.denyReason()).isNull();
            assertThat(d.resolvedLevel()).isEqualTo(StandardVisibility.PUBLIC);
        }
    }

    // ========================================================================
    // 監査ログ連携（§11.4 / マスター裁可 C-1）
    // ========================================================================

    @Nested
    @DisplayName("監査ログ連携（§11.4 / マスター裁可 C-1）")
    class AuditLogIntegration {

        @Test
        @DisplayName("PRIVATE の deny は VISIBILITY_DENIED で記録される")
        void privateDeny_recorded() {
            FakeProjection p = projection(1L, "TEAM", 100L, 999L, FakeVisibility.PRIVATE);
            resolver.projections = List.of(p);
            when(membershipBatchQueryService.snapshotForUser(any(), anySet(), anySet()))
                    .thenReturn(UserScopeRoleSnapshot.empty());

            resolver.decide(1L, 5L);

            ArgumentCaptor<String> eventType = ArgumentCaptor.forClass(String.class);
            verify(auditLogService).record(eventType.capture(),
                    eq(5L), isNull(), isNull(), isNull(),
                    isNull(), isNull(), isNull(), anyString());
            assertThat(eventType.getValue()).isEqualTo("VISIBILITY_DENIED");
        }

        @Test
        @DisplayName("PRIVATE の allow（作成者本人）は VISIBILITY_GRANTED_SENSITIVE で記録される")
        void privateAllow_recorded() {
            FakeProjection p = projection(1L, "TEAM", 100L, 999L, FakeVisibility.PRIVATE);
            resolver.projections = List.of(p);
            when(membershipBatchQueryService.snapshotForUser(any(), anySet(), anySet()))
                    .thenReturn(UserScopeRoleSnapshot.empty());

            resolver.decide(1L, 999L);

            ArgumentCaptor<String> eventType = ArgumentCaptor.forClass(String.class);
            verify(auditLogService).record(eventType.capture(),
                    eq(999L), isNull(), isNull(), isNull(),
                    isNull(), isNull(), isNull(), anyString());
            assertThat(eventType.getValue()).isEqualTo("VISIBILITY_GRANTED_SENSITIVE");
        }

        @Test
        @DisplayName("PUBLIC の allow は監査ログ記録されない（センシティブでない）")
        void publicAllow_notRecorded() {
            FakeProjection p = projection(1L, "TEAM", 100L, 999L, FakeVisibility.PUBLIC);
            resolver.projections = List.of(p);
            when(membershipBatchQueryService.snapshotForUser(any(), anySet(), anySet()))
                    .thenReturn(UserScopeRoleSnapshot.empty());

            resolver.decide(1L, 5L);
            verifyNoInteractions(auditLogService);
        }

        @Test
        @DisplayName("ADMINS_AND_ABOVE の deny は記録される（旧 ADMINS_ONLY と同じ最高機微）")
        void adminsAndAboveDeny_recorded() {
            FakeProjection p = projection(1L, "TEAM", 100L, 999L,
                    FakeVisibility.ADMINS_AND_ABOVE);
            resolver.projections = List.of(p);
            when(membershipBatchQueryService.snapshotForUser(any(), anySet(), anySet()))
                    .thenReturn(UserScopeRoleSnapshot.empty());

            resolver.decide(1L, 5L);

            ArgumentCaptor<String> eventType = ArgumentCaptor.forClass(String.class);
            verify(auditLogService).record(eventType.capture(),
                    eq(5L), isNull(), isNull(), isNull(),
                    isNull(), isNull(), isNull(), anyString());
            assertThat(eventType.getValue()).isEqualTo("VISIBILITY_DENIED");
        }

        @Test
        @DisplayName("W1: MEMBERS_AND_ABOVE の deny は記録されない（旧 MEMBERS_ONLY 相当で非センシティブ）")
        void membersAndAboveDeny_notRecorded() {
            FakeProjection p = projection(1L, "TEAM", 100L, 999L,
                    FakeVisibility.MEMBERS_AND_ABOVE);
            resolver.projections = List.of(p);
            when(membershipBatchQueryService.snapshotForUser(any(), anySet(), anySet()))
                    .thenReturn(UserScopeRoleSnapshot.empty());

            resolver.decide(1L, 5L);
            verifyNoInteractions(auditLogService);
        }

        @Test
        @DisplayName("W1: SCOPE_AFFILIATED の deny は記録されない（旧 MEMBERS_ONLY 相当で非センシティブ）")
        void scopeAffiliatedDeny_notRecorded() {
            FakeProjection p = projection(1L, "TEAM", 100L, 999L,
                    FakeVisibility.SCOPE_AFFILIATED);
            resolver.projections = List.of(p);
            when(membershipBatchQueryService.snapshotForUser(any(), anySet(), anySet()))
                    .thenReturn(UserScopeRoleSnapshot.empty());

            resolver.decide(1L, 5L);
            verifyNoInteractions(auditLogService);
        }

        @Test
        @DisplayName("auditLogService が null でも例外は出ない")
        void nullAuditLog_safe() {
            FakeProjection p = projection(1L, "TEAM", 100L, 999L, FakeVisibility.PRIVATE);
            FakeResolver noAudit = new FakeResolver(
                    membershipBatchQueryService, templateEvaluator, visibilityMetrics,
                    followBatchService, null);
            noAudit.projections = List.of(p);
            when(membershipBatchQueryService.snapshotForUser(any(), anySet(), anySet()))
                    .thenReturn(UserScopeRoleSnapshot.empty());

            VisibilityDecision d = noAudit.decide(1L, 5L);
            assertThat(d.allowed()).isFalse();
        }
    }

    // ========================================================================
    // バッチ性能性質（SQL 集計）
    // ========================================================================

    @Nested
    @DisplayName("バッチ性質")
    class BatchQuality {

        @Test
        @DisplayName("複数 ID でも snapshot 構築は 1 回のみ呼ばれる（N+1 防止）")
        void singleSnapshot_for_batch() {
            FakeProjection p1 = projection(1L, "TEAM", 100L, 999L,
                    FakeVisibility.SCOPE_AFFILIATED);
            FakeProjection p2 = projection(2L, "TEAM", 100L, 999L, FakeVisibility.PUBLIC);
            FakeProjection p3 = projection(3L, "TEAM", 200L, 999L,
                    FakeVisibility.ORGANIZATION_WIDE);
            resolver.projections = List.of(p1, p2, p3);
            ScopeKey team1 = new ScopeKey("TEAM", 100L);
            ScopeKey team2 = new ScopeKey("TEAM", 200L);
            when(membershipBatchQueryService.snapshotForUser(any(), anySet(), anySet()))
                    .thenReturn(new UserScopeRoleSnapshot(false,
                            Map.of(team1, "MEMBER"), Map.of(team2, Set.of(10L)),
                            Set.of(new ScopeKey("ORGANIZATION", 10L)), Set.of()));

            Set<Long> result = resolver.filterAccessible(List.of(1L, 2L, 3L), 5L);
            assertThat(result).containsExactlyInAnyOrder(1L, 2L, 3L);

            verify(membershipBatchQueryService, never())
                    .snapshotForUser(eq(5L), anySet(), eq(Set.of()));
            // 呼ばれた回数は 1 回のみ
            verify(membershipBatchQueryService).snapshotForUser(eq(5L), anySet(), anySet());
        }

        @Test
        @DisplayName("ORGANIZATION_WIDE の row のみ orgWideScopes に集約される")
        void orgWideScopes_filtered() {
            FakeProjection orgWide = projection(1L, "TEAM", 100L, 999L,
                    FakeVisibility.ORGANIZATION_WIDE);
            FakeProjection notOrgWide = projection(2L, "TEAM", 200L, 999L,
                    FakeVisibility.SCOPE_AFFILIATED);
            resolver.projections = List.of(orgWide, notOrgWide);
            when(membershipBatchQueryService.snapshotForUser(any(), anySet(), anySet()))
                    .thenReturn(UserScopeRoleSnapshot.empty());

            resolver.filterAccessible(List.of(1L, 2L), 5L);

            ArgumentCaptor<Set<ScopeKey>> directCaptor = ArgumentCaptor.forClass(Set.class);
            ArgumentCaptor<Set<ScopeKey>> orgWideCaptor = ArgumentCaptor.forClass(Set.class);
            verify(membershipBatchQueryService).snapshotForUser(
                    eq(5L), directCaptor.capture(), orgWideCaptor.capture());
            assertThat(directCaptor.getValue()).containsExactlyInAnyOrder(
                    new ScopeKey("TEAM", 100L), new ScopeKey("TEAM", 200L));
            assertThat(orgWideCaptor.getValue()).containsExactly(
                    new ScopeKey("TEAM", 100L));
        }
    }

    @Nested
    @DisplayName("追加軸の先読みフック")
    class AdditionalAxisPrefetch {

        @Test
        @DisplayName("filterAccessible は snapshot 構築後の 3 引数版を 1 回呼び、既定は 2 引数版へ委譲する")
        void filterAccessible_calls_three_arg_with_snapshot_and_delegates() {
            resolver.projections = List.of(projection(1L, "TEAM", 100L, 999L, FakeVisibility.PUBLIC));
            UserScopeRoleSnapshot snapshot = UserScopeRoleSnapshot.empty(); // 先読みフックへ渡る snapshot の同一性だけを見る（forSystemAdmin は戦役 Z-A PR4 で廃止）
            when(membershipBatchQueryService.snapshotForUser(any(), anySet(), anySet()))
                    .thenReturn(snapshot);

            resolver.filterAccessible(List.of(1L), 5L);

            assertThat(resolver.threeArgSnapshot).isSameAs(snapshot);
            assertThat(resolver.twoArgPrepareCalls).isEqualTo(1);
        }

        @Test
        @DisplayName("decide / canView（単票経路）でも snapshot 付きで 3 引数版が呼ばれる")
        void decide_calls_three_arg_with_snapshot() {
            resolver.projections = List.of(projection(1L, "TEAM", 100L, 999L, FakeVisibility.PUBLIC));
            UserScopeRoleSnapshot snapshot = UserScopeRoleSnapshot.empty();
            when(membershipBatchQueryService.snapshotForUser(any(), anySet(), anySet()))
                    .thenReturn(snapshot);

            resolver.decide(1L, 5L);

            assertThat(resolver.threeArgSnapshot).isSameAs(snapshot);
            assertThat(resolver.twoArgPrepareCalls).isEqualTo(1);
        }
    }

    // ========================================================================
    // ヘルパ
    // ========================================================================

    private static FakeProjection projection(Long id, String scopeType, Long scopeId,
                                             Long authorUserId, FakeVisibility visibility) {
        FakeProjection p = new FakeProjection();
        p.id = id;
        p.scopeType = scopeType;
        p.scopeId = scopeId;
        p.authorUserId = authorUserId;
        p.visibility = visibility;
        return p;
    }

    /** テスト用の最小 enum（StandardVisibility の各値に直接マップする）。 */
    enum FakeVisibility {
        PUBLIC, SUPPORTERS_AND_ABOVE, PRIVATE,
        FOLLOWERS_ONLY, CUSTOM_TEMPLATE, ORGANIZATION_WIDE, CUSTOM,
        // 新ラダー 3 値（旧 MEMBERS_ONLY/ADMINS_ONLY は W6 Contract で撤去済）
        MEMBERS_AND_ABOVE, ADMINS_AND_ABOVE, SCOPE_AFFILIATED,
        // CMP-017b 追加段（DEPUTY_ADMIN 以上）
        DEPUTY_ADMINS_AND_ABOVE
    }

    /** テスト用の Projection 実装（フィールドアクセスで簡潔に組み立てる）。 */
    static class FakeProjection implements VisibilityProjection {
        Long id;
        String scopeType;
        Long scopeId;
        Long authorUserId;
        Long visibilityTemplateId;
        FakeVisibility visibility;

        @Override public Long id() { return id; }
        @Override public String scopeType() { return scopeType; }
        @Override public Long scopeId() { return scopeId; }
        @Override public Long authorUserId() { return authorUserId; }
        @Override public Long visibilityTemplateId() { return visibilityTemplateId; }
        @Override public Object visibility() { return visibility; }
    }

    /** テスト用のサブクラス。フィールドで挙動を差し替える。 */
    static class FakeResolver
            extends AbstractContentVisibilityResolver<FakeVisibility, FakeProjection> {

        List<FakeProjection> projections = List.of();
        ContentStatus statusOverride = ContentStatus.PUBLISHED;
        boolean customResult = false;
        /** 2 引数版の先読みが呼ばれた回数（3 引数版の既定委譲の検証用）。 */
        int twoArgPrepareCalls = 0;
        /** 3 引数版が受け取った snapshot（null なら未呼び出し）。 */
        UserScopeRoleSnapshot threeArgSnapshot;

        FakeResolver(MembershipBatchQueryService membershipBatchQueryService,
                     VisibilityTemplateEvaluator templateEvaluator,
                     VisibilityMetrics visibilityMetrics,
                     FollowBatchService followBatchService,
                     AuditLogService auditLogService) {
            super(membershipBatchQueryService, templateEvaluator, visibilityMetrics,
                    followBatchService, auditLogService);
        }

        @Override
        public ReferenceType referenceType() {
            return REF_TYPE;
        }

        @Override
        protected Object prepareAdditionalAxisContext(List<FakeProjection> rows, Long viewerUserId) {
            twoArgPrepareCalls++;
            return null;
        }

        @Override
        protected Object prepareAdditionalAxisContext(
                List<FakeProjection> rows, Long viewerUserId, UserScopeRoleSnapshot snapshot) {
            threeArgSnapshot = snapshot;
            return super.prepareAdditionalAxisContext(rows, viewerUserId, snapshot);
        }

        @Override
        protected List<FakeProjection> loadProjections(Collection<Long> ids) {
            return projections;
        }

        @Override
        protected StandardVisibility toStandard(FakeVisibility visibility) {
            return switch (visibility) {
                case PUBLIC -> StandardVisibility.PUBLIC;
                case SUPPORTERS_AND_ABOVE -> StandardVisibility.SUPPORTERS_AND_ABOVE;
                case PRIVATE -> StandardVisibility.PRIVATE;
                case FOLLOWERS_ONLY -> StandardVisibility.FOLLOWERS_ONLY;
                case CUSTOM_TEMPLATE -> StandardVisibility.CUSTOM_TEMPLATE;
                case ORGANIZATION_WIDE -> StandardVisibility.ORGANIZATION_WIDE;
                case CUSTOM -> StandardVisibility.CUSTOM;
                // 新ラダー 3 値
                case MEMBERS_AND_ABOVE -> StandardVisibility.MEMBERS_AND_ABOVE;
                case ADMINS_AND_ABOVE -> StandardVisibility.ADMINS_AND_ABOVE;
                case SCOPE_AFFILIATED -> StandardVisibility.SCOPE_AFFILIATED;
                case DEPUTY_ADMINS_AND_ABOVE -> StandardVisibility.DEPUTY_ADMINS_AND_ABOVE;
            };
        }

        @Override
        protected ContentStatus toContentStatus(FakeProjection row) {
            return statusOverride;
        }

        @Override
        protected boolean evaluateCustom(FakeProjection row, Long viewerUserId,
                                         UserScopeRoleSnapshot snapshot) {
            return customResult;
        }
    }
}
