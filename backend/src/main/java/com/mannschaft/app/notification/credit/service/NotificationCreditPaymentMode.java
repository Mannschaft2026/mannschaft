package com.mannschaft.app.notification.credit.service;

import com.mannschaft.app.auth.PaymentApprovalErrorCode;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.notification.credit.repository.SavedCardRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** 保存カードと再表示しない都度入力を同時に切り替える。 */
@Component
@RequiredArgsConstructor
public class NotificationCreditPaymentMode {
    private final SavedCardRepository cards;

    @Value("${mannschaft.notification-credit.payment-element-enabled:false}")
    private boolean paymentElementEnabled;

    @Value("${mannschaft.notification-credit.saved-card-registration-enabled:false}")
    private boolean savedCardRegistrationEnabled;

    public boolean usesSavedCardRegistration() {
        return paymentElementEnabled && savedCardRegistrationEnabled;
    }

    public boolean usesPaymentElement() {
        return paymentElementEnabled;
    }

    void requireHostedCheckout(Long organizationId) {
        // 切り戻し時も、カードのある Customer を Hosted Checkout へ渡さない。
        if (paymentElementEnabled || cards.existsByOrganizationId(organizationId)) {
            throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
        }
    }
}
