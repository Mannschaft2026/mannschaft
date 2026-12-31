package com.mannschaft.app.webhook.service;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.NameResolverService;
import com.mannschaft.app.common.ratelimit.ValkeyRateLimiter;
import com.mannschaft.app.webhook.WebhookDeliveryFormat;
import com.mannschaft.app.webhook.WebhookErrorCode;
import com.mannschaft.app.webhook.entity.WebhookEndpointEntity;
import com.mannschaft.app.webhook.repository.WebhookEndpointRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

/**
 * 送信 Webhook のテスト送信。その場で1回だけ送り、結果を返す（F09.9）。
 *
 * <p>本物の配信と同じ送信部品（接続先の検査・署名・本文の形式）を使うが、待ち行列は通さない。配信ログにも宛先の失敗回数にも
 * 何も残さず、再送もしない。最大30秒かかる送信の間に DB の接続を持たないよう、このクラスには
 * {@code @Transactional} を付けない。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class WebhookTestSendService {

    private static final String RATE_LIMIT_ZONE = "webhook-test-send";
    private static final int RATE_LIMIT = 5;
    private static final Duration RATE_LIMIT_WINDOW = Duration.ofMinutes(1);

    private final WebhookEndpointRepository endpointRepository;
    private final AccessControlService accessControlService;
    private final NameResolverService nameResolverService;
    private final WebhookPayloadFactory payloadFactory;
    private final WebhookSender sender;
    private final ValkeyRateLimiter rateLimiter;
    private final Clock clock;

    /**
     * テスト送信の結果。
     *
     * @param success        2xx が返ったら true
     * @param statusCode     HTTP の応答。応答が無かったら null
     * @param failureReason  失敗の理由。成功なら null
     * @param deliveryFormat 送った本文の形式
     */
    public record WebhookTestSendResponse(
            boolean success,
            Integer statusCode,
            WebhookDeliveryFailure failureReason,
            WebhookDeliveryFormat deliveryFormat
    ) {}

    /**
     * 宛先へテスト用の本文を1回送る。停止中の宛先にも送れる。届かなくても例外にせず、理由を返す。
     *
     * @param actorUserId 操作者ユーザーID（認可検証用）
     * @param endpointId  エンドポイントID
     */
    public WebhookTestSendResponse send(Long actorUserId, Long endpointId) {
        // ★BOLA対策: pathのidから対象を先に引き、対象由来のscopeで認可する
        WebhookEndpointEntity endpoint = endpointRepository.findById(endpointId)
                .orElseThrow(() -> new BusinessException(WebhookErrorCode.WEBHOOK_001));
        String scopeType = endpoint.getScopeType();
        Long scopeId = endpoint.getScopeId();
        WebhookScopeTypes.requireValidStored(scopeType);
        accessControlService.checkScopeAdminOnly(actorUserId, scopeId, scopeType);
        if (!rateLimiter.tryConsume(RATE_LIMIT_ZONE, "endpoint:" + endpointId, RATE_LIMIT, RATE_LIMIT_WINDOW)
                .allowed()) {
            throw new BusinessException(WebhookErrorCode.WEBHOOK_012);
        }
        // 本物の配信と同じく、削除済みのチーム・組織からは送らない
        String slug = nameResolverService.resolveScopeSlug(scopeType, scopeId);
        if (slug == null) {
            throw new BusinessException(WebhookErrorCode.WEBHOOK_001);
        }

        UUID eventId = UUID.randomUUID();
        String payload = payloadFactory.createTest(scopeType, nameResolverService.resolveScopeName(scopeType, scopeId),
                slug, eventId, Instant.now(clock));
        // 配信ログの行は無いので、行の ID と claim の世代は null
        WebhookSendResult result = sender.send(new ClaimedWebhookDelivery(null, null, eventId.toString(),
                WebhookPayloadFactory.TEST_EVENT_TYPE, payload, endpointId, scopeType, scopeId, endpoint.getUrl(),
                endpoint.getSigningSecret(), endpoint.getTimeoutMs(), endpoint.getDeliveryFormat()));
        log.info("Webhook のテスト送信: endpointId={}, status={}, reason={}", endpointId, result.responseStatus(),
                result.failure());
        return new WebhookTestSendResponse(result.succeeded(), result.responseStatus(), result.failure(),
                endpoint.getDeliveryFormat());
    }
}
