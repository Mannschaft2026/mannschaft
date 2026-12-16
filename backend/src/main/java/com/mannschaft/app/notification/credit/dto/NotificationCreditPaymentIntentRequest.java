package com.mannschaft.app.notification.credit.dto;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import java.util.UUID;

/** 再認証した購入について、保存カードまたは Stripe.js が作成した都度支払手段を指定する。 */
public record NotificationCreditPaymentIntentRequest(
        @NotNull Long packageId,
        @NotNull UUID transactionId,
        UUID savedCardId,
        @Pattern(regexp = "pm_[A-Za-z0-9_]{1,197}") String paymentMethodId
) {}
