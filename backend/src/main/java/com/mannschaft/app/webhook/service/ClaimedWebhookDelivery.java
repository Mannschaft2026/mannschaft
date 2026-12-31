package com.mannschaft.app.webhook.service;

import com.mannschaft.app.webhook.WebhookDeliveryFormat;

import java.util.UUID;

/**
 * 送信のために取った（claim した）配信1件。トランザクションの外へ持ち出すので、Entity ではなく値だけを運ぶ。
 *
 * @param claimToken     この送信の世代。結果はこの値が一致するときだけ書ける
 * @param payload        記録した共通形式の本文。宛先の形式への変換は {@link WebhookHttpSender} が送る直前に行う
 * @param deliveryFormat 宛先の、取った時点の本文の形式
 */
public record ClaimedWebhookDelivery(Long logId, UUID claimToken, String eventId, String eventType, String payload,
                                     Long endpointId, String scopeType, Long scopeId,
                                     String url, String signingSecret, int timeoutMs,
                                     WebhookDeliveryFormat deliveryFormat) {

    /** URL と署名鍵は秘密なので、ログへ出しても漏れない形にする。 */
    @Override
    public String toString() {
        return "ClaimedWebhookDelivery[logId=" + logId + ", endpointId=" + endpointId + ", eventId=" + eventId + "]";
    }
}
