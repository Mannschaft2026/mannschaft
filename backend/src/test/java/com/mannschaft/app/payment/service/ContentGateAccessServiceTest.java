package com.mannschaft.app.payment.service;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.visibility.ContentVisibilityChecker;
import com.mannschaft.app.common.visibility.ReferenceType;
import com.mannschaft.app.payment.PaymentErrorCode;
import com.mannschaft.app.payment.dto.GateCheckResponse;
import com.mannschaft.app.payment.spi.ContentGateTarget;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ContentGateAccessServiceTest {

    @Mock private ContentGateResolverRegistry resolverRegistry;
    @Mock private ContentGateScopeGate scopeGate;
    @Mock private ContentVisibilityChecker visibilityChecker;
    @Mock private AccessControlService accessControlService;
    @Mock private PaymentGateService paymentGateService;
    @Mock private PaymentBeneficiaryEligibilityGate beneficiaryEligibilityGate;

    private ContentGateAccessService service;

    @BeforeEach
    void setUp() {
        service = new ContentGateAccessService(
                resolverRegistry, scopeGate, visibilityChecker, accessControlService, paymentGateService,
                beneficiaryEligibilityGate);
    }

    @Test
    void targetNotFoundIsSame404AndPaymentIsNotCalled() {
        when(resolverRegistry.resolveForAccess("POST", 10L)).thenReturn(Optional.empty());

        assertNotFound(() -> service.check("POST", 10L, 7L));
        verify(paymentGateService, never()).checkAccess(any(), any(), any(), any());
    }

    @Test
    void unsupportedTypeAndInvalidIdAreNotExistenceOracle() {
        assertNotFound(() -> service.check("FILE", 10L, 7L));
        assertNotFound(() -> service.check("POST", null, 7L));
        verifyNoAccessCalls();
    }

    @Test
    void f00DenyPrecedesPayment() {
        givenTarget("POST", 10L, new ContentGateTarget(10L, 3L, null));
        when(visibilityChecker.canView(ReferenceType.BLOG_POST, 10L, 7L)).thenReturn(false);

        assertNotFound(() -> service.check("POST", 10L, 7L));
        verify(paymentGateService, never()).checkAccess(any(), any(), any(), any());
    }

    @Test
    void fullAndLockedAreReturnedButHiddenIs404() {
        givenVisible("POST", 10L, 3L);
        when(paymentGateService.checkAccess(eq("POST"), eq(10L), eq(7L), any()))
                .thenReturn(new GateCheckResponse(true, false, List.of()));
        assertThat(service.check("POST", 10L, 7L).isAccessible()).isTrue();

        when(paymentGateService.checkAccess(eq("POST"), eq(10L), eq(7L), any()))
                .thenReturn(new GateCheckResponse(false, false,
                        List.of(new GateCheckResponse.RequiredItem(20L, "fee", null, false))));
        GateCheckResponse locked = service.check("POST", 10L, 7L);
        assertThat(locked.isAccessible()).isFalse();
        assertThat(locked.getRequiredItems()).hasSize(1);

        when(paymentGateService.checkAccess(eq("POST"), eq(10L), eq(7L), any()))
                .thenReturn(new GateCheckResponse(false, true, List.of()));
        assertNotFound(() -> service.check("POST", 10L, 7L));
    }

    @Test
    void onlyStrictScopeAdminAndSystemAdminBypassPayment() {
        givenVisible("POST", 10L, 3L);
        when(paymentGateService.checkAccess(eq("POST"), eq(10L), eq(7L), any()))
                .thenReturn(new GateCheckResponse(false, false, List.of()));
        when(accessControlService.getRoleName(7L, 3L, "TEAM")).thenReturn("DEPUTY_ADMIN");
        service.check("POST", 10L, 7L);
        verify(paymentGateService).checkAccess(eq("POST"), eq(10L), eq(7L), any());

        when(accessControlService.getRoleName(7L, 3L, "TEAM")).thenReturn("ADMIN");
        service.check("POST", 10L, 7L);
        verify(paymentGateService, org.mockito.Mockito.times(1))
                .checkAccess(eq("POST"), eq(10L), eq(7L), any());

        when(accessControlService.isSystemAdmin(8L)).thenReturn(true);
        service.check("POST", 10L, 8L);
        verify(paymentGateService, never()).checkAccess(eq("POST"), eq(10L), eq(8L), any());
    }

    @Test
    void organizationAdminUsesOrganizationScopeAndAuthorDoesNotBypass() {
        givenVisible("ANNOUNCEMENT", 10L, null, 9L);
        when(accessControlService.getRoleName(7L, 9L, "ORGANIZATION")).thenReturn("ADMIN");
        service.check("ANNOUNCEMENT", 10L, 7L);
        verify(paymentGateService, never()).checkAccess(eq("ANNOUNCEMENT"), eq(10L), eq(7L), any());
    }

    // ── CMP-261203-1523: ロック時の payable（閲覧者本人が受益者として購入できるか） ──

    private static GateCheckResponse locked(GateCheckResponse.RequiredItem... items) {
        return new GateCheckResponse(false, false, List.of(items));
    }

    @Test
    void ac1EligibleViewerGetsPayableTrueOnEveryItem() {
        givenVisible("POST", 10L, 3L);
        when(paymentGateService.checkAccess(eq("POST"), eq(10L), eq(7L), any())).thenReturn(locked(
                new GateCheckResponse.RequiredItem(20L, "fee", new java.math.BigDecimal("3000"), false),
                new GateCheckResponse.RequiredItem(21L, "fee2", new java.math.BigDecimal("500"), true)));
        when(beneficiaryEligibilityGate.isBeneficiaryEligible(7L, 3L, null)).thenReturn(true);

        GateCheckResponse res = service.check("POST", 10L, 7L);

        assertThat(res.isAccessible()).isFalse();
        assertThat(res.isTitleHidden()).isFalse();
        assertThat(res.getRequiredItems()).extracting(GateCheckResponse.RequiredItem::isPayable)
                .containsExactly(true, true);
        assertThat(res.getRequiredItems()).extracting(GateCheckResponse.RequiredItem::getPaymentItemId,
                        GateCheckResponse.RequiredItem::getName, GateCheckResponse.RequiredItem::isSatisfied)
                .containsExactly(org.assertj.core.groups.Tuple.tuple(20L, "fee", false),
                        org.assertj.core.groups.Tuple.tuple(21L, "fee2", true));
        // 判定は 1 回だけ（項目ごとに呼ばない）
        verify(beneficiaryEligibilityGate, times(1)).isBeneficiaryEligible(any(), any(), any());
    }

    @Test
    void ac2And4NonMemberAndNonMemberGuardianGetPayableFalseButItemsStayVisible() {
        // 非所属者・非所属の保護者（子が所属）とも、受益者=閲覧者本人で判定するため false になる。
        givenVisible("ANNOUNCEMENT", 10L, null, 9L);
        when(paymentGateService.checkAccess(eq("ANNOUNCEMENT"), eq(10L), eq(7L), any())).thenReturn(locked(
                new GateCheckResponse.RequiredItem(20L, "会費", new java.math.BigDecimal("3000"), false)));
        when(beneficiaryEligibilityGate.isBeneficiaryEligible(7L, null, 9L)).thenReturn(false);

        GateCheckResponse res = service.check("ANNOUNCEMENT", 10L, 7L);

        assertThat(res.getRequiredItems()).singleElement().satisfies(item -> {
            assertThat(item.isPayable()).isFalse();
            assertThat(item.getName()).isEqualTo("会費");
            assertThat(item.getFaceAmount()).isEqualByComparingTo("3000");
        });
        // 保護者リンク経路（子の適格で開ける判定）は使わない
        verify(beneficiaryEligibilityGate, never()).canViewAsBeneficiaryOrGuardian(any(), any(), any());
    }

    @Test
    void ac3PayableFollowsGateDecisionForPureSupporter() {
        // 「会員のみ」ON/OFF の分岐は Gate 内部の判定に委ね、その結果をそのまま payable にする。
        givenVisible("POST", 10L, 3L);
        when(paymentGateService.checkAccess(eq("POST"), eq(10L), eq(7L), any())).thenReturn(locked(
                new GateCheckResponse.RequiredItem(20L, "fee", null, false)));
        when(beneficiaryEligibilityGate.isBeneficiaryEligible(7L, 3L, null)).thenReturn(false, true);

        assertThat(service.check("POST", 10L, 7L).getRequiredItems().get(0).isPayable()).isFalse();
        assertThat(service.check("POST", 10L, 7L).getRequiredItems().get(0).isPayable()).isTrue();
    }

    @Test
    void ac7EligibilityFailureFallsBackToPayableFalseAndKeepsLock() {
        givenVisible("POST", 10L, 3L);
        when(paymentGateService.checkAccess(eq("POST"), eq(10L), eq(7L), any())).thenReturn(locked(
                new GateCheckResponse.RequiredItem(20L, "fee", null, false)));
        when(beneficiaryEligibilityGate.isBeneficiaryEligible(7L, 3L, null))
                .thenThrow(new IllegalStateException("db down"));

        GateCheckResponse res = service.check("POST", 10L, 7L);

        assertThat(res.isAccessible()).isFalse();
        assertThat(res.isTitleHidden()).isFalse();
        assertThat(res.getRequiredItems()).singleElement()
                .extracting(GateCheckResponse.RequiredItem::isPayable).isEqualTo(false);
    }

    @Test
    void ac8AccessibleAndAdminBypassDoNotCallEligibility() {
        givenVisible("POST", 10L, 3L);
        when(paymentGateService.checkAccess(eq("POST"), eq(10L), eq(7L), any()))
                .thenReturn(new GateCheckResponse(true, false, List.of()));
        service.check("POST", 10L, 7L);

        when(accessControlService.isSystemAdmin(8L)).thenReturn(true);
        service.check("POST", 10L, 8L);

        when(accessControlService.getRoleName(7L, 3L, "TEAM")).thenReturn("ADMIN");
        service.check("POST", 10L, 7L);

        verifyNoInteractions(beneficiaryEligibilityGate);
    }

    @Test
    void ac8LockedWithoutItemsDoesNotCallEligibility() {
        givenVisible("POST", 10L, 3L);
        when(paymentGateService.checkAccess(eq("POST"), eq(10L), eq(7L), any()))
                .thenReturn(new GateCheckResponse(false, false, List.of()));
        assertThat(service.check("POST", 10L, 7L).getRequiredItems()).isEmpty();
        verifyNoInteractions(beneficiaryEligibilityGate);
    }

    @Test
    void ac5HiddenMissingAndCrossScopeStaySame404WithoutEligibility() {
        when(resolverRegistry.resolveForAccess("POST", 11L)).thenReturn(Optional.empty());
        assertNotFound(() -> service.check("POST", 11L, 7L));

        givenTarget("POST", 12L, new ContentGateTarget(12L, 3L, null));
        when(visibilityChecker.canView(ReferenceType.BLOG_POST, 12L, 7L)).thenReturn(false);
        assertNotFound(() -> service.check("POST", 12L, 7L));

        givenVisible("POST", 10L, 3L);
        when(paymentGateService.checkAccess(eq("POST"), eq(10L), eq(7L), any()))
                .thenReturn(new GateCheckResponse(false, true, List.of()));
        assertNotFound(() -> service.check("POST", 10L, 7L));

        verifyNoInteractions(beneficiaryEligibilityGate);
    }

    @Test
    void requiredItemLegacyConstructorIsFailClosed() {
        assertThat(new GateCheckResponse.RequiredItem(1L, "x", null, false).isPayable()).isFalse();
        assertThat(new GateCheckResponse.RequiredItem(1L, "x", null, false, true).isPayable()).isTrue();
    }

    // ── describeLock（お知らせ本文プレビューの LOCKED の paywall。CMP-261205-0005） ──────────────

    private static GateCheckResponse.RequiredItem item(long id, String name, String amount, boolean satisfied) {
        return new GateCheckResponse.RequiredItem(id, name, new java.math.BigDecimal(amount), satisfied);
    }

    @Test
    void describeLockUnionsUnsatisfiedItemsOfLockingGatesDedupedByPaymentItemId() {
        ContentGateTarget target = new ContentGateTarget(10L, 3L, null);
        when(beneficiaryEligibilityGate.isBeneficiaryEligible(7L, 3L, null)).thenReturn(true);
        GateCheckResponse feedGate = locked(item(20L, "お知らせ会費", "1000", false), item(21L, "支払済", "500", true));
        GateCheckResponse postGate = locked(item(20L, "お知らせ会費", "1000", false), item(22L, "記事会費", "300", false));

        GateCheckResponse res = service.describeLock(7L, target, java.util.Arrays.asList(feedGate, null, postGate));

        assertThat(res.isAccessible()).isFalse();
        assertThat(res.isTitleHidden()).isFalse();
        assertThat(res.getRequiredItems()).extracting(GateCheckResponse.RequiredItem::getPaymentItemId,
                        GateCheckResponse.RequiredItem::getName, GateCheckResponse.RequiredItem::isSatisfied,
                        GateCheckResponse.RequiredItem::isPayable)
                .containsExactly(org.assertj.core.groups.Tuple.tuple(20L, "お知らせ会費", false, true),
                        org.assertj.core.groups.Tuple.tuple(22L, "記事会費", false, true));
        // 受益者判定はゲートの数・項目の数によらず 1 回だけ（check の withPayable と共通）
        verify(beneficiaryEligibilityGate, times(1)).isBeneficiaryEligible(any(), any(), any());
    }

    @Test
    void describeLockIgnoresAccessibleGatesAndUsesOnlyTheLockingOne() {
        ContentGateTarget target = new ContentGateTarget(10L, null, 9L);
        when(beneficiaryEligibilityGate.isBeneficiaryEligible(7L, null, 9L)).thenReturn(false);
        GateCheckResponse accessible = new GateCheckResponse(true, false, List.of(item(30L, "済", "1", true)));
        GateCheckResponse postGate = locked(item(22L, "記事会費", "300", false));

        GateCheckResponse res = service.describeLock(7L, target, List.of(accessible, postGate));

        assertThat(res.getRequiredItems()).singleElement().satisfies(it -> {
            assertThat(it.getPaymentItemId()).isEqualTo(22L);
            assertThat(it.getFaceAmount()).isEqualByComparingTo("300");
            // 純 SUPPORTER・非所属の保護者など、受益者として購入できない閲覧者は false
            assertThat(it.isPayable()).isFalse();
        });
        verify(beneficiaryEligibilityGate, never()).canViewAsBeneficiaryOrGuardian(any(), any(), any());
    }

    @Test
    void describeLockFallsBackToPayableFalseWhenEligibilityThrows() {
        ContentGateTarget target = new ContentGateTarget(10L, 3L, null);
        when(beneficiaryEligibilityGate.isBeneficiaryEligible(7L, 3L, null))
                .thenThrow(new IllegalStateException("db down"));

        GateCheckResponse res = service.describeLock(7L, target, List.of(locked(item(20L, "fee", "1000", false))));

        assertThat(res.isAccessible()).isFalse();
        assertThat(res.isTitleHidden()).isFalse();
        assertThat(res.getRequiredItems()).singleElement()
                .extracting(GateCheckResponse.RequiredItem::isPayable).isEqualTo(false);
    }

    @Test
    void describeLockWithoutUnsatisfiedItemsDoesNotCallEligibility() {
        GateCheckResponse res = service.describeLock(7L, new ContentGateTarget(10L, 3L, null),
                java.util.Arrays.asList(null, new GateCheckResponse(true, false, List.of())));

        assertThat(res.isAccessible()).isFalse();
        assertThat(res.getRequiredItems()).isEmpty();
        verifyNoInteractions(beneficiaryEligibilityGate);
    }

    @Test
    void describeLockRejectsTitleHiddenGateWithoutLeakingItems() {
        GateCheckResponse hidden = new GateCheckResponse(false, true, List.of());
        assertThatThrownBy(() -> service.describeLock(7L, new ContentGateTarget(10L, 3L, null), List.of(hidden)))
                .isInstanceOf(IllegalStateException.class);
        verifyNoInteractions(beneficiaryEligibilityGate);
    }

    // ── CMP-261125-2120 範囲B: スコープの門・fail-closed・種別の明示表 ──────────────────────

    @org.junit.jupiter.api.Test
    @org.junit.jupiter.api.DisplayName("[AC②] スコープの門は Resolver の直後・F00 と isStrictAdmin より先に、解決した target で評価する")
    void ac2ScopeGateRunsAfterResolverBeforeF00AndStrictAdmin() {
        ContentGateTarget target = new ContentGateTarget(10L, 3L, null);
        givenTarget("POST", 10L, target);
        org.mockito.Mockito.lenient().when(visibilityChecker.canView(ReferenceType.BLOG_POST, 10L, 8L)).thenReturn(true);
        org.mockito.Mockito.lenient().when(accessControlService.isSystemAdmin(8L)).thenReturn(true);

        service.check("POST", 10L, 8L);

        org.mockito.InOrder order = org.mockito.Mockito.inOrder(
                resolverRegistry, scopeGate, visibilityChecker, accessControlService);
        order.verify(resolverRegistry).resolveForAccess("POST", 10L);
        order.verify(scopeGate).assertVisible(target, 8L);
        order.verify(visibilityChecker).canView(ReferenceType.BLOG_POST, 10L, 8L);
        order.verify(accessControlService).isSystemAdmin(8L);
    }

    @org.junit.jupiter.api.Test
    @org.junit.jupiter.api.DisplayName("[AC②/P3/P6/P7] 門が拒否したら SYSTEM_ADMIN でも 404 PAYMENT_015 で、F00・管理者判定・課金判定へ進まない")
    void ac2ScopeGateDenyShortCircuitsEvenForSystemAdmin() {
        givenTarget("ANNOUNCEMENT", 10L, new ContentGateTarget(10L, null, 9L));
        org.mockito.Mockito.doThrow(new BusinessException(PaymentErrorCode.CONTENT_NOT_FOUND))
                .when(scopeGate).assertVisible(any(), any());
        org.mockito.Mockito.lenient().when(visibilityChecker.canView(ReferenceType.ANNOUNCEMENT_FEED, 10L, 8L))
                .thenReturn(true);
        org.mockito.Mockito.lenient().when(accessControlService.isSystemAdmin(8L)).thenReturn(true);

        assertNotFound(() -> service.check("ANNOUNCEMENT", 10L, 8L));

        verify(visibilityChecker, never()).canView(any(), any(), any());
        verify(accessControlService, never()).isSystemAdmin(any());
        verify(accessControlService, never()).getRoleName(any(), any(), any());
        verifyNoAccessCalls();
        verifyNoInteractions(beneficiaryEligibilityGate);
    }

    @org.junit.jupiter.api.Test
    @org.junit.jupiter.api.DisplayName("[AC①] 門の例外（実行時例外・別コードの BusinessException）は不在 ID と同じ CONTENT_NOT_FOUND")
    void ac1ScopeGateExceptionsAreContentNotFound() {
        givenTarget("POST", 10L, new ContentGateTarget(10L, 3L, null));
        org.mockito.Mockito.lenient().when(visibilityChecker.canView(eq(ReferenceType.BLOG_POST), eq(10L), any()))
                .thenReturn(true);
        org.mockito.Mockito.lenient().when(accessControlService.isSystemAdmin(any())).thenReturn(true);

        org.mockito.Mockito.doThrow(new IllegalStateException("db down"))
                .when(scopeGate).assertVisible(any(), eq(7L));
        assertNotFound(() -> service.check("POST", 10L, 7L));

        org.mockito.Mockito.doThrow(new BusinessException(com.mannschaft.app.team.TeamErrorCode.TEAM_001))
                .when(scopeGate).assertVisible(any(), eq(8L));
        assertNotFound(() -> service.check("POST", 10L, 8L));

        verifyNoAccessCalls();
    }

    @org.junit.jupiter.api.Test
    @org.junit.jupiter.api.DisplayName("[AC①] Resolver が別コードの BusinessException を投げても CONTENT_NOT_FOUND に畳む")
    void ac1ResolverBusinessExceptionIsContentNotFound() {
        when(resolverRegistry.resolveForAccess("POST", 10L))
                .thenThrow(new BusinessException(com.mannschaft.app.team.TeamErrorCode.TEAM_001));
        assertNotFound(() -> service.check("POST", 10L, 7L));

        when(resolverRegistry.resolveForAccess("ANNOUNCEMENT", 11L))
                .thenThrow(new IllegalStateException("db down"));
        assertNotFound(() -> service.check("ANNOUNCEMENT", 11L, 7L));

        verifyNoInteractions(scopeGate);
        verifyNoAccessCalls();
    }

    @org.junit.jupiter.api.Test
    @org.junit.jupiter.api.DisplayName("[AC①] F00 の例外は CONTENT_NOT_FOUND（管理者判定・課金判定へ進まない）")
    void ac1F00ExceptionIsContentNotFound() {
        givenTarget("POST", 10L, new ContentGateTarget(10L, 3L, null));
        when(visibilityChecker.canView(ReferenceType.BLOG_POST, 10L, 7L))
                .thenThrow(new IllegalStateException("resolver down"));

        assertNotFound(() -> service.check("POST", 10L, 7L));
        verify(accessControlService, never()).isSystemAdmin(any());
        verifyNoAccessCalls();
    }

    @org.junit.jupiter.api.Test
    @org.junit.jupiter.api.DisplayName("[AC③/F] 種別→ReferenceType の明示表の外（FILE/SCHEDULE/未知/小文字/空/null）は 404 で何も呼ばない")
    void ac3TypesOutsideExplicitTableAre404() {
        for (String type : java.util.Arrays.asList("FILE", "SCHEDULE", "UNKNOWN", "post", "announcement", "",
                " POST", null)) {
            assertNotFound(() -> service.check(type, 10L, 7L));
        }
        verifyNoInteractions(resolverRegistry, scopeGate, visibilityChecker, accessControlService,
                paymentGateService, beneficiaryEligibilityGate);
    }

    @org.junit.jupiter.api.Test
    @org.junit.jupiter.api.DisplayName("[AC③] 明示表: POST→BLOG_POST、ANNOUNCEMENT→ANNOUNCEMENT_FEED で F00 を評価する")
    void ac3ExplicitTableMapsPostAndAnnouncement() {
        givenTarget("POST", 10L, new ContentGateTarget(10L, 3L, null));
        givenTarget("ANNOUNCEMENT", 20L, new ContentGateTarget(20L, null, 9L));
        when(visibilityChecker.canView(any(), any(), any())).thenReturn(false);

        assertNotFound(() -> service.check("POST", 10L, 7L));
        assertNotFound(() -> service.check("ANNOUNCEMENT", 20L, 7L));

        verify(visibilityChecker).canView(ReferenceType.BLOG_POST, 10L, 7L);
        verify(visibilityChecker).canView(ReferenceType.ANNOUNCEMENT_FEED, 20L, 7L);
    }

    @org.junit.jupiter.api.Test
    @org.junit.jupiter.api.DisplayName("[AC①/AC②] Resolver が空、または target のスコープが一つでない（無し・両方）ときは門を呼ばずに 404")
    void ac2ScopeGateIsNotCalledWhenResolverEmptyOrScopeNotExactlyOne() {
        when(resolverRegistry.resolveForAccess("POST", 10L)).thenReturn(Optional.empty());
        assertNotFound(() -> service.check("POST", 10L, 7L));

        givenTarget("POST", 11L, new ContentGateTarget(11L, null, null));
        assertNotFound(() -> service.check("POST", 11L, 7L));

        givenTarget("ANNOUNCEMENT", 12L, new ContentGateTarget(12L, 3L, 9L));
        assertNotFound(() -> service.check("ANNOUNCEMENT", 12L, 7L));

        verifyNoInteractions(scopeGate, visibilityChecker, accessControlService, beneficiaryEligibilityGate);
        verifyNoAccessCalls();
    }

    private void givenTarget(String type, Long id, ContentGateTarget target) {
        when(resolverRegistry.resolveForAccess(type, id)).thenReturn(Optional.of(target));
    }

    private void givenVisible(String type, Long id, Long teamId) {
        givenVisible(type, id, teamId, null);
    }

    private void givenVisible(String type, Long id, Long teamId, Long organizationId) {
        givenTarget(type, id, new ContentGateTarget(id, teamId, organizationId));
        ReferenceType referenceType = "POST".equals(type)
                ? ReferenceType.BLOG_POST : ReferenceType.ANNOUNCEMENT_FEED;
        when(visibilityChecker.canView(eq(referenceType), eq(id), any(Long.class))).thenReturn(true);
        when(accessControlService.isSystemAdmin(7L)).thenReturn(false);
    }

    private void assertNotFound(ThrowingCallable action) {
        assertThatThrownBy(action)
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(PaymentErrorCode.CONTENT_NOT_FOUND);
    }

    private void verifyNoAccessCalls() {
        verify(paymentGateService, never()).checkAccess(any(), any(), any(), any());
    }
}
