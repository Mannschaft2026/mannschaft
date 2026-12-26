package com.mannschaft.app.webhook.service;

/**
 * 送信 Webhook を届けられなかった理由。配信ログの {@code error_message} にはこの文言だけを残し、
 * URL・署名鍵・応答本文・例外の文言は残さない。
 */
public enum WebhookDeliveryFailure {

    /** 応答が 2xx でない（3xx も追わずに失敗とする） */
    HTTP_STATUS("送信先が成功以外の応答を返しました"),
    TIMEOUT("時間内に応答がありませんでした"),
    INVALID_URL("送信先の URL が正しくありません"),
    UNRESOLVED_HOST("送信先の名前を解決できませんでした"),
    BLOCKED_ADDRESS("送信先のアドレスは許可されていません"),
    TLS("安全な接続を確立できませんでした"),
    CONNECTION("送信先と通信できませんでした"),

    // 以下は送らずに終えた理由。宛先の失敗回数には数えない。
    EXPIRED("送信できないまま24時間を過ぎたため、送らずに終了しました"),
    ENDPOINT_STOPPED("送信先が停止または削除されているため、送らずに終了しました"),
    NO_LONGER_DELIVERABLE("公開範囲の変更、または対象やチーム・組織の削除により、送らずに終了しました");

    private final String message;

    WebhookDeliveryFailure(String message) {
        this.message = message;
    }

    /** 配信ログに残す文言。 */
    public String message() {
        return message;
    }
}
