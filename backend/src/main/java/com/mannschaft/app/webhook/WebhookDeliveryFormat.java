package com.mannschaft.app.webhook;

import com.fasterxml.jackson.annotation.JsonCreator;

/**
 * 送信 Webhook の本文の形式。
 */
public enum WebhookDeliveryFormat {

    /** 共通形式の JSON */
    GENERIC,

    /** Slack の Incoming Webhook 向け */
    SLACK;

    /** 名前だけを受け付ける。既定の読み取りは番号（{@code 1} や {@code "1"}）も通してしまう。 */
    @JsonCreator
    public static WebhookDeliveryFormat fromName(String name) {
        return valueOf(name);
    }
}
