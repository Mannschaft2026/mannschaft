package com.mannschaft.app.notification.credit.dto;

import jakarta.validation.constraints.NotNull;
import java.util.UUID;

/**
 * 通知クレジット Checkout セッション作成リクエスト。
 *
 * @param packageId 購入するパッケージID
 */
public record NotificationCreditCheckoutRequest(
        @NotNull Long packageId,
        UUID transactionId,
        UUID savedCardId
) {}
