package com.mannschaft.app.auth;

/**
 * 再認証の用途。challenge と検証済み結果をこの用途に束縛する。
 */
public enum ReauthPurpose {
    /** F18 ポイントカード提示モードの開始。 */
    POINTCARD_PRESENT,
    /** F10.9 サポート閲覧の許可（本人承認時の再認証。署名検証だけを行い、F18 の再認証済みフラグは書かない）。 */
    SUPPORT_ACCESS_GRANT
}
