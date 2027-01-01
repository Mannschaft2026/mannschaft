package com.mannschaft.app.webhook.service;

/** 配信1件を外部へ送る。トランザクションの外で呼ぶ。 */
public interface WebhookSender {

    /** 送って結果を返す。届かなかったときも例外を投げず、分類した理由を返す。 */
    WebhookSendResult send(ClaimedWebhookDelivery delivery);
}
