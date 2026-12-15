package com.mannschaft.app.notification.credit;

import com.mannschaft.app.auth.service.AuditLogService;
import com.mannschaft.app.notification.credit.dto.NotificationCreditCheckoutResponse;
import com.mannschaft.app.notification.credit.entity.NotificationCreditPackageEntity;
import com.mannschaft.app.notification.credit.entity.NotificationCreditPurchaseEntity;
import com.mannschaft.app.notification.credit.repository.NotificationCreditPackageRepository;
import com.mannschaft.app.notification.credit.repository.NotificationCreditPurchaseRepository;
import com.mannschaft.app.notification.credit.service.NotificationCreditCheckoutService;
import com.mannschaft.app.notification.credit.service.NotificationCreditCustomerService;
import com.mannschaft.app.notification.credit.service.NotificationCreditPurchaseReservationService;
import com.mannschaft.app.notification.credit.service.NotificationCreditService;
import com.mannschaft.app.payment.stripe.StripePaymentProvider;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/** Checkout の購入予約、Customer と Session の受け渡しを検証する。 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("NotificationCreditCheckoutService 単体テスト")
class NotificationCreditCheckoutServiceTest {

    @Mock
    private NotificationCreditPackageRepository packageRepository;

    @Mock
    private NotificationCreditPurchaseRepository purchaseRepository;

    @Mock
    private NotificationCreditCustomerService customerService;

    @Mock
    private NotificationCreditPurchaseReservationService reservationService;

    @Mock
    private StripePaymentProvider stripePaymentProvider;

    @Mock
    private NotificationCreditService creditService;

    @Mock
    private AuditLogService auditLogService;

    @InjectMocks
    private NotificationCreditCheckoutService service;

    @Test
    @DisplayName("旧購入は Customer 参照と方式が未設定のまま扱える")
    void legacyPurchase_customer情報はnullのまま() {
        var purchase = NotificationCreditPurchaseEntity.builder().build();
        assertThat(purchase.getStripeCustomerRef()).isNull();
        assertThat(purchase.getCustomerScope()).isNull();
    }

    @Test
    @DisplayName("予約した購入に Session と Customer と冪等キーを結び付ける")
    void createCheckout_予約した購入にSessionを結び付ける() {
        // given
        Long orgId = 1L;
        Long packageId = 10L;
        Long userId = 100L;

        NotificationCreditPackageEntity pkg = NotificationCreditPackageEntity.builder()
                .name("スタンダード 10万通")
                .credits(100_000L)
                .priceJpy(BigDecimal.valueOf(100_000))
                .stripePriceId("price_existing") // 既に Price 採番済み → 遅延生成をスキップ
                .build();
        given(packageRepository.findById(packageId)).willReturn(Optional.of(pkg));

        given(customerService.resolve(orgId)).willReturn("cus_123");

        // 独立トランザクションで予約された購入を返す。
        given(reservationService.reserve(any(NotificationCreditPurchaseEntity.class)))
                .willAnswer(inv -> {
                    NotificationCreditPurchaseEntity reserved = inv.getArgument(0);
                    ReflectionTestUtils.setField(reserved, "id", 42L);
                    return reserved;
                });
        given(purchaseRepository.assignSessionIfCompatible(any(), anyString())).willReturn(1);

        StripePaymentProvider.CheckoutSessionInfo sessionInfo =
                new StripePaymentProvider.CheckoutSessionInfo(
                        "cs_test_123", "https://checkout.stripe.test/cs_test_123",
                        LocalDateTime.now().plusHours(1));
        given(stripePaymentProvider.createNotificationCreditCheckoutSession(
                anyString(), anyString(), any(), anyString(), anyString(), anyString()))
                .willReturn(sessionInfo);

        // when
        NotificationCreditCheckoutResponse response = service.createCheckout(orgId, packageId, userId);

        // then: 戻り値が Stripe Session 情報を反映している
        assertThat(response.checkoutUrl()).isEqualTo("https://checkout.stripe.test/cs_test_123");
        assertThat(response.sessionId()).isEqualTo("cs_test_123");

        ArgumentCaptor<NotificationCreditPurchaseEntity> captor =
                ArgumentCaptor.forClass(NotificationCreditPurchaseEntity.class);
        verify(reservationService).reserve(captor.capture());
        NotificationCreditPurchaseEntity firstSaved = captor.getValue();
        verify(purchaseRepository).assignSessionIfCompatible(42L, "cs_test_123");
        // idempotencyKey は PENDING 作成時に採番されており、書き換わっていない（UNIQUE 維持）
        assertThat(firstSaved.getIdempotencyKey()).isNotNull();
        assertThat(firstSaved.getStripeCustomerRef()).isEqualTo("cus_123");
        assertThat(firstSaved.getCustomerScope()).isEqualTo("ORGANIZATION");
        verify(stripePaymentProvider).createNotificationCreditCheckoutSession(
                anyString(), eq("cus_123"), any(), anyString(), anyString(), eq(firstSaved.getIdempotencyKey()));
        // 業務フィールドが維持されている（packageId は pkg.getId() 由来＝UT では未採番のため検証しない）
        assertThat(firstSaved.getOrganizationId()).isEqualTo(orgId);
        assertThat(firstSaved.getCreditsGranted()).isEqualTo(100_000L);
        assertThat(firstSaved.getPurchasedByUserId()).isEqualTo(userId);

        // クレジット加算は Webhook 完了時に行われるため、Checkout 作成時には呼ばれない
        verify(creditService, times(0)).addCredits(anyLong());
    }
    @Test
    @DisplayName("同一組織の管理者交代では同じ Customer を使い、別組織では分離する")
    void createCheckout_組織ごとにCustomerを分離し購入者を記録する() {
        var pkg = NotificationCreditPackageEntity.builder().name("標準").credits(100L)
                .priceJpy(BigDecimal.valueOf(1000)).stripePriceId("price_1").build();
        given(packageRepository.findById(10L)).willReturn(Optional.of(pkg));
        given(customerService.resolve(1L)).willReturn("cus_org_a");
        given(customerService.resolve(2L)).willReturn("cus_org_b");
        given(reservationService.reserve(any(NotificationCreditPurchaseEntity.class)))
                .willAnswer(inv -> {
                    NotificationCreditPurchaseEntity reserved = inv.getArgument(0);
                    ReflectionTestUtils.setField(reserved, "id", 42L);
                    return reserved;
                });
        given(purchaseRepository.assignSessionIfCompatible(any(), anyString())).willReturn(1);
        given(stripePaymentProvider.createNotificationCreditCheckoutSession(anyString(), anyString(), any(), anyString(), anyString(), anyString()))
                .willReturn(new StripePaymentProvider.CheckoutSessionInfo("cs_1", "https://example.test", LocalDateTime.now().plusHours(1)));

        service.createCheckout(1L, 10L, 100L);
        service.createCheckout(1L, 10L, 200L);
        service.createCheckout(2L, 10L, 100L);

        var customers = ArgumentCaptor.forClass(String.class);
        verify(stripePaymentProvider, times(3)).createNotificationCreditCheckoutSession(
                anyString(), customers.capture(), any(), anyString(), anyString(), anyString());
        assertThat(customers.getAllValues().get(0)).isEqualTo(customers.getAllValues().get(1));
        assertThat(customers.getAllValues().get(0)).isNotEqualTo(customers.getAllValues().get(2));
        var purchases = ArgumentCaptor.forClass(NotificationCreditPurchaseEntity.class);
        verify(reservationService, times(3)).reserve(purchases.capture());
        assertThat(purchases.getAllValues().get(0).getPurchasedByUserId()).isEqualTo(100L);
        assertThat(purchases.getAllValues().get(1).getPurchasedByUserId()).isEqualTo(200L);
    }

}
