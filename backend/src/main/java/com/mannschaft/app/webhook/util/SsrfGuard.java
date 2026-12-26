package com.mannschaft.app.webhook.util;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.webhook.WebhookErrorCode;
import org.springframework.stereotype.Component;

import java.net.InetAddress;
import java.net.MalformedURLException;
import java.net.URL;
import java.net.UnknownHostException;

/**
 * SSRF（Server-Side Request Forgery）対策ガード。
 * Outgoing Webhook URL の検証を行い、プライベートIPへのアクセスを防ぐ。
 */
@Component
public class SsrfGuard {

    /**
     * WebhookエンドポイントURLを検証する。
     * <ul>
     *   <li>HTTPS のみ許可</li>
     *   <li>{@link #isBlocked} なアドレスを1つでも持つホストを拒否</li>
     * </ul>
     *
     * @param url 検証対象のURL文字列
     * @throws BusinessException HTTPS以外またはプライベートIPの場合
     * @throws UnknownHostException ホスト名が解決できない場合（スロースルー）
     */
    public void validate(String url) throws UnknownHostException {
        // HTTPSのみ許可（URLパースエラーはWEBHOOK_002として扱う）
        URL parsed;
        try {
            parsed = new URL(url);
        } catch (MalformedURLException e) {
            throw new BusinessException(WebhookErrorCode.WEBHOOK_002);
        }

        if (!"https".equalsIgnoreCase(parsed.getProtocol())) {
            // HTTP等のHTTPS以外は拒否
            throw new BusinessException(WebhookErrorCode.WEBHOOK_002);
        }

        String host = parsed.getHost();

        // localhostは直接ブロック
        if ("localhost".equalsIgnoreCase(host)) {
            throw new BusinessException(WebhookErrorCode.WEBHOOK_003);
        }

        // 名前が複数の IP を持つときは、1つでも許可できなければ拒否する
        for (InetAddress address : InetAddress.getAllByName(host)) {
            if (isBlocked(address)) {
                throw new BusinessException(WebhookErrorCode.WEBHOOK_003);
            }
        }
    }

    /**
     * 外部の宛先として許可できないアドレスか。インターネット上の1台を指さないもの（自分自身・組織内・リンク内・
     * 事業者内の共有・マルチキャスト・予約）と、それらを埋め込んだ IPv6 を拒否する。
     */
    public static boolean isBlocked(InetAddress address) {
        byte[] raw = address.getAddress();
        return raw.length == 4 ? isBlockedIpv4(raw, 0) : isBlockedIpv6(raw);
    }

    private static boolean isBlockedIpv4(byte[] raw, int offset) {
        int first = raw[offset] & 0xFF;
        int second = raw[offset + 1] & 0xFF;
        int third = raw[offset + 2] & 0xFF;
        return switch (first) {
            case 0, 10, 127 -> true;                                // 0.0.0.0/8、10.0.0.0/8、127.0.0.0/8
            case 100 -> second >= 64 && second <= 127;              // 100.64.0.0/10（事業者内の共有）
            case 169 -> second == 254;                              // 169.254.0.0/16（クラウドのメタデータを含む）
            case 172 -> second >= 16 && second <= 31;               // 172.16.0.0/12
            case 192 -> second == 168 || (second == 0 && third == 0); // 192.168.0.0/16、192.0.0.0/24
            case 198 -> second == 18 || second == 19;               // 198.18.0.0/15（性能試験用）
            default -> first >= 224;                                // マルチキャスト・予約・ブロードキャスト
        };
    }

    private static boolean isBlockedIpv6(byte[] raw) {
        int first = raw[0] & 0xFF;
        int second = raw[1] & 0xFF;
        if ((first & 0xFE) == 0xFC || first == 0xFF || (first == 0xFE && (second & 0x80) != 0)) {
            return true;                                            // fc00::/7、ff00::/8、fe80::/10、fec0::/10
        }
        if (first == 0x20 && second == 0x01 && raw[2] == 0 && raw[3] == 0) {
            return true;                                            // 2001::/32（Teredo。中継先の IPv4 を埋め込む）
        }
        if (first == 0x20 && second == 0x02) {
            return isBlockedIpv4(raw, 2);                           // 2002::/16（6to4）
        }
        if (first == 0x00 && second == 0x64 && (raw[2] & 0xFF) == 0xFF && (raw[3] & 0xFF) == 0x9B) {
            // 64:ff9b::/96（NAT64）は埋め込んだ IPv4 で決め、組織内用の 64:ff9b:1::/48 などは拒否する
            return !isZero(raw, 4, 12) || isBlockedIpv4(raw, 12);
        }
        if (isZero(raw, 0, 10)) {
            boolean mapped = (raw[10] & 0xFF) == 0xFF && (raw[11] & 0xFF) == 0xFF;
            // ::ffff:0:0/96 は埋め込んだ IPv4 で決め、::・::1・廃止された ::/96 は拒否する
            return !mapped || isBlockedIpv4(raw, 12);
        }
        return false;
    }

    private static boolean isZero(byte[] raw, int from, int to) {
        for (int i = from; i < to; i++) {
            if (raw[i] != 0) {
                return false;
            }
        }
        return true;
    }
}
