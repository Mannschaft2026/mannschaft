package com.mannschaft.app.notification.credit.service;

import com.mannschaft.app.auth.service.AuditLogService;
import com.mannschaft.app.common.OrganizationAdminLock;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.notification.credit.entity.NotificationCreditPackageEntity;
import com.mannschaft.app.notification.credit.entity.NotificationCreditPurchaseEntity;
import com.mannschaft.app.notification.credit.repository.NotificationCreditPurchaseRepository;
import com.mannschaft.app.payment.stripe.StripePaymentProvider;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

@ExtendWith(MockitoExtension.class)
class NotificationCreditCheckoutServiceTest {

    @Mock private NotificationCreditOrganizationScopeLock organizations;
    @Mock private OrganizationAdminLock adminLock;
    @Mock private NotificationCreditPurchaseRepository purchases;
    @Mock private NotificationCreditCustomerService customers;
    @Mock private NotificationCreditPurchaseReservationService reservations;
    @Mock private StripePaymentProvider stripe;
    @Mock private NotificationCreditService credits;
    @Mock private AuditLogService audit;
    @Mock private ApplicationEventPublisher events;

    @InjectMocks private NotificationCreditCheckoutService checkout;

    private NotificationCreditPackageEntity pkg;
    private final UUID approvalId = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        ReflectionTestUtils.setField(checkout, "appBaseUrl", "https://example.test");
        pkg = NotificationCreditPackageEntity.builder()
                .name("標準").credits(100L).priceJpy(BigDecimal.valueOf(1000)).stripePriceId("price_stale").build();
        ReflectionTestUtils.setField(pkg, "id", 10L);
    }

    @Test
    void 応答喪失後も同じ購入予約と承認額を使いSlug変更はStripeのリクエストを変えない() {
        given(organizations.lockActiveSlugById(1L))
                .willReturn(Optional.of("original-org"), Optional.of("renamed-org"));
        given(adminLock.lockOrganizationAdmin(100L, 1L)).willReturn(true);
        given(customers.resolve(1L)).willReturn("cus_123");
        var persisted = NotificationCreditPurchaseEntity.builder()
                .organizationId(1L).packageId(10L).purchasedByUserId(100L)
                .stripeCustomerRef("cus_123").customerScope("ORGANIZATION")
                .priceJpy(BigDecimal.valueOf(1000)).creditsGranted(100L)
                .hostedCheckoutReturnUrl("https://example.test/organizations/original-org/settings/notification-credits")
                .idempotencyKey("hosted-notification-credit:" + approvalId)
                .build();
        ReflectionTestUtils.setField(persisted, "id", 42L);
        given(reservations.reserveHosted(any())).willReturn(persisted);
        var session = new StripePaymentProvider.CheckoutSessionInfo(
                "cs_test_123", "https://checkout.stripe.test/cs_test_123", LocalDateTime.now().plusHours(1));
        String successUrl = persisted.getHostedCheckoutReturnUrl() + "?payment=success";
        String cancelUrl = persisted.getHostedCheckoutReturnUrl() + "?payment=cancelled";
        given(stripe.createNotificationCreditCheckoutSession(1000L, "cus_123", 42L, successUrl,
                cancelUrl, persisted.getIdempotencyKey()))
                .willThrow(new IllegalStateException("Stripe 応答喪失")).willReturn(session);

        assertThatThrownBy(() -> checkout.createApprovedCheckout(1L, pkg, 100L, approvalId))
                .isInstanceOf(BusinessException.class);
        var result = checkout.createApprovedCheckout(1L, pkg, 100L, approvalId);

        assertThat(result.sessionId()).isEqualTo(session.sessionId());
        assertThat(result.checkoutUrl()).isEqualTo(session.checkoutUrl());
        var purchase = ArgumentCaptor.forClass(NotificationCreditPurchaseEntity.class);
        verify(reservations, times(2)).reserveHosted(purchase.capture());
        assertThat(purchase.getAllValues()).extracting(NotificationCreditPurchaseEntity::getIdempotencyKey)
                .containsExactly(persisted.getIdempotencyKey(), persisted.getIdempotencyKey());
        assertThat(purchase.getAllValues()).extracting(NotificationCreditPurchaseEntity::getHostedCheckoutReturnUrl)
                .containsExactly(persisted.getHostedCheckoutReturnUrl(), persisted.getHostedCheckoutReturnUrl()
                        .replace("original-org", "renamed-org"));
        verify(stripe, times(2)).createNotificationCreditCheckoutSession(
                1000L, "cus_123", 42L, successUrl, cancelUrl, persisted.getIdempotencyKey());
        verify(reservations).recordHostedSession(42L, session.sessionId());
        verify(credits, never()).addCredits(any());
    }

    @Test
    void Checkout直前の組織閉鎖はCustomer解決も購入予約も行わない() {
        given(organizations.lockActiveSlugById(1L)).willReturn(Optional.empty());

        assertThatThrownBy(() -> checkout.createApprovedCheckout(1L, pkg, 100L, approvalId))
                .isInstanceOfSatisfying(BusinessException.class,
                        exception -> assertThat(exception.getErrorCode()).isEqualTo(CommonErrorCode.COMMON_002));
        verifyNoInteractions(adminLock, customers, reservations, stripe);
    }

    @Test
    void Checkout直前の権限喪失はCustomer解決も購入予約も行わない() {
        given(organizations.lockActiveSlugById(1L)).willReturn(Optional.of("original-org"));
        given(adminLock.lockOrganizationAdmin(100L, 1L)).willReturn(false);

        assertThatThrownBy(() -> checkout.createApprovedCheckout(1L, pkg, 100L, approvalId))
                .isInstanceOfSatisfying(BusinessException.class,
                        exception -> assertThat(exception.getErrorCode()).isEqualTo(CommonErrorCode.COMMON_002));
        verifyNoInteractions(customers, reservations, stripe);
    }

    @Test
    void 旧購入はCustomer参照と方式とHosted戻り先が未設定のまま扱える() {
        var purchase = NotificationCreditPurchaseEntity.builder().build();
        assertThat(purchase.getStripeCustomerRef()).isNull();
        assertThat(purchase.getCustomerScope()).isNull();
        assertThat(purchase.getHostedCheckoutReturnUrl()).isNull();
    }
}
