package com.mannschaft.app.mail.outbox;

import com.mannschaft.app.admin.dto.EmailOutboxDetailResponse;
import com.mannschaft.app.admin.dto.EmailOutboxMetricsResponse;
import com.mannschaft.app.admin.dto.EmailOutboxSummaryResponse;
import com.mannschaft.app.auth.service.AuditLogService;
import com.mannschaft.app.common.EncryptionService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.NoSuchElementException;
import java.util.UUID;

/**
 * F09.18 Phase 18-d: SYSTEM_ADMIN 向け outbox 管理サービス実装。
 *
 * <p>payload_json は再設定 URL・OTP・ZIP パスワード等の秘密を含むため復号せず、有無だけを返す。
 * 宛先は復号してもマスクした形だけを返す（CMP-261230-1648）。
 * 閲覧・操作のたびに監査ログを非同期記録する。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class EmailOutboxAdminServiceImpl implements EmailOutboxAdminService {

    private final EmailOutboxRepository outboxRepository;
    private final EncryptionService encryptionService;
    private final AuditLogService auditLogService;
    /** CMP-261021-1341: 再キュー時の {@code next_attempt_at} に使う壁時計（従来の引数なし now() と同じ基準）。 */
    @Qualifier("wallClock")
    private final Clock clock;

    @Override
    public Page<EmailOutboxSummaryResponse> listOutbox(
            String status, String sourceDomain,
            LocalDateTime fromDate, LocalDateTime toDate,
            String toAddress, Pageable pageable) {
        // 宛先は平文のまま検索・記録せず、enqueue と同じ HMAC に変換して突き合わせる。
        // enqueue の形式検証は空白を通さないため、貼り付けで付いた前後の空白は除く。
        byte[] toAddressHash = toAddress == null || toAddress.isBlank()
                ? null
                : EmailAddressHash.of(encryptionService, toAddress.strip());
        return outboxRepository
                .findByFilters(status, sourceDomain, fromDate, toDate, toAddressHash, pageable)
                .map(this::toSummary);
    }

    @Override
    public EmailOutboxDetailResponse getOutboxDetail(
            UUID id, Long operatorUserId, String ipAddress, String userAgent) {
        EmailOutboxEntity entity = outboxRepository.findById(id)
                .orElseThrow(() -> new NoSuchElementException("outbox エントリが存在しません: " + id));

        String maskedToAddress = EmailAddressMasker.mask(decryptToAddress(entity));
        String payloadState = payloadState(entity);

        // 監査ログ: SYSTEM_ADMIN が閲覧した事実を記録（PII 自体はログに含めない）
        auditLogService.record(
                "SYSTEM_ADMIN_EMAIL_OUTBOX_VIEWED",
                operatorUserId, null, null, null,
                ipAddress, userAgent, null,
                "{\"outboxId\":\"" + id + "\"}");

        return new EmailOutboxDetailResponse(
                entity.getId(),
                entity.getStatus(),
                entity.getTemplateKind(),
                entity.getSourceDomain(),
                entity.getSourceEventId(),
                entity.getLocale(),
                maskedToAddress,
                payloadState,
                entity.getRetryCount(),
                entity.getSesMessageId(),
                entity.getCreatedAt(),
                entity.getNextAttemptAt(),
                entity.getSentAt(),
                entity.getLastError());
    }

    @Override
    @Transactional
    public void retryDeadLetter(UUID id, Long operatorUserId, String ipAddress, String userAgent) {
        EmailOutboxEntity entity = outboxRepository.findById(id)
                .orElseThrow(() -> new NoSuchElementException("outbox エントリが存在しません: " + id));

        if (!EmailOutboxStatus.DEAD_LETTER.name().equals(entity.getStatus())) {
            throw new IllegalStateException("状態が DEAD_LETTER ではありません: " + entity.getStatus());
        }
        if (entity.getPayloadJson() == null) {
            throw new EmailOutboxValidationException(
                    EmailOutboxServiceImpl.PAYLOAD_PURGED_ERROR_CODE,
                    "本文の変数が消去済みのため再送できません");
        }

        entity.markPendingForRetry(LocalDateTime.now(clock));
        outboxRepository.save(entity);

        auditLogService.record(
                "SYSTEM_ADMIN_EMAIL_OUTBOX_RETRIED",
                operatorUserId, null, null, null,
                ipAddress, userAgent, null,
                "{\"outboxId\":\"" + id + "\"}");

        log.warn("SYSTEM_ADMIN が outbox エントリをリトライキューに戻した: id={}, operator={}",
                id, operatorUserId);
    }

    @Override
    @Transactional
    public void cancelPending(UUID id, Long operatorUserId, String ipAddress, String userAgent) {
        EmailOutboxEntity entity = outboxRepository.findById(id)
                .orElseThrow(() -> new NoSuchElementException("outbox エントリが存在しません: " + id));

        if (!EmailOutboxStatus.PENDING.name().equals(entity.getStatus())) {
            throw new IllegalStateException("状態が PENDING ではありません: " + entity.getStatus());
        }

        entity.markCancelled();
        outboxRepository.save(entity);

        auditLogService.record(
                "SYSTEM_ADMIN_EMAIL_OUTBOX_CANCELLED",
                operatorUserId, null, null, null,
                ipAddress, userAgent, null,
                "{\"outboxId\":\"" + id + "\"}");

        log.warn("SYSTEM_ADMIN が outbox エントリをキャンセルした: id={}, operator={}",
                id, operatorUserId);
    }

    @Override
    public EmailOutboxMetricsResponse getMetrics() {
        long pending = outboxRepository.countByStatus(EmailOutboxStatus.PENDING.name());
        long sending = outboxRepository.countByStatus(EmailOutboxStatus.SENDING.name());
        long deadLetter = outboxRepository.countByStatus(EmailOutboxStatus.DEAD_LETTER.name());
        long failed = outboxRepository.countByStatus(EmailOutboxStatus.FAILED.name());
        long cancelled = outboxRepository.countByStatus(EmailOutboxStatus.CANCELLED.name());

        LocalDateTime since24h = LocalDateTime.now().minusHours(24);
        long sent24h = outboxRepository.countByStatusSince(EmailOutboxStatus.SENT.name(), since24h);
        long deadLetter24h = outboxRepository.countByStatusSince(EmailOutboxStatus.DEAD_LETTER.name(), since24h);
        long total24h = sent24h + deadLetter24h;
        // 送信実績ゼロなら成功率は null（意味のない 0.0 を返さない設計）
        Double successRate24h = total24h > 0 ? (double) sent24h / total24h : null;

        Long oldestPendingAgeSeconds = outboxRepository
                .findFirstByStatusOrderByCreatedAtAsc(EmailOutboxStatus.PENDING.name())
                .map(e -> Duration.between(e.getCreatedAt(), LocalDateTime.now()).getSeconds())
                .orElse(null);

        return new EmailOutboxMetricsResponse(
                pending, sending, deadLetter, failed, cancelled,
                successRate24h, oldestPendingAgeSeconds);
    }

    // -----------------------------------------------------------------------
    // 内部ヘルパー
    // -----------------------------------------------------------------------

    private EmailOutboxSummaryResponse toSummary(EmailOutboxEntity e) {
        return new EmailOutboxSummaryResponse(
                e.getId(),
                e.getStatus(),
                e.getTemplateKind(),
                e.getSourceDomain(),
                e.getSourceEventId(),
                e.getLocale(),
                payloadState(e),
                e.getRetryCount(),
                e.getCreatedAt(),
                e.getNextAttemptAt(),
                e.getSentAt(),
                e.getLastError());
    }

    /** 本文（テンプレート変数）の有無。中身は返さない。 */
    private String payloadState(EmailOutboxEntity entity) {
        return entity.getPayloadJson() == null
                ? EmailOutboxDetailResponse.PAYLOAD_PURGED
                : EmailOutboxDetailResponse.PAYLOAD_PRESENT;
    }

    /** to_address を復号する。null（GDPR パージ済）の場合は null を返す。 */
    private String decryptToAddress(EmailOutboxEntity entity) {
        if (entity.getToAddress() == null) {
            return null;
        }
        byte[] plain = encryptionService.decryptBytes(entity.getToAddress());
        return new String(plain, StandardCharsets.UTF_8);
    }
}
