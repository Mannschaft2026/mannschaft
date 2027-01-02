package com.mannschaft.app.admin.dto;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * メール outbox 詳細 API のレスポンス DTO (設計書 §6.2)。
 *
 * <p>payload の中身（再設定 URL・OTP 等の秘密）と宛先の平文は返さない（CMP-261230-1648）。</p>
 */
public record EmailOutboxDetailResponse(
        UUID id,
        String status,
        String templateKind,
        String sourceDomain,
        String sourceEventId,
        String locale,
        String maskedToAddress,     // マスク済宛先 (null = 匿名化済)
        String payloadState,        // "PRESENT" / "PURGED"
        int retryCount,
        String sesMessageId,
        LocalDateTime createdAt,
        LocalDateTime nextAttemptAt,
        LocalDateTime sentAt,
        String lastError
) {

    public static final String PAYLOAD_PRESENT = "PRESENT";
    public static final String PAYLOAD_PURGED = "PURGED";
}
