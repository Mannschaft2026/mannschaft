package com.mannschaft.app.auth;

/**
 * 再認証の用途。challenge と検証済み結果をこの用途に束縛する。
 */
public enum ReauthPurpose {
    /** F18 ポイントカード提示モードの開始。 */
    POINTCARD_PRESENT,
    /** 支払取引ごとの本人確認（取引 UUID への束縛が必須）。 */
    PAYMENT_APPROVAL
}
