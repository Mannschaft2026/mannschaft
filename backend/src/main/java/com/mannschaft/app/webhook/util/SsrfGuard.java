package com.mannschaft.app.webhook.util;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.webhook.WebhookErrorCode;
import org.springframework.stereotype.Component;

import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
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
     *   <li>HTTPS で、送信のときにも読める URL のみ許可（{@link #parseHttps}）</li>
     *   <li>{@link #isBlocked} なアドレスを1つでも持つホストを拒否</li>
     * </ul>
     *
     * @param url 検証対象のURL文字列
     * @throws BusinessException 送信できない URL（WEBHOOK_002）、または許可できないアドレス（WEBHOOK_003）の場合
     * @throws UnknownHostException ホスト名が解決できない場合（スロースルー）
     */
    public void validate(String url) throws UnknownHostException {
        URI parsed = parseHttps(url);
        if (parsed == null) {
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
     * URL を、送信できる形の HTTPS の URI として読む。登録時と送信時で同じ読み方をし、
     * 登録できたのに必ず送信に失敗する URL（ホスト名に {@code _} を含むなど）を作らない。
     *
     * @return ASCII に符号化した URI。HTTPS でない・ホストやポートを読み取れないときは null
     */
    public static URI parseHttps(String url) {
        try {
            URI uri = new URI(url == null ? "" : url);
            boolean sendable = "https".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null
                    && uri.getPort() != 0 && uri.getPort() <= 65535;
            return sendable ? new URI(uri.toASCIIString()) : null;
        } catch (URISyntaxException e) {
            return null;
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

    /** インターネットの割り当て範囲 2000::/3 だけを許す。例外は、埋め込んだ IPv4 で決める IPv4 射影と NAT64。 */
    private static boolean isBlockedIpv6(byte[] raw) {
        int group0 = group(raw, 0);
        int group1 = group(raw, 1);
        boolean ipv4Mapped = isZero(raw, 0, 10) && group(raw, 5) == 0xFFFF;                         // ::ffff:0:0/96
        boolean nat64 = group0 == 0x0064 && group1 == 0xFF9B && isZero(raw, 4, 12);                  // 64:ff9b::/96
        if (ipv4Mapped || nat64) {
            return isBlockedIpv4(raw, 12);
        }
        if ((group0 & 0xE000) != 0x2000) {
            return true;
        }
        return switch (group0) {
            case 0x2001 -> group1 < 0x0200 || group1 == 0x0DB8; // 2001::/23（Teredo などの特殊用途）、2001:db8::/32（文書用）
            case 0x2002 -> isBlockedIpv4(raw, 2);               // 2002::/16（6to4。IPv4 を埋め込む）
            case 0x3FFF -> group1 < 0x1000;                     // 3fff::/20（文書用）
            default -> false;
        };
    }

    /** IPv6 アドレスの、先頭から {@code index} 番目の16ビット。 */
    private static int group(byte[] raw, int index) {
        return (raw[index * 2] & 0xFF) << 8 | (raw[index * 2 + 1] & 0xFF);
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
