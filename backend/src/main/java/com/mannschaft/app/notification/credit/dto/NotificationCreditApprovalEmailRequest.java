package com.mannschaft.app.notification.credit.dto;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import java.util.UUID;

/** 購入の登録メールOTPを照合する。 */
public record NotificationCreditApprovalEmailRequest(@NotNull Long packageId, @NotNull UUID transactionId,
                                                     @NotBlank @Pattern(regexp = "\\d{6}") String code, UUID savedCardId) { }
