package com.mannschaft.app.webhook;

/**
 * 送信 Webhook の本文の形式。
 */
public enum WebhookDeliveryFormat {

    /** 共通形式の JSON */
    GENERIC,

    /** Slack の Incoming Webhook 向け */
    SLACK
}
