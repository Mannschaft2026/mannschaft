package com.mannschaft.app.auth;

import com.mannschaft.app.common.ErrorCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

/** 支払承認の欠落・期限切れ・取引不一致を同じ応答で扱う。 */
@Getter
@RequiredArgsConstructor
public enum PaymentApprovalErrorCode implements ErrorCode {
    REQUIRED("PAYMENT_APPROVAL_001", "購入内容を確認し、本人確認をやり直してください", Severity.WARN);

    private final String code;
    private final String message;
    private final Severity severity;
}
