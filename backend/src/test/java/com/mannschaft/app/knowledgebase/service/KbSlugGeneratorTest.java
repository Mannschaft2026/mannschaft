package com.mannschaft.app.knowledgebase.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("KbSlugGenerator 単体テスト")
class KbSlugGeneratorTest {

    @ParameterizedTest
    @CsvSource({"Chapter 1 General,chapter-1-general", "'  C++ / Java!  ',c-java", "第1章 総則 Rules,1-rules", "a--b,a-b"})
    @DisplayName("AC-1: 英数字を小文字にしてハイフンでつなぐ")
    void 英数字をつなぐ(String title, String expected) {
        assertThat(KbSlugGenerator.baseOf(title)).isEqualTo(expected);
    }

    @ParameterizedTest
    @ValueSource(strings = {"引き継ぎ資料", "---", "！？", "ＡＢＣ"})
    @DisplayName("AC-1: 半角の英数字が無い題は 12 文字の乱数")
    void 英数字が無ければ乱数(String title) {
        assertThat(KbSlugGenerator.baseOf(title)).matches("[a-z0-9]{12}").isNotEqualTo(KbSlugGenerator.baseOf(title));
    }

    @Test
    @DisplayName("AC-23: 200 字の題は連番を足しても 200 字に収まり、末尾がハイフンにならない")
    void 長い題() {
        assertThat(KbSlugGenerator.baseOf("a".repeat(200))).hasSize(180);
        assertThat(KbSlugGenerator.baseOf("a".repeat(179) + " " + "b".repeat(20))).isEqualTo("a".repeat(179));
    }

    @Test
    @DisplayName("AC-2: 使用済みなら空いている最小の連番を付ける")
    void 連番() {
        assertThat(KbSlugGenerator.unique("faq", Set.of())).isEqualTo("faq");
        assertThat(KbSlugGenerator.unique("faq", Set.of("faq-2"))).isEqualTo("faq");
        assertThat(KbSlugGenerator.unique("faq", Set.of("faq", "faq-2", "faq-4"))).isEqualTo("faq-3");
    }
}
