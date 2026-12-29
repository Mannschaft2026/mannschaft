package com.mannschaft.app.webhook.service;

/** 記録した共通形式の本文から、Slack の Incoming Webhook 向けの本文を作る。 */
final class WebhookSlackBody {

    private WebhookSlackBody() {
    }

    static String from(String payload) {
        return payload;
    }
}
