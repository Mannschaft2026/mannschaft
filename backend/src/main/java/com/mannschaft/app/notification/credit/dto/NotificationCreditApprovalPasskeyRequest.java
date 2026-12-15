package com.mannschaft.app.notification.credit.dto;

import com.mannschaft.app.auth.dto.WebAuthnReauthenticateCompleteRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import java.util.UUID;

/** 購入内容と本人のパスキー署名を確認する。 */
public record NotificationCreditApprovalPasskeyRequest(@NotNull Long packageId, @NotNull UUID transactionId,
                                                       @NotNull @Valid WebAuthnReauthenticateCompleteRequest assertion, UUID savedCardId) { }
