package com.mannschaft.app.webhook;

/**
 * Webhook配信ステータス。
 */
public enum DeliveryStatus {

    /** 初回の送信待ち */
    PENDING,

    /** 送信中（claim 済み） */
    SENDING,

    /** 配信成功 */
    SUCCESS,

    /** 配信失敗（再送し尽くした） */
    FAILED,

    /** 失敗して再送待ち */
    RETRYING
}
