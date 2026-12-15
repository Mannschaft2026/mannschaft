package com.mannschaft.app.notification.credit.service;

import com.stripe.exception.StripeException;
import com.stripe.model.PaymentMethod;
import com.stripe.net.RequestOptions;
import org.springframework.stereotype.Component;

/** Stripe 側の取り外し状態を確認する。 */
@Component
class StripeSavedCardDetachGateway implements SavedCardDetachGateway {

    @Override
    public void detach(String paymentMethodId, String expectedCustomerId, String idempotencyKey) {
        try {
            var method = PaymentMethod.retrieve(paymentMethodId, requestOptions().build());
            if (method.getCustomer() != null) {
                if (!method.getCustomer().equals(expectedCustomerId)) {
                    throw new CustomerMismatchException();
                }
                var detached = method.detach(requestOptions().setIdempotencyKey(idempotencyKey).build());
                if (detached.getCustomer() != null) {
                    throw new IllegalStateException("Stripe の保存カードが取り外されていません");
                }
            }
        } catch (StripeException e) {
            // 404 だけでは Stripe アカウントの設定違いと区別できないため、完了にはしない。
            throw new IllegalStateException("Stripe の保存カードを取り外せませんでした", e);
        }
    }

    /** バッチログは機微な値を出さずに照合が必要な失敗を識別する。 */
    static final class CustomerMismatchException extends IllegalStateException {
        CustomerMismatchException() {
            super("Stripe の保存カードが組織 Customer と一致しません");
        }
    }

    private RequestOptions.RequestOptionsBuilder requestOptions() {
        return RequestOptions.builder().setConnectTimeout(3000).setReadTimeout(5000).setMaxNetworkRetries(0);
    }
}
