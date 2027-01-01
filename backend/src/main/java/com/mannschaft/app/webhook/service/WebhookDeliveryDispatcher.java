package com.mannschaft.app.webhook.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.concurrent.Executor;

/**
 * 専用プール {@code webhook-delivery-pool} で送信を始める（F09.9）。
 *
 * <p>始められないとき（プールが埋まっている）は捨ててよい。動いている worker が待ちを空にするまで続け、
 * 取りこぼしても5秒ごとの poller が拾う。</p>
 */
@Slf4j
@Component
public class WebhookDeliveryDispatcher {

    private final Executor pool;
    private final WebhookDeliveryWorker worker;
    private final boolean wakeEnabled;

    public WebhookDeliveryDispatcher(@Qualifier("webhook-delivery-pool") Executor pool, WebhookDeliveryWorker worker,
                                     @Value("${mannschaft.webhook.delivery.wake-enabled:true}") boolean wakeEnabled) {
        this.pool = pool;
        this.worker = worker;
        this.wakeEnabled = wakeEnabled;
    }

    /** 記録した直後に呼び、poller を待たずに送信を始める（試験では設定で止める）。 */
    public void wakeUp() {
        if (wakeEnabled) {
            start();
        }
    }

    /** worker を1つ動かす。待ちがある限り、動いた worker が次の worker を起こしてプールの上限まで増える。 */
    public void start() {
        pool.execute(() -> {
            try {
                worker.drain(this::start);
            } catch (RuntimeException e) {
                log.error("Webhook の送信待ちを取れなかった（次の poller で再試行）", e);
            }
        });
    }
}
