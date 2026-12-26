package com.mannschaft.app.property.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("SanitizedTextLimiter（サニタイズ後の文字列を列に収める）")
class SanitizedTextLimiterTest {

    @Test
    @DisplayName("null・空文字・上限ちょうどはサニタイズ結果をそのまま返す")
    void 収まる値は縮めない() {
        assertThat(SanitizedTextLimiter.plainTextWithin(null, 200)).isNull();
        assertThat(SanitizedTextLimiter.plainTextWithin("", 200)).isEmpty();
        assertThat(SanitizedTextLimiter.plainTextWithin("あ".repeat(195) + "&", 200))
                .isEqualTo("あ".repeat(195) + "&amp;");
    }

    @Test
    @DisplayName("上限を超えたら実体参照を壊さず、収まる最長まで残して … を付ける")
    void 実体参照の途中で切らない() {
        assertThat(SanitizedTextLimiter.plainTextWithin("あ".repeat(196) + "&", 200))
                .isEqualTo("あ".repeat(196) + "…");
        // (200 - 1) / 5 = 39 個
        assertThat(SanitizedTextLimiter.plainTextWithin("&".repeat(51), 200))
                .isEqualTo("&amp;".repeat(39) + "…");
    }

    @Test
    @DisplayName("サロゲートペアを 1 文字と数え、途中で切らない")
    void サロゲートペア() {
        assertThat(SanitizedTextLimiter.plainTextWithin("😀".repeat(200), 200)).isEqualTo("😀".repeat(200));
        assertThat(SanitizedTextLimiter.plainTextWithin("😀".repeat(199) + "&", 200))
                .isEqualTo("😀".repeat(199) + "…");
    }

    @Test
    @DisplayName("HTML は UTF-8 のバイト数で収め、タグを閉じたままにする")
    void 基本タグは閉じたまま縮める() {
        String result = SanitizedTextLimiter.basicHtmlWithin("<b>" + "あ&".repeat(100) + "</b>", 300);

        assertThat(result.getBytes(StandardCharsets.UTF_8).length).isBetween(280, 300);
        assertThat(result).startsWith("<b>あ&amp;").endsWith("</b>…");
    }
}
