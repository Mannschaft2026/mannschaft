package com.mannschaft.app.common.paging;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261204-1815 AC-14: ページング入力エラーの訳キーが 6 言語（ja / en / de / zh / ko / es）と
 * フォールバック（messages.properties）に揃い、入力値の差し込み（プレースホルダ）を持たないこと。
 */
@DisplayName("ページング入力エラーの訳キー（AC-14）")
class PagingMessagesI18nTest {

    private static final List<String> KEYS = List.of(
            PageRequests.INVALID_PAGE_KEY,
            PageRequests.INVALID_SIZE_KEY,
            PageRequests.INVALID_LIMIT_KEY,
            PageRequests.PAGE_OUT_OF_RANGE_KEY,
            PageRequests.INVALID_CURSOR_KEY);

    @ParameterizedTest
    @ValueSource(strings = {"messages.properties", "messages_ja.properties", "messages_en.properties",
            "messages_de.properties", "messages_zh.properties", "messages_ko.properties", "messages_es.properties"})
    @DisplayName("全キーが揃い、空でなく、プレースホルダを持たない（ja 以外は日本語を含まない）")
    void AC14_訳キーが全言語ファイルにある(String file) throws IOException {
        Properties p = new Properties();
        try (InputStream in = getClass().getClassLoader().getResourceAsStream(file)) {
            assertThat(in).as(file).isNotNull();
            p.load(new InputStreamReader(in, StandardCharsets.UTF_8));
        }
        boolean japanese = file.equals("messages.properties") || file.equals("messages_ja.properties");
        for (String key : KEYS) {
            String v = p.getProperty(key);
            assertThat(v).as(file + " " + key).isNotBlank();
            assertThat(v).as(file + " " + key + " は入力値を差し込まない").doesNotContain("{");
            if (!japanese) {
                // 中国語は漢字を使うため、仮名だけを日本語の取り残しとして見る
                String pattern = file.equals("messages_zh.properties")
                        ? "[\\p{IsHiragana}\\p{IsKatakana}]"
                        : "[\\p{IsHiragana}\\p{IsKatakana}\\p{IsHan}]";
                assertThat(v).as(file + " " + key + " に日本語が残っている").doesNotContainPattern(pattern);
            }
        }
    }
}
