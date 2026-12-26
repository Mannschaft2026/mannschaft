package com.mannschaft.app.webhook.service;

import com.mannschaft.app.common.featuregate.ExtendedScopeGate;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Instant;
import java.util.Optional;

/**
 * 送信待ちの行を1件ずつ取って送る（F09.9）。トランザクションは持たず、状態の変更は {@link WebhookDeliveryStore} に任せる。
 *
 * <p>まとめて取ると、遅い宛先を待つ間に後ろの行の claim が期限切れになるので、送る直前に1件だけ取る。
 * 届いたかを記録する前に落ちると同じ {@code event_id} でもう一度送られる（少なくとも1回の配信）。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class WebhookDeliveryWorker {

    private final WebhookDeliveryStore store;
    private final WebhookSubjectResolver subjectResolver;
    private final WebhookSender sender;
    private final ExtendedScopeGate gate;
    private final Clock clock;

    /**
     * 送信待ちが無くなるまで送る。機能が閉じている間は何もしない（行は送信待ちのまま残る）。
     *
     * @param onClaimed 1件取るたびに呼ぶ。まだ待ちがあるかもしれないので、並列に送る仲間を起こすのに使う
     */
    public void drain(Runnable onClaimed) {
        while (!Thread.currentThread().isInterrupted() && gate.isOpen()) {
            Optional<ClaimedWebhookDelivery> delivery = store.claimNext(Instant.now(clock));
            if (delivery.isEmpty()) {
                return;
            }
            onClaimed.run();
            try {
                deliver(delivery.get());
            } catch (RuntimeException e) {
                // 行は送信中のまま残り、回収が送信待ちに戻す。他の行の送信は続ける
                log.error("Webhook の送信処理が途中で失敗（回収後に再送）: {}", delivery.get(), e);
            }
        }
    }

    private void deliver(ClaimedWebhookDelivery delivery) {
        if (!subjectResolver.isStillDeliverable(delivery)) {
            store.discard(delivery, WebhookDeliveryFailure.NO_LONGER_DELIVERABLE);
            return;
        }
        WebhookSendResult result = sender.send(delivery);
        if (Thread.currentThread().isInterrupted()) {
            // サーバーの停止で中断した送信は、宛先の失敗ではない。回収に任せる
            return;
        }
        if (!store.recordResult(delivery, result, Instant.now(clock))) {
            log.warn("Webhook の結果を書かなかった（回収され、別の送信に移っている）: {}", delivery);
        } else if (!result.succeeded()) {
            log.info("Webhook を届けられなかった: {}, status={}, reason={}", delivery, result.responseStatus(),
                    result.failure());
        }
    }
}
