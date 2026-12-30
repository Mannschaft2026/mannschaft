package com.mannschaft.app.auth.service;

import com.mannschaft.app.auth.AuditEventCategory;
import com.mannschaft.app.auth.AuditEventType;
import com.mannschaft.app.auth.dto.AuditLogResponse;
import com.mannschaft.app.auth.entity.AuditLogEntity;
import com.mannschaft.app.auth.repository.AuditLogRepository;
import com.mannschaft.app.common.CursorPagedResponse;
import com.mannschaft.app.common.PagedResponse;
import com.mannschaft.app.supportaccess.context.SupportAccessContext;
import com.mannschaft.app.supportaccess.context.SupportAccessContextHolder;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

/**
 * 監査ログサービス（ファサード）。
 *
 * <p>書き込みは非同期 fire-and-forget でこのクラス内に保持。
 * 参照系（SYSTEM_ADMIN / 本人 / チーム / 組織 / ソース別）は
 * {@link AuditLogQueryService} に委譲する。public シグネチャは従来通り維持。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AuditLogService {

    private final AuditLogRepository auditLogRepository;
    private final AuditLogQueryService auditLogQueryService;
    private final AuditLogStrictWriter auditLogStrictWriter;

    /** 確実配信で扱う確定済みの支払監査。書込み失敗は再配信のため呼出元へ伝播させる。 */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void recordPaymentRequestPaidOnce(UUID advanceId, Long payerUserId, Long organizationId,
            String metadata, Instant paidAt) {
        auditLogRepository.insertFromPublication(advanceId.toString(), AuditEventType.PAYMENT_REQUEST_PAID.name(),
                payerUserId, organizationId, metadata, paidAt.getEpochSecond());
    }

    // ─────────────────────────────────────────────
    // 書き込み（非同期・fire-and-forget）
    // ─────────────────────────────────────────────

    /**
     * 監査ログを非同期で記録する。失敗してもメイン処理を止めない。
     *
     * @param eventType      イベント種別
     * @param userId         操作ユーザーID（null可: バッチ処理）
     * @param targetUserId   対象ユーザーID（null可）
     * @param teamId         チームコンテキスト（null可）
     * @param organizationId 組織コンテキスト（null可）
     * @param ipAddress      操作元IPアドレス（null可）
     * @param userAgent      操作元UserAgent（null可）
     * @param sessionHash    SHA-256(refresh_token_jti)（null可）
     * @param metadata       イベント固有補足情報JSON文字列（null可）
     */
    @Async
    public void record(String eventType, Long userId, Long targetUserId,
                       Long teamId, Long organizationId,
                       String ipAddress, String userAgent, String sessionHash,
                       String metadata) {
        // 自己呼び出しのためプロキシを経由しない＝非同期スレッド上でそのまま実行される。
        recordSync(eventType, userId, targetUserId, teamId, organizationId,
                ipAddress, userAgent, sessionHash, metadata);
    }

    /**
     * 監査ログを<b>呼び出しスレッドで同期に</b>記録する。失敗してもメイン処理を止めない。
     *
     * <p>{@link #record} は {@code @Async} であり「操作は成功したのに監査行がまだ無い」時間窓が開く。
     * 閲覧・参照系の監査のように、応答を返した時点で監査が残っていることを要件とする呼び出し元
     * （F20.1 課金履歴の {@code BILLING_INVOICE_VIEWED} 等）は本メソッドを使う。</p>
     *
     * <p>他ドメインから監査を書く経路は本 Service に限る。{@code AuditLogRepository} /
     * {@code AuditLogEntity} を直接触るとドメイン越境となり
     * {@code CrossDomainRepositoryDependencyArchTest}（D-5）・
     * {@code CrossDomainEntityImportArchTest}（D-1）が拒否する。</p>
     *
     * <p>引数の意味は {@link #record} と同一。</p>
     */
    public void recordSync(String eventType, Long userId, Long targetUserId,
                           Long teamId, Long organizationId,
                           String ipAddress, String userAgent, String sessionHash,
                           String metadata) {
        recordSync(eventType, userId, targetUserId, teamId, organizationId,
                ipAddress, userAgent, sessionHash, metadata, null);
    }

    /** 操作原本の確定時刻をJPA列の保持形式で指定する場合の監査記録。 */
    public void recordSync(String eventType, Long userId, Long targetUserId,
                           Long teamId, Long organizationId,
                           String ipAddress, String userAgent, String sessionHash,
                           String metadata, LocalDateTime createdAt) {
        try {
            AuditLogEntity entity = buildEntity(eventType, userId, targetUserId, teamId, organizationId,
                    ipAddress, userAgent, sessionHash, metadata, createdAt);
            if (SupportAccessContextHolder.isActive()) {
                // F10.9 代理閲覧中は呼び出し元の業務 TX の接続が READ ONLY のため、その TX に参加すると INSERT が失敗して
                // 監査が消える。独立した書込可能な TX（REQUIRES_NEW・別 Bean）で書く。
                auditLogStrictWriter.write(entity);
            } else {
                auditLogRepository.save(entity);
            }
        } catch (Exception e) {
            log.error("監査ログ書き込み失敗: eventType={}, userId={}", eventType, userId, e);
        }
    }

    /**
     * 監査ログを<b>呼び出し元から独立した TX</b>（REQUIRES_NEW・書込可能な接続）で同期に書き、<b>失敗は例外で返す</b>。
     *
     * <p>{@link #recordSync} は失敗を握りつぶす（メイン処理を止めない）契約のため、監査の欠落を許さない呼び出し元
     * （F10.9 サポート閲覧の監査 outbox の反映）は本メソッドを使い、失敗時は自分で再試行する。</p>
     *
     * @throws RuntimeException 書込に失敗した場合（呼び出し元は再試行の対象として扱う）
     */
    public void recordStrict(String eventType, Long userId, Long targetUserId, String metadata) {
        auditLogStrictWriter.write(buildEntity(eventType, userId, targetUserId, null, null,
                null, null, null, metadata, null));
    }

    private static AuditLogEntity buildEntity(String eventType, Long userId, Long targetUserId,
                                              Long teamId, Long organizationId,
                                              String ipAddress, String userAgent, String sessionHash,
                                              String metadata, LocalDateTime createdAt) {
        // F10.9 サポート閲覧中は、本人の視点の操作でも記録の actor を運営者にし、本人は targetUserId へ移す。
        // metadata に grantId を残す（誰が・どの許可で・誰の視点で行ったかを監査から辿れるようにする）。
        SupportAccessContext supportAccess = SupportAccessContextHolder.get().orElse(null);
        if (supportAccess != null && !supportAccess.operatorUserId().equals(userId)) {
            Long originalUserId = userId;
            userId = supportAccess.operatorUserId();
            if (targetUserId == null) {
                targetUserId = originalUserId != null ? originalUserId : supportAccess.targetUserId();
            }
            metadata = withSupportAccessGrantId(metadata, supportAccess);
        }
        return AuditLogEntity.builder()
                .eventType(eventType)
                .userId(userId)
                .targetUserId(targetUserId)
                .teamId(teamId)
                .organizationId(organizationId)
                .ipAddress(ipAddress)
                .userAgent(userAgent)
                .sessionHash(sessionHash)
                .metadata(metadata)
                .createdAt(createdAt)
                .build();
    }

    /** metadata（JSON オブジェクト文字列・null 可）へ supportAccessGrantId を足す。JSON でない文字列は original に包む。 */
    private static String withSupportAccessGrantId(String metadata, SupportAccessContext context) {
        String grantField = "\"supportAccessGrantId\":\"" + context.grantId() + "\"";
        if (metadata == null || metadata.isBlank()) {
            return "{" + grantField + "}";
        }
        String trimmed = metadata.trim();
        if (trimmed.startsWith("{") && trimmed.endsWith("}")) {
            String inner = trimmed.substring(1, trimmed.length() - 1).trim();
            return inner.isEmpty() ? "{" + grantField + "}" : "{" + grantField + "," + inner + "}";
        }
        String escaped = trimmed.replace("\\", "\\\\").replace("\"", "\\\"");
        return "{" + grantField + ",\"original\":\"" + escaped + "\"}";
    }

    // ─────────────────────────────────────────────
    // 参照系（AuditLogQueryService への委譲）
    //
    // public シグネチャは従来通り維持し、内部実装のみ移譲する。
    // Controller / 他サービスからの呼び出しは変更不要。
    // ─────────────────────────────────────────────

    /** {@link AuditLogQueryService#getAdminLogs} に委譲。 */
    public PagedResponse<AuditLogResponse> getAdminLogs(
            Long requestUserId,
            Long filterUserId, Long filterTargetId, Long filterTeamId, Long filterOrgId,
            List<String> eventTypes, List<AuditEventCategory> eventCategories, String sessionHash,
            LocalDateTime from, LocalDateTime to,
            int page, int size) {
        return auditLogQueryService.getAdminLogs(
                requestUserId, filterUserId, filterTargetId, filterTeamId, filterOrgId,
                eventTypes, eventCategories, sessionHash, from, to, page, size);
    }

    /** {@link AuditLogQueryService#getMyLogs} に委譲。 */
    public CursorPagedResponse<AuditLogResponse> getMyLogs(
            Long userId, List<String> eventTypes,
            List<AuditEventCategory> eventCategories,
            LocalDateTime from, LocalDateTime to,
            String cursor, int limit) {
        return auditLogQueryService.getMyLogs(
                userId, eventTypes, eventCategories, from, to, cursor, limit);
    }

    /** {@link AuditLogQueryService#getTeamAuditLogs} に委譲。 */
    public CursorPagedResponse<AuditLogResponse> getTeamAuditLogs(
            Long requestUserId,
            Long teamId,
            Long filterUserId,
            List<String> eventTypes,
            List<AuditEventCategory> eventCategories,
            LocalDateTime from,
            LocalDateTime to,
            String cursor,
            int limit) {
        return auditLogQueryService.getTeamAuditLogs(
                requestUserId, teamId, filterUserId,
                eventTypes, eventCategories, from, to, cursor, limit);
    }

    /** {@link AuditLogQueryService#getOrganizationAuditLogs} に委譲。 */
    public CursorPagedResponse<AuditLogResponse> getOrganizationAuditLogs(
            Long requestUserId,
            Long orgId,
            Long filterUserId,
            List<String> eventTypes,
            List<AuditEventCategory> eventCategories,
            LocalDateTime from,
            LocalDateTime to,
            String cursor,
            int limit) {
        return auditLogQueryService.getOrganizationAuditLogs(
                requestUserId, orgId, filterUserId,
                eventTypes, eventCategories, from, to, cursor, limit);
    }

    /** {@link AuditLogQueryService#findBySourceAndSourceId} に委譲。 */
    public List<AuditLogResponse> findBySourceAndSourceId(String source, Long sourceId, int limit) {
        return auditLogQueryService.findBySourceAndSourceId(source, sourceId, limit);
    }
}
