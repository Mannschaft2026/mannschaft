package com.mannschaft.app.mail.outbox;

import com.mannschaft.app.common.EncryptionService;

import java.util.HexFormat;

/**
 * {@code email_outbox.to_address_hash}（宛先の HMAC ブラインドインデックス）の計算。
 *
 * <p>登録（enqueue）と運営の宛先検索が同じ計算を使わないと検索が当たらないため、ここに一本化する。
 * 大文字小文字の変換はしない（enqueue は渡された宛先をそのままハッシュする）。</p>
 */
final class EmailAddressHash {

    private EmailAddressHash() {
    }

    static byte[] of(EncryptionService encryption, String address) {
        return HexFormat.of().parseHex(encryption.hmac(address));
    }
}
