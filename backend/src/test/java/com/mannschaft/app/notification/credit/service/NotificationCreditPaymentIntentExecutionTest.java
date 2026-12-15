package com.mannschaft.app.notification.credit.service;

import com.mannschaft.app.auth.PaymentApprovalErrorCode;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.OrganizationAdminLock;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser;
import com.mannschaft.app.organization.service.OrganizationService;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.featuregate.ExtendedScopeGate;
import com.mannschaft.app.notification.credit.dto.NotificationCreditPaymentIntentRequest;
import com.mannschaft.app.notification.credit.entity.NotificationCreditPackageEntity;
import com.mannschaft.app.notification.credit.dto.NotificationCreditPaymentIntentResponse.Status;
import com.mannschaft.app.notification.credit.entity.NotificationCreditPurchaseEntity;
import com.mannschaft.app.notification.credit.entity.NotificationCreditPurchaseStatus;
import com.mannschaft.app.notification.credit.entity.SavedCardEntity;
import com.mannschaft.app.notification.credit.error.NotificationCreditErrorCode;
import com.mannschaft.app.notification.credit.repository.NotificationCreditPurchaseRepository;
import com.mannschaft.app.payment.stripe.StripeNotificationCreditPaymentIntents;
import com.mannschaft.app.payment.stripe.StripeNotificationCreditPaymentIntents.Intent;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

@ExtendWith(MockitoExtension.class)
class NotificationCreditPaymentIntentExecutionTest {
    private static final Long ORG_ID = 10L;
    private static final Long USER_ID = 11L;
    private static final Long PURCHASE_ID = 12L;
    private static final UUID CARD_ID = UUID.randomUUID();
    private static final String RETURN_URL =
            "https://example.test/organizations/team-slug/settings/notification-credits?payment=verify&purchaseId=12";

    @Mock private NotificationCreditPurchaseRepository purchases;
    @Mock private NotificationCreditCustomerService customers;
    @Mock private NotificationCreditPaymentCards cards;
    @Mock private StripeNotificationCreditPaymentIntents stripe;
    @Mock private AccessControlService access;
    @Mock private OrganizationAdminLock adminLock;
    @Mock private OrganizationService organizations;
    @Mock private NotificationCreditOrganizationScopeLock organizationScopeLock;
    @Spy private Clock wallClock = Clock.fixed(Instant.parse("2026-12-15T00:00:00Z"),
            UserZoneLocalDateTimeParser.SERVER_ZONE);
    @InjectMocks private NotificationCreditPaymentIntentExecution execution;

    @BeforeEach
    void configure() {
        ReflectionTestUtils.setField(execution, "appBaseUrl", "https://example.test");
    }

    @Test
    void 都度入力はStripeの未紐付けカードだけを使い発行時は確定しない() {
        var purchase = allowPurchase(null);
        given(stripe.create(PURCHASE_ID, "cus_org", "pm_selected", 1200, "purchase-key"))
                .willReturn(intent("requires_confirmation", null));

        execution.ensureIntent(ORG_ID, USER_ID, "session-digest", PURCHASE_ID);

        var order = inOrder(organizationScopeLock, adminLock, purchases, stripe);
        order.verify(organizationScopeLock).lockActiveSlugById(ORG_ID);
        order.verify(adminLock).lockOrganizationAdmin(USER_ID, ORG_ID);
        order.verify(purchases).findByIdForUpdate(PURCHASE_ID);
        order.verify(stripe).requireCardOwnership("pm_selected", null);
        order.verify(stripe).create(PURCHASE_ID, "cus_org", "pm_selected", 1200, "purchase-key");
        verify(stripe, never()).confirm(anyString(), anyString(), anyString());
        assertThat(purchase.getStripePaymentIntentId()).isEqualTo("pi_purchase");
    }

    @Test
    void 追加認証と成功の再送は一つの購入を再確認する() {
        var purchase = allowPurchase(CARD_ID);
        purchase.assignPaymentIntent("pi_purchase");
        given(cards.requireAvailable(ORG_ID, CARD_ID, true))
                .willReturn(SavedCardEntity.managedBy(ORG_ID, USER_ID, "pm_selected", USER_ID));
        given(stripe.retrieve("pi_purchase")).willReturn(intent("requires_confirmation", null),
                intent("requires_action", "action-one"), intent("requires_confirmation", null), intent("succeeded", null));
        given(stripe.confirm("pi_purchase", RETURN_URL, "purchase-key-0"))
                .willReturn(intent("requires_action", "action-one"));
        given(stripe.confirm("pi_purchase", RETURN_URL, "purchase-key-1"))
                .willReturn(intent("succeeded", null));

        var first = execution.confirm(ORG_ID, USER_ID, "session-digest", PURCHASE_ID);
        var retry = execution.confirm(ORG_ID, USER_ID, "session-digest", PURCHASE_ID);
        var confirmed = execution.confirm(ORG_ID, USER_ID, "session-digest", PURCHASE_ID);
        var repeated = execution.confirm(ORG_ID, USER_ID, "session-digest", PURCHASE_ID);

        assertThat(first.status()).isEqualTo(Status.REQUIRES_ACTION);
        assertThat(first.clientSecret()).isEqualTo("pi_secret");
        assertThat(retry).isEqualTo(first);
        assertThat(confirmed.status()).isEqualTo(Status.SUCCEEDED);
        assertThat(confirmed.clientSecret()).isNull();
        assertThat(repeated).isEqualTo(confirmed);
        assertThat(purchase.getPaymentConfirmationStep()).isEqualTo(1);
        verify(stripe).confirm("pi_purchase", RETURN_URL, "purchase-key-0");
        verify(stripe).confirm("pi_purchase", RETURN_URL, "purchase-key-1");
    }

    @Test
    void カードの拒否は購入を終了させ再送でStripeに確定を依頼しない() {
        var purchase = allowPurchase(null);
        purchase.assignPaymentIntent("pi_purchase");
        given(stripe.retrieve("pi_purchase")).willReturn(intent("requires_payment_method", null));

        assertThat(execution.confirm(ORG_ID, USER_ID, "session-digest", PURCHASE_ID).status())
                .isEqualTo(Status.REQUIRES_PAYMENT_METHOD);
        assertThat(purchase.getPaymentStatus()).isEqualTo(NotificationCreditPurchaseStatus.CANCELLED);
        assertThat(execution.confirm(ORG_ID, USER_ID, "session-digest", PURCHASE_ID).status())
                .isEqualTo(Status.CANCELED);
        verify(stripe).retrieve("pi_purchase");
        verify(stripe, never()).confirm(anyString(), anyString(), anyString());
    }

    @Test
    void 処理中は購入を未決済のまま保ちWebhookで確定する() {
        var purchase = allowPurchase(null);
        purchase.assignPaymentIntent("pi_purchase");
        given(stripe.retrieve("pi_purchase")).willReturn(intent("processing", null));

        assertThat(execution.confirm(ORG_ID, USER_ID, "session-digest", PURCHASE_ID).status())
                .isEqualTo(Status.PROCESSING);
        assertThat(purchase.getPaymentStatus()).isEqualTo(NotificationCreditPurchaseStatus.PENDING);
        verify(stripe, never()).confirm(anyString(), anyString(), anyString());
    }

    @Test
    void カードが失効した後はStripeでの再確認を拒否する() {
        var purchase = allowPurchase(CARD_ID);
        purchase.assignPaymentIntent("pi_purchase");
        given(stripe.retrieve("pi_purchase")).willReturn(intent("requires_confirmation", null));
        given(cards.requireAvailable(ORG_ID, CARD_ID, true))
                .willThrow(new BusinessException(CommonErrorCode.COMMON_002));

        assertThatThrownBy(() -> execution.confirm(ORG_ID, USER_ID, "session-digest", PURCHASE_ID))
                .isInstanceOfSatisfying(BusinessException.class,
                        error -> assertThat(error.getErrorCode()).isEqualTo(CommonErrorCode.COMMON_002));
        verify(stripe, never()).confirm(anyString(), anyString(), anyString());
    }

    @Test
    void 組織が閉鎖されたら予約とIntent発行と確定はいずれも副作用を起こさない() {
        given(organizationScopeLock.lockActiveSlugById(ORG_ID)).willReturn(Optional.empty());
        var request = new NotificationCreditPaymentIntentRequest(1L, UUID.randomUUID(), CARD_ID, null);
        var pkg = NotificationCreditPackageEntity.builder().build();

        assertThatThrownBy(() -> execution.reserve(ORG_ID, USER_ID, "session-digest", pkg, request))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> execution.ensureIntent(ORG_ID, USER_ID, "session-digest", PURCHASE_ID))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> execution.confirm(ORG_ID, USER_ID, "session-digest", PURCHASE_ID))
                .isInstanceOf(BusinessException.class);
        verifyNoInteractions(adminLock, purchases, customers, cards, stripe);
    }

    @Test
    void 閉鎖した組織は本人確認を消費する前に購入開始を拒否する() {
        var approvals = mock(NotificationCreditApprovalService.class);
        var mode = mock(NotificationCreditPaymentMode.class);
        var gate = mock(ExtendedScopeGate.class);
        var payments = new NotificationCreditPaymentIntents(approvals, purchases, execution, mode, gate, access,
                organizations);
        var request = new NotificationCreditPaymentIntentRequest(1L, UUID.randomUUID(), CARD_ID, null);
        given(gate.isOpen()).willReturn(true);
        given(mode.usesPaymentElement()).willReturn(true);
        given(access.isAdmin(USER_ID, ORG_ID, "ORGANIZATION")).willReturn(true);
        given(organizations.findActiveSlugById(ORG_ID)).willReturn(Optional.empty());

        assertThatThrownBy(() -> payments.start(ORG_ID, USER_ID, "session", request))
                .isInstanceOf(BusinessException.class);
        verifyNoInteractions(approvals, purchases, customers, cards, stripe);
    }

    @Test
    void ロールを失うとStripeに照会しない() {
        given(organizationScopeLock.lockActiveSlugById(ORG_ID)).willReturn(Optional.of("team-slug"));
        assertThatThrownBy(() -> execution.confirm(ORG_ID, USER_ID, "session-digest", PURCHASE_ID))
                .isInstanceOf(BusinessException.class);
        verifyNoInteractions(purchases, stripe);
    }

    @Test
    void 別セッションではStripeに照会しない() {
        allowPurchase(null).assignPaymentIntent("pi_purchase");
        assertThatThrownBy(() -> execution.confirm(ORG_ID, USER_ID, "new-session", PURCHASE_ID))
                .isInstanceOf(BusinessException.class);
        verifyNoInteractions(stripe);
    }

    @Test
    void 上限時間後には追加認証から戻っても新たな確定はしない() {
        var purchase = allowPurchase(null);
        purchase.assignPaymentIntent("pi_purchase");
        ReflectionTestUtils.setField(purchase, "createdAt", LocalDateTime.now(wallClock).minusMinutes(31));
        given(stripe.retrieve("pi_purchase")).willReturn(intent("requires_confirmation", null));

        assertThatThrownBy(() -> execution.confirm(ORG_ID, USER_ID, "session-digest", PURCHASE_ID))
                .isInstanceOfSatisfying(BusinessException.class,
                        error -> assertThat(error.getErrorCode()).isEqualTo(PaymentApprovalErrorCode.REQUIRED));
        verify(stripe, never()).confirm(anyString(), anyString(), anyString());
    }

    @Test
    void Stripeの異なる金額または自動確認Intentを拒む() {
        allowPurchase(null).assignPaymentIntent("pi_purchase");
        given(stripe.retrieve("pi_purchase")).willReturn(
                new Intent("pi_purchase", "cus_org", "pm_selected", 1100L, "jpy",
                        "requires_confirmation", null, "manual", "12", null),
                new Intent("pi_purchase", "cus_org", "pm_selected", 1200L, "jpy",
                        "requires_confirmation", null, "automatic", "12", null));

        for (int attempt = 0; attempt < 2; attempt++) {
            assertThatThrownBy(() -> execution.confirm(ORG_ID, USER_ID, "session-digest", PURCHASE_ID))
                    .isInstanceOfSatisfying(BusinessException.class,
                            error -> assertThat(error.getErrorCode()).isEqualTo(NotificationCreditErrorCode.CHECKOUT_FAILED));
        }
        verify(stripe, never()).confirm(anyString(), anyString(), anyString());
    }

    private NotificationCreditPurchaseEntity allowPurchase(UUID cardId) {
        given(organizationScopeLock.lockActiveSlugById(ORG_ID)).willReturn(Optional.of("team-slug"));
        given(adminLock.lockOrganizationAdmin(USER_ID, ORG_ID)).willReturn(true);
        var purchase = NotificationCreditPurchaseEntity.builder()
                .organizationId(ORG_ID).purchasedByUserId(USER_ID).priceJpy(BigDecimal.valueOf(1200))
                .savedCardId(cardId).stripeCustomerRef("cus_org").paymentMethodRef("pm_selected")
                .paymentSessionDigest("session-digest").paymentConfirmationStep(0)
                .idempotencyKey("purchase-key").build();
        ReflectionTestUtils.setField(purchase, "id", PURCHASE_ID);
        ReflectionTestUtils.setField(purchase, "createdAt", LocalDateTime.now(wallClock));
        given(purchases.findByIdForUpdate(PURCHASE_ID)).willReturn(Optional.of(purchase));
        return purchase;
    }

    private static Intent intent(String status, String actionDigest) {
        return new Intent("pi_purchase", "cus_org", "pm_selected", 1200L, "jpy",
                status, "pi_secret", "manual", "12", actionDigest);
    }
}
