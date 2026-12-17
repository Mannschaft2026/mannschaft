package com.mannschaft.app.payment.stripe;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.util.SessionHashUtil;
import com.mannschaft.app.notification.credit.error.NotificationCreditErrorCode;
import com.stripe.exception.CardException;
import com.stripe.exception.StripeException;
import com.stripe.model.PaymentIntent;
import com.stripe.model.PaymentMethod;
import com.stripe.net.RequestOptions;
import com.stripe.param.PaymentIntentCancelParams;
import com.stripe.param.PaymentIntentConfirmParams;
import com.stripe.param.PaymentIntentCreateParams;
import java.util.Map;
import java.util.Objects;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/** 通知クレジット専用の手動確認 PaymentIntent。ブラウザからの確定を許可しない。 */
@Component
@Slf4j
public class StripeNotificationCreditPaymentIntents {
    public static final String PURCHASE_METADATA = "notificationCreditPurchaseId";
    private static final int CONNECT_TIMEOUT_MILLIS = 5_000;
    private static final int READ_TIMEOUT_MILLIS = 15_000;

    public record Intent(String id, String customer, String paymentMethod, Long amount, String currency,
                         String status, String clientSecret, String confirmationMethod, String purchaseId, String actionDigest) {
        // Stripeの秘密値を誤って文字列として出力しない。
        @Override
        public String toString() {
            return "Intent[id=" + id + ", status=" + status + "]";
        }
    }

    public Intent create(Long purchaseId, String customer, String paymentMethod, long amount, String key) {
        var params = PaymentIntentCreateParams.builder()
                .setAmount(amount)
                .setCurrency("jpy")
                .setCustomer(customer)
                .setPaymentMethod(paymentMethod)
                .addPaymentMethodType("card")
                .setConfirmationMethod(PaymentIntentCreateParams.ConfirmationMethod.MANUAL)
                .setConfirm(false)
                .setPaymentMethodOptions(PaymentIntentCreateParams.PaymentMethodOptions.builder()
                        .setCard(PaymentIntentCreateParams.PaymentMethodOptions.Card.builder()
                                .setSetupFutureUsage(PaymentIntentCreateParams.PaymentMethodOptions.Card.SetupFutureUsage.NONE)
                                .build())
                        .build())
                .putMetadata(PURCHASE_METADATA, purchaseId.toString())
                .build();
        try {
            return view(PaymentIntent.create(params, options("ncp-create-" + key)));
        } catch (StripeException ex) {
            throw failure("create", ex);
        }
    }

    public Intent retrieve(String paymentIntentId) {
        try {
            return view(PaymentIntent.retrieve(paymentIntentId, options(null)));
        } catch (StripeException ex) {
            throw failure("retrieve", ex);
        }
    }

    public Intent confirm(String paymentIntentId, String returnUrl, String key) {
        var params = PaymentIntentConfirmParams.builder()
                .setUseStripeSdk(true)
                .setReturnUrl(returnUrl)
                .build();
        try {
            var intent = new PaymentIntent();
            intent.setId(paymentIntentId);
            return view(intent.confirm(params, options("ncp-confirm-" + key)));
        } catch (CardException ex) {
            // カード拒否では Stripe が確定後の PI ステータスを返す。
            var stripeError = ex.getStripeError();
            if (stripeError != null && stripeError.getPaymentIntent() != null) {
                return view(stripeError.getPaymentIntent());
            }
            throw failure("confirm", ex);
        } catch (StripeException ex) {
            throw failure("confirm", ex);
        }
    }

    public void requireCardOwnership(String paymentMethodId, String expectedCustomer) {
        try {
            var method = PaymentMethod.retrieve(paymentMethodId, options(null));
            if (!Objects.equals(expectedCustomer, method.getCustomer()) || !"card".equals(method.getType())) {
                throw new BusinessException(CommonErrorCode.COMMON_002);
            }
        } catch (StripeException ex) {
            if (Integer.valueOf(404).equals(ex.getStatusCode())) {
                throw new BusinessException(CommonErrorCode.COMMON_002);
            }
            throw failure("get-card", ex);
        }
    }

    /** 確定済みの結果はWebhookに委ね、それ以外は Stripe の許す範囲で取消す。 */
    public void cancelIfUnsettled(String paymentIntentId) {
        try {
            var intent = PaymentIntent.retrieve(paymentIntentId, options(null));
            if (!"succeeded".equals(intent.getStatus()) && !"canceled".equals(intent.getStatus())) {
                // 取消済み状態を再照会できる。取り消せない processing の応答を冪等キーに残さない。
                intent.cancel(PaymentIntentCancelParams.builder().build(), options(null));
            }
        } catch (StripeException ex) {
            throw failure("cancel", ex);
        }
    }

    private static RequestOptions options(String idempotencyKey) {
        return RequestOptions.builder()
                .setConnectTimeout(CONNECT_TIMEOUT_MILLIS)
                .setReadTimeout(READ_TIMEOUT_MILLIS)
                .setMaxNetworkRetries(0)
                .setIdempotencyKey(idempotencyKey)
                .build();
    }

    private static Intent view(PaymentIntent intent) {
        Map<String, String> metadata = intent.getMetadata();
        return new Intent(intent.getId(), intent.getCustomer(), intent.getPaymentMethod(), intent.getAmount(),
                intent.getCurrency(), intent.getStatus(), intent.getClientSecret(), intent.getConfirmationMethod(),
                metadata == null ? null : metadata.get(PURCHASE_METADATA),
                intent.getNextAction() == null ? null : SessionHashUtil.hash(intent.getNextAction().toJson()));
    }

    private static BusinessException failure(String operation, StripeException ex) {
        log.warn("通知クレジット決済のStripe操作が失敗: operation={}, code={}, requestId={}",
                operation, ex.getCode(), ex.getRequestId());
        return new BusinessException(NotificationCreditErrorCode.CHECKOUT_FAILED);
    }
}
