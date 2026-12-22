package com.mannschaft.app.notification.credit.dto;

import jakarta.validation.constraints.NotNull;
import java.util.UUID;

/** サーバーが準備した購入の本人確認要求。 */
public record NotificationCreditApprovalRequest(@NotNull Long packageId, @NotNull UUID transactionId, UUID savedCardId) { }
