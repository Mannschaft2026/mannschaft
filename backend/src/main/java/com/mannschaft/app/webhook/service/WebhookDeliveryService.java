package com.mannschaft.app.webhook.service;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.PagedResponse;
import com.mannschaft.app.common.paging.PageRequests;
import com.mannschaft.app.webhook.DeliveryStatus;
import com.mannschaft.app.webhook.WebhookErrorCode;
import com.mannschaft.app.webhook.entity.WebhookDeliveryLogEntity;
import com.mannschaft.app.webhook.entity.WebhookEndpointEntity;
import com.mannschaft.app.webhook.repository.WebhookDeliveryLogRepository;
import com.mannschaft.app.webhook.repository.WebhookDeliveryQueueRepository;
import com.mannschaft.app.webhook.repository.WebhookDeliveryQueueRepository.RetryTarget;
import com.mannschaft.app.webhook.repository.WebhookEndpointRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDateTime;

/**
 * Webhook 配信ログの管理サービス。配信ログの照会と手動再送の受け付けを担う（送信そのものは行わない）。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class WebhookDeliveryService {

    private final WebhookEndpointRepository endpointRepository;
    private final WebhookDeliveryLogRepository deliveryLogRepository;
    private final WebhookDeliveryQueueRepository deliveryQueueRepository;
    private final AccessControlService accessControlService;

    // ========================================
    // DTOクラス定義
    // ========================================

    /**
     * 配信ログレスポンスDTO。
     *
     * @param retryCount    これまでに予約した自動再送の回数（0〜3）
     * @param nextAttemptAt 次に送る時刻。status が PENDING・RETRYING のときだけ意味を持つ
     * @param failureReason 直近の失敗の理由。まだ失敗していない・成功した・知らない値のときは null
     */
    public record DeliveryLogResponse(
            Long id,
            Long endpointId,
            String eventType,
            Integer statusCode,
            DeliveryStatus status,
            WebhookDeliveryFailure failureReason,
            int retryCount,
            Instant nextAttemptAt,
            Long durationMs,
            LocalDateTime sentAt
    ) {}

    // ========================================
    // 公開メソッド
    // ========================================

    /**
     * 配信ログを新しい順に1ページ取得する。
     *
     * @param actorUserId 操作者ユーザーID（認可検証用）
     * @param endpointId  エンドポイントID
     * @param page        ページ番号（0始まり）
     * @param size        1ページの件数（共通の上限に丸める）
     * @return 配信ログの1ページ
     */
    public PagedResponse<DeliveryLogResponse> listDeliveryLogs(
            Long actorUserId, Long endpointId, int page, int size) {
        // ★BOLA対策: pathのendpointIdから対象entityを先にfetchし、entity由来のscopeで認可する
        WebhookEndpointEntity endpoint = endpointRepository.findById(endpointId)
                .orElseThrow(() -> new BusinessException(WebhookErrorCode.WEBHOOK_001));
        WebhookScopeTypes.requireValidStored(endpoint.getScopeType());
        accessControlService.checkScopeAdminOnly(actorUserId, endpoint.getScopeId(), endpoint.getScopeType());

        Page<DeliveryLogResponse> logs = deliveryLogRepository
                .findByEndpointIdOrderByCreatedAtDescIdDesc(endpointId, PageRequests.of(page, size))
                .map(this::toDeliveryLogResponse);
        return PagedResponse.of(logs.getContent(), new PagedResponse.PageMeta(
                logs.getTotalElements(), logs.getNumber(), logs.getSize(), logs.getTotalPages()));
    }

    /**
     * 失敗した配信の再送を受け付ける。同じ行・同じ event_id を送信待ちに戻すだけで、送信は待ち行列の処理に任せる。
     *
     * @param actorUserId   操作者ユーザーID（認可検証用）
     * @param deliveryLogId 再送対象の配信ログID
     */
    @Transactional
    public void retryDelivery(Long actorUserId, Long deliveryLogId) {
        // ★BOLA対策: 配信ログの宛先から求めたscopeで認可する
        RetryTarget target = deliveryQueueRepository.findRetryTargetById(deliveryLogId)
                .orElseThrow(() -> new BusinessException(WebhookErrorCode.WEBHOOK_001));
        // 削除済みの宛先は、ADMIN 本人以外には存在しないものとして扱う
        if ("DELETED".equals(target.getEndpointState())
                && !(WebhookScopeTypes.isExact(target.getScopeType()) && accessControlService.canActAsScopeAdminOnly(
                        actorUserId, target.getScopeId(), target.getScopeType()))) {
            throw new BusinessException(WebhookErrorCode.WEBHOOK_001);
        }
        WebhookScopeTypes.requireValidStored(target.getScopeType());
        accessControlService.checkScopeAdminOnly(actorUserId, target.getScopeId(), target.getScopeType());
        if (!"ACTIVE".equals(target.getEndpointState())) {
            throw new BusinessException(WebhookErrorCode.WEBHOOK_018);
        }

        // 行ロックを取ってから状態を見るので、同時に押されても受け付けは1回だけになる
        WebhookDeliveryLogEntity deliveryLog = deliveryLogRepository.findByIdForUpdate(deliveryLogId)
                .orElseThrow(() -> new BusinessException(WebhookErrorCode.WEBHOOK_001));
        if (deliveryLog.getDeliveryStatus() != DeliveryStatus.FAILED) {
            throw new BusinessException(WebhookErrorCode.WEBHOOK_017);
        }
        deliveryLog.requeueManually(Instant.now());

        log.info("Webhook手動再送を受付: deliveryLogId={}, endpointId={}", deliveryLogId, deliveryLog.getEndpointId());
    }

    // ========================================
    // 内部メソッド: DTO変換
    // ========================================

    /**
     * 配信ログエンティティをレスポンスDTOに変換する。
     */
    private DeliveryLogResponse toDeliveryLogResponse(WebhookDeliveryLogEntity e) {
        return new DeliveryLogResponse(
                e.getId(),
                e.getEndpointId(),
                e.getEventType(),
                e.getResponseStatus(),
                e.getDeliveryStatus(),
                WebhookDeliveryFailure.fromStored(e.getErrorMessage()),
                e.getRetryCount(),
                e.getNextAttemptAt(),
                null, // durationMsはエンティティに未定義のためnull
                e.getCreatedAt()
        );
    }
}
