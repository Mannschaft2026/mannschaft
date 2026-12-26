package com.mannschaft.app.webhook.util;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.webhook.WebhookErrorCode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.InetAddress;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("送信先アドレスの検査（SSRF 対策）")
class SsrfGuardTest {

    @ParameterizedTest
    @ValueSource(strings = {
            "0.0.0.0", "0.1.2.3", "10.0.0.1", "10.255.255.255", "100.64.0.1", "100.127.255.255", "127.0.0.1",
            "127.255.0.1", "169.254.169.254", "172.16.0.1", "172.31.255.255", "192.0.0.1", "192.168.1.1",
            "198.18.0.1", "198.19.255.255", "224.0.0.1", "239.1.1.1", "240.0.0.1", "255.255.255.255",
            "::", "::1", "fe80::1", "febf::1", "fec0::1", "fc00::1", "fd12:3456::1", "ff02::1",
            "::127.0.0.1", "64:ff9b::7f00:1", "64:ff9b::a9fe:a9fe", "64:ff9b:1::1", "2002:7f00:1::1",
            "2002:a00:1::", "2001:0:4136:e378:8000:63bf:3fff:fdd2",
            "::ffff:0:127.0.0.1", "::ffff:0:8.8.8.8", "::8.8.8.8", "100::1", "64:ff9b:0:1::808:808", "1fff::1",
            "4000::1", "5f00::1", "e000::1", "2001:db8::1", "2001:db8:ffff::1", "2001:2::1", "2001:20::1", "3fff::1"})
    @DisplayName("内部・特殊用途のアドレスと、それを埋め込んだ IPv6 を拒否する")
    void 拒否する(String address) throws Exception {
        assertThat(SsrfGuard.isBlocked(InetAddress.getByName(address))).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "8.8.8.8", "9.255.255.255", "11.0.0.1", "100.63.255.255", "100.128.0.1", "126.255.255.255", "128.0.0.1",
            "169.253.0.1", "169.255.0.1", "172.15.255.255", "172.32.0.1", "192.0.1.1", "192.167.1.1", "192.169.0.1",
            "198.17.0.1", "198.20.0.1", "223.255.255.255", "2606:4700:4700::1111", "2001:4860:4860::8888",
            "64:ff9b::808:808", "2002:808:808::1",
            "2001:200::1", "2001:db7::1", "2001:db9::1", "2003::1", "2a00:1450:4001::1", "3ffe::1"})
    @DisplayName("範囲のすぐ外側と、公開アドレスは許可する")
    void 許可する(String address) throws Exception {
        assertThat(SsrfGuard.isBlocked(InetAddress.getByName(address))).isFalse();
    }

    @Test
    @DisplayName("IPv4 を IPv6 の形で表したバイト列でも、中の IPv4 で判定する")
    void IPv4射影() throws Exception {
        byte[] raw = new byte[16];
        raw[10] = (byte) 0xFF;
        raw[11] = (byte) 0xFF;
        raw[12] = 10;
        raw[15] = 1;
        assertThat(SsrfGuard.isBlocked(java.net.Inet6Address.getByAddress(null, raw, 0))).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"https://[::ffff:10.0.0.1]/", "https://100.64.0.1/", "https://[fd00::1]/",
            "https://localhost/", "https://2130706433/", "https://169.254.169.254/latest/meta-data"})
    @DisplayName("登録時の検査でも、同じ範囲を拒否する")
    void 登録時も拒否(String url) {
        assertThatThrownBy(() -> new SsrfGuard().validate(url)).isInstanceOfSatisfying(BusinessException.class,
                e -> assertThat(e.getErrorCode()).isEqualTo(WebhookErrorCode.WEBHOOK_003));
    }

    @ParameterizedTest
    @ValueSource(strings = {"https://my_host.example.com/hook", "https://203.0.113.10/a b", "https://203.0.113.10/%zz",
            "https://203.0.113.10:0/", "https://203.0.113.10:70000/", "https:///hook", "https://",
            "hook", ""})
    @DisplayName("送信のときに読めない URL は、登録時に WEBHOOK_002 で断る（名前解決もしない）")
    void 送信できないURLは登録時に断る(String url) {
        assertThatThrownBy(() -> new SsrfGuard().validate(url)).isInstanceOfSatisfying(BusinessException.class,
                e -> assertThat(e.getErrorCode()).isEqualTo(WebhookErrorCode.WEBHOOK_002));
    }

    @ParameterizedTest
    @ValueSource(strings = {"https://203.0.113.10", "HTTPS://203.0.113.10:8443/a?b=c", "https://203.0.113.10/フック?名=値"})
    @DisplayName("ポート・大文字の https・日本語のパスは、従来どおり登録できる")
    void 送信できるURLは登録できる(String url) {
        assertThatCode(() -> new SsrfGuard().validate(url)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("登録時の検査は、https の公開アドレスを通し、http は従来どおり拒否する")
    void 登録時の従来の動き() {
        assertThatCode(() -> new SsrfGuard().validate("https://203.0.113.10/hook")).doesNotThrowAnyException();
        assertThatThrownBy(() -> new SsrfGuard().validate("http://203.0.113.10/hook")).isInstanceOfSatisfying(
                BusinessException.class, e -> assertThat(e.getErrorCode()).isEqualTo(WebhookErrorCode.WEBHOOK_002));
    }
}
