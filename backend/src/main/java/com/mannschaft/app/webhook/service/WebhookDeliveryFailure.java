package com.mannschaft.app.webhook.service;

/**
 * 送信 Webhook を届けられなかった理由。配信ログの {@code error_message} にはこの識別子だけを残し、
 * URL・署名鍵・応答本文・例外の文言は残さない。画面の文言は識別子ごとにロケールファイルが持つ。
 */
public enum WebhookDeliveryFailure {

    /** 応答が 2xx でない（3xx も追わずに失敗とする） */
    HTTP_STATUS,
    /** 時間内に応答が無かった */
    TIMEOUT,
    /** 送信先の URL を読み取れなかった */
    INVALID_URL,
    /** 送信先の名前を解決できなかった */
    UNRESOLVED_HOST,
    /** 送信先が許可できないアドレスだった */
    BLOCKED_ADDRESS,
    /** 安全な接続を確立できなかった（証明書の誤りなど） */
    TLS,
    /** 送信先に接続できなかった、または途中で切れた */
    CONNECTION,

    // 以下は送らずに終えた理由。宛先の失敗回数には数えない。
    /** 送信できないまま24時間を過ぎた */
    EXPIRED,
    /** 宛先が停止または削除されていた */
    ENDPOINT_STOPPED,
    /** 公開範囲の変更、または対象やチーム・組織の削除で、送れなくなった */
    NO_LONGER_DELIVERABLE;

    /** 配信ログに保存した値から理由を引く。値が無い・知らない値なら null。 */
    static WebhookDeliveryFailure fromStored(String stored) {
        for (WebhookDeliveryFailure failure : values()) {
            if (failure.name().equals(stored)) {
                return failure;
            }
        }
        return null;
    }
}
