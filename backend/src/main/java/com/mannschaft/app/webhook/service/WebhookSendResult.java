package com.mannschaft.app.webhook.service;

/**
 * 1回の送信の結果。
 *
 * @param responseStatus HTTP の応答。応答が無かったら null
 * @param failure        失敗の理由。成功なら null
 */
public record WebhookSendResult(Integer responseStatus, WebhookDeliveryFailure failure) {

    /** 応答の状態コードから結果を作る。2xx だけを成功とする。 */
    public static WebhookSendResult ofStatus(int status) {
        return new WebhookSendResult(status, status >= 200 && status < 300 ? null : WebhookDeliveryFailure.HTTP_STATUS);
    }

    /** 応答を受け取れなかった結果を作る。 */
    public static WebhookSendResult noResponse(WebhookDeliveryFailure failure) {
        return new WebhookSendResult(null, failure);
    }

    public boolean succeeded() {
        return failure == null;
    }
}
