package com.mannschaft.app.auth;

/**
 * 再認証の用途（CMP-261021-1339 A7）。再認証開始時のチャレンジと再認証済みフラグに束ね、
 * ある用途の再認証を別用途の操作に流用できないようにする。
 */
public enum ReauthPurpose {
    /** F18 ポイントカード提示モードの開始。 */
    POINTCARD_PRESENT,
    /** F10.9 サポート閲覧の許可（本人承認時の再認証。署名検証だけを行い、F18 の再認証済みフラグは書かない）。 */
    SUPPORT_ACCESS_GRANT,
    /** パスキーの登録・削除（CMP-261021-1338）。 */
    PASSKEY_MANAGE,
    /** パスキーの登録専用。 */
    PASSKEY_REGISTER,
    /** 支払取引ごとの本人確認（取引 UUID への束縛が必須）。 */
    PAYMENT_APPROVAL
}
