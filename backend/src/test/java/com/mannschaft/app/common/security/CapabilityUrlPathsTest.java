package com.mannschaft.app.common.security;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

/**
 * URL パス中の capability（トークン）を伏せる部品の単体試験（CMP-261212-1303 AC-1/3/5/6）。
 *
 * <p>トークン値はすべて試験用の固定値。本物の発行値と同じ形（base64url 43 字・hex 32 字）にしてある。</p>
 */
class CapabilityUrlPathsTest {

    /** SecretTokenVault.issueBase64Url と同じ形（base64url 43 字、英大小・数字混在）。 */
    static final String B64_TOKEN = "nCD_cO9V0KmZ5MrMOBkwrpOHSR2BuVfEPmbOnWlDNnU";
    /** CareLinkService.generateToken と同じ形（UUID のハイフン抜き 32 hex）。 */
    static final String HEX_TOKEN = "6ae74f31bec77004de77dc7039431199";

    @Test
    @DisplayName("ルート表は FE のトークンページ 6 件")
    void ルート表はFEのトークンページ6件() {
        assertThat(CapabilityUrlPaths.routeTemplates()).containsExactlyInAnyOrder(
                "/blog/preview/{token}",
                "/shared/{token}",
                "/invite/{token}",
                "/committee-invitations/{token}",
                "/contact-invite/{token}",
                "/care-links/invitations/{token}");
    }

    @ParameterizedTest
    @CsvSource({
            "/blog/preview/,/blog/preview/{token}",
            "/shared/,/shared/{token}",
            "/invite/,/invite/{token}",
            "/committee-invitations/,/committee-invitations/{token}",
            "/contact-invite/,/contact-invite/{token}",
            "/care-links/invitations/,/care-links/invitations/{token}"})
    @DisplayName("表のルートのトークンを {token} にする（base64url・hex・短い小文字のどれでも）")
    void 表のルートのトークンを置き換える(String prefix, String expected) {
        assertThat(CapabilityUrlPaths.redact(prefix + B64_TOKEN)).isEqualTo(expected);
        assertThat(CapabilityUrlPaths.redact(prefix + HEX_TOKEN)).isEqualTo(expected);
        // 保険では拾えない短い小文字の値も、表のルートなら伏せる
        assertThat(CapabilityUrlPaths.redact(prefix + "abcdefgh")).isEqualTo(expected);
    }

    @ParameterizedTest
    @CsvSource({
            // 大文字小文字違い（vue-router は既定で区別しない）。出力は表の正準形にそろえる
            "'/BLOG/Preview/" + B64_TOKEN + "',/blog/preview/{token}",
            "'/Shared/" + B64_TOKEN + "',/shared/{token}",
            // 末尾スラッシュ・後続セグメント
            "'/shared/" + B64_TOKEN + "/',/shared/{token}/",
            "'/shared/" + B64_TOKEN + "/x',/shared/{token}/x",
            // トークン内の percent-encoding
            "'/invite/abc%2Ddef%5Fghi',/invite/{token}",
            "'/invite/" + B64_TOKEN + "%3D',/invite/{token}",
            // 静的セグメント側の percent-encoding（%73 = s）
            "'/%73hared/" + B64_TOKEN + "',/shared/{token}",
            "'/care-links/invitations/" + HEX_TOKEN + "/accept',/care-links/invitations/{token}/accept",
            // matrix 引数風の付加物もセグメントごと伏せる
            "'/shared/" + B64_TOKEN + ";jsessionid=abc',/shared/{token}"})
    @DisplayName("変形（大小文字・末尾スラッシュ・percent-encoding・後続セグメント）も伏せる")
    void 変形も伏せる(String input, String expected) {
        assertThat(CapabilityUrlPaths.redact(input)).isEqualTo(expected);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "/blog/preview",
            "/blog/preview/",
            "/blog/previewx/abcdefgh",
            "/teams/my-team/blog/12",
            "/teams/my-team/blog/some-long-lowercase-slug-1a2b3c4d",
            "/users/9223372036854775807",
            "/local/path",
            "/a%2fb",
            "/",
            "inline",
            "eval",
            "wasm-eval",
            "/shared",
            "/sharedx/abcdefgh",
            "/x/shared/abcdefgh"})
    @DisplayName("トークンの無いパス・似た名前・通常ページは変えない")
    void トークンの無いパスは変えない(String input) {
        assertThat(CapabilityUrlPaths.redact(input)).isEqualTo(input);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @DisplayName("null と空文字はそのまま返す")
    void nullと空文字はそのまま返す(String input) {
        assertThat(CapabilityUrlPaths.redact(input)).isEqualTo(input);
    }

    @Test
    @DisplayName("似た名前のルートは表で置換しないが、高エントロピーなら保険で伏せる")
    void 似た名前のルートは保険だけが効く() {
        assertThat(CapabilityUrlPaths.redact("/blog/previewx/" + B64_TOKEN)).isEqualTo("/blog/previewx/{redacted}");
    }

    @ParameterizedTest
    @CsvSource({
            "'/unknown/" + B64_TOKEN + "',/unknown/{redacted}",
            "'/unknown/" + HEX_TOKEN + "',/unknown/{redacted}",
            "'/unknown/" + HEX_TOKEN + HEX_TOKEN + "',/unknown/{redacted}",
            "/unknown/123e4567-e89b-12d3-a456-426614174000,/unknown/{redacted}",
            "/unknown/123E4567-E89B-12D3-A456-426614174000/edit,/unknown/{redacted}/edit",
            // 境界: 英大小数字混在の base64url 22 字は伏せる
            "/unknown/Ab3dEf6hIj9kLm2nOp5qRs,/unknown/{redacted}",
            // 境界: hex 32 字は伏せる（英大文字が無くても）
            "/unknown/6ae74f31bec77004de77dc7039431199,/unknown/{redacted}",
            // percent-encoding を含んでも判定する
            "/unknown/Ab3dEf6hIj%2DkLm2nOp5qRs8t,/unknown/{redacted}",
            // セグメントの一部に埋め込まれていても判定する
            "/files/report.Ab3dEf6hIj9kLm2nOp5qRs8t.pdf,/files/{redacted}",
            // 表のルートの後続セグメントにも保険が効く
            "'/shared/" + B64_TOKEN + "/123e4567-e89b-12d3-a456-426614174000',/shared/{token}/{redacted}"})
    @DisplayName("保険: 表に無いパスの高エントロピーのセグメントを {redacted} にする")
    void 保険で高エントロピーのセグメントを伏せる(String input, String expected) {
        assertThat(CapabilityUrlPaths.redact(input)).isEqualTo(expected);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            // 境界: 21 字は残す
            "/unknown/Ab3dEf6hIj9kLm2nOp5qR",
            // 境界: hex 31 字は残す
            "/unknown/6ae74f31bec77004de77dc703943119",
            // 小文字と数字だけの長いスラッグは残す
            "/unknown/some-long-lowercase-slug-1a2b3c4d5e6f7a8b9c",
            // 英大小はあっても数字が無いものは残す
            "/unknown/SomeLongCamelCaseIdentifierName",
            // 数値 ID は残す（32 字を超える数字だけの値も hex とはみなさない）
            "/unknown/1234567890",
            "/unknown/1234567890123456789012345678901234567890",
            // a〜f だけの繰り返しは乱数の hex ではないので残す
            "/unknown/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"})
    @DisplayName("保険: 境界の手前・スラッグ・数値 ID は残す")
    void 保険の対象外は残す(String input) {
        assertThat(CapabilityUrlPaths.redact(input)).isEqualTo(input);
    }

    @Test
    @DisplayName("ReDoS: 1000 字の病的入力でもすぐ終わる")
    void 病的入力でもすぐ終わる() {
        String[] inputs = {
                "/" + "a-".repeat(500),
                "/".repeat(1000),
                "/" + "%".repeat(999),
                "/" + "%2".repeat(333),
                "/" + "A1a".repeat(333),
                "/" + "0123456789abcde-".repeat(62),
                "/shared/" + "/".repeat(990),
                "/" + UUID.randomUUID().toString().replace('-', 'x').repeat(27)};
        assertTimeoutPreemptively(Duration.ofSeconds(2), () -> {
            for (int i = 0; i < 200; i++) {
                for (String input : inputs) {
                    CapabilityUrlPaths.redact(input);
                }
            }
        });
    }
}
