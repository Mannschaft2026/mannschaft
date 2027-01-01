package com.mannschaft.app.webhook.service;

import com.mannschaft.app.webhook.entity.WebhookDeliveryLogEntity;
import com.mannschaft.app.webhook.entity.WebhookEndpointEntity;
import com.mannschaft.app.webhook.event.WebhookEndpointAutoDisabledReliableEvent;
import com.mannschaft.app.webhook.repository.WebhookDeliveryQueueRepository;
import com.mannschaft.app.webhook.repository.WebhookEndpointRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * 送信 Webhook の待ち行列の状態を変える窓口（記録・claim・結果の反映・送らずに終える・回収）。
 *
 * <p>どの操作も独立した短いトランザクション（REQUIRES_NEW）で、HTTP の送信を跨がない。分離レベルは READ COMMITTED にする。
 * REPEATABLE READ だと claim が索引の隙間もロックし、並行する claim どうしで循環待ちになるため
 * （{@code TeamNotificationOutboxSource} と同じ理由）。</p>
 *
 * <p>ロックの順は「宛先 → 配信ログ」。回収と記録はログ側から取るので、結果の反映とぶつかることがある。送った結果を失うと
 * もう一度送ることになるため、結果の反映はロックの競合を短く待って再試行する。</p>
 */
@Slf4j
@Component
public class WebhookDeliveryStore {

    /** この時間を過ぎても送れなかった行は、送らずに終える（送信予定の時刻から数える）。 */
    static final Duration UNSENT_LIMIT = Duration.ofHours(24);

    /**
     * claim からこの時間を過ぎた行は、送信中に止まったものとみなして送信待ちに戻す。
     * 1回の送信の全体上限 {@link WebhookHttpSender#MAX_TIMEOUT} より必ず長くする。短いと送信中の行を二重に送る。
     */
    static final Duration CLAIM_TIMEOUT = Duration.ofMinutes(2);

    private static final int LOCK_ATTEMPTS = 5;
    private static final long LOCK_RETRY_WAIT_MS = 50;

    private final WebhookDeliveryQueueRepository queueRepository;
    private final WebhookEndpointRepository endpointRepository;
    private final ApplicationEventPublisher eventPublisher;
    private final TransactionTemplate tx;

    public WebhookDeliveryStore(WebhookDeliveryQueueRepository queueRepository,
                                WebhookEndpointRepository endpointRepository,
                                ApplicationEventPublisher eventPublisher,
                                PlatformTransactionManager transactionManager) {
        this.queueRepository = queueRepository;
        this.endpointRepository = endpointRepository;
        this.eventPublisher = eventPublisher;
        this.tx = new TransactionTemplate(transactionManager);
        this.tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    /** 宛先ごとに送信待ちの行を作る。同じ宛先・同じ {@code eventId} の行が既にあれば何もしない。 */
    public void insertPending(List<Long> endpointIds, String eventType, UUID eventId, String payload, Instant now) {
        tx.executeWithoutResult(status -> endpointIds.forEach(
                id -> queueRepository.insertIfAbsent(id, eventType, eventId, payload, now)));
    }

    /**
     * 送信時刻の来た行を1件取り、送信中にする。24時間を過ぎた行と、停止・削除済みの宛先の行は、送らずに FAILED にして
     * 次を探す。claim と同じトランザクションで期限を見るので、送るたびにサーバーを落とす行が先頭に残り続けることもない。
     */
    public Optional<ClaimedWebhookDelivery> claimNext(Clock clock) {
        while (true) {
            // 送らずに終える行が続くと時間がたつ。古い時刻で claim すると回収が早まり、二重に送ってしまう
            Instant now = Instant.now(clock);
            Optional<ClaimStep> step = tx.execute(status -> claimStep(now));
            if (step.isEmpty()) {
                return Optional.empty();
            }
            if (step.get().claimed() != null) {
                return Optional.of(step.get().claimed());
            }
        }
    }

    private Optional<ClaimStep> claimStep(Instant now) {
        return queueRepository.lockNextDue(now).map(row -> {
            if (now.isAfter(row.getNextAttemptAt().plus(UNSENT_LIMIT))) {
                return discarded(row, WebhookDeliveryFailure.EXPIRED);
            }
            WebhookEndpointEntity endpoint = endpointRepository.findById(row.getEndpointId())
                    .filter(WebhookEndpointEntity::isActive).orElse(null);
            if (endpoint == null) {
                return discarded(row, WebhookDeliveryFailure.ENDPOINT_STOPPED);
            }
            UUID token = UUID.randomUUID();
            row.claim(token, now);
            return new ClaimStep(new ClaimedWebhookDelivery(row.getId(), token, row.getEventId(), row.getEventType(),
                    row.getRequestPayload(), endpoint.getId(), endpoint.getScopeType(), endpoint.getScopeId(),
                    endpoint.getUrl(), endpoint.getSigningSecret(), endpoint.getTimeoutMs(), endpoint.getDeliveryFormat()));
        });
    }

    private static ClaimStep discarded(WebhookDeliveryLogEntity row, WebhookDeliveryFailure reason) {
        row.markDiscarded(reason.name());
        log.info("Webhook を送らずに終了: logId={}, endpointId={}, reason={}", row.getId(), row.getEndpointId(), reason);
        return new ClaimStep(null);
    }

    /** claim の1歩。{@code claimed} が null なら、送らずに終えた行だった。 */
    private record ClaimStep(ClaimedWebhookDelivery claimed) {
    }

    /**
     * 送信の結果を反映する。回収などで世代が変わっていれば何もしない。
     *
     * <p>数えるのは再送し尽くした最終失敗だけ。連続回数が上限に達したら、同じトランザクションで宛先を止め、
     * 残りの待ち行を FAILED にし（再開したときの一斉送信を防ぐ）、通知のイベントを出す。</p>
     *
     * @return 反映したら true
     */
    public boolean recordResult(ClaimedWebhookDelivery delivery, WebhookSendResult result, Instant now) {
        return retryOnLockConflict(() -> {
            // 失敗回数は宛先の行ロックの中で数える。削除済みなら空
            WebhookEndpointEntity endpoint = endpointRepository.findByIdForUpdate(delivery.endpointId()).orElse(null);
            return queueRepository.applyClaimedResult(delivery.logId(), delivery.claimToken(),
                    row -> apply(row, endpoint, result, now)) > 0;
        });
    }

    private void apply(WebhookDeliveryLogEntity row, WebhookEndpointEntity endpoint, WebhookSendResult result,
                       Instant now) {
        if (result.succeeded()) {
            row.markSucceeded(result.responseStatus());
            if (endpoint != null) {
                endpoint.resetFailureCount();
            }
            return;
        }
        boolean finalFailure = row.markFailed(result.responseStatus(), result.failure().name(), now);
        if (endpoint == null || (!finalFailure && !endpoint.isActive())) {
            if (!finalFailure) {
                // 送っている間に止められた宛先へは再送しない
                row.markDiscarded(WebhookDeliveryFailure.ENDPOINT_STOPPED.name());
            }
            return;
        }
        if (finalFailure && endpoint.recordFinalFailure(now)) {
            int discarded = queueRepository.discardWaiting(endpoint.getId(),
                    WebhookDeliveryFailure.ENDPOINT_STOPPED.name(), now);
            boolean team = "TEAM".equals(endpoint.getScopeType());
            eventPublisher.publishEvent(WebhookEndpointAutoDisabledReliableEvent.of(endpoint.getId(),
                    team ? endpoint.getScopeId() : null, team ? null : endpoint.getScopeId(), now));
            log.warn("Webhook の宛先を自動停止: endpointId={}, 送らずに終了した待ち行={}", endpoint.getId(), discarded);
        }
    }

    /** claim した行を、送らずに FAILED で終える。宛先の失敗回数には数えない。 */
    public boolean discard(ClaimedWebhookDelivery delivery, WebhookDeliveryFailure reason) {
        return retryOnLockConflict(() -> queueRepository.applyClaimedResult(delivery.logId(), delivery.claimToken(),
                row -> row.markDiscarded(reason.name())) > 0);
    }

    /** 送信中のまま止まった行を送信待ちに戻す。 */
    public int releaseExpiredClaims(Instant now) {
        return retryOnLockConflict(() -> queueRepository.releaseExpiredClaims(now.minus(CLAIM_TIMEOUT), now));
    }

    private <T> T retryOnLockConflict(Supplier<T> action) {
        for (int attempt = 1; ; attempt++) {
            try {
                return tx.execute(status -> action.get());
            } catch (ConcurrencyFailureException e) {
                if (attempt >= LOCK_ATTEMPTS) {
                    throw e;
                }
                log.warn("Webhook の待ち行列の更新がロックの競合で巻き戻ったので再試行: attempt={}", attempt);
                try {
                    Thread.sleep(LOCK_RETRY_WAIT_MS * attempt);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
            }
        }
    }
}
