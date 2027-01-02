package com.mannschaft.app.mail.outbox;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261230-1648 試練 AC-3: 管理画面に出す宛先のマスク関数 {@link EmailAddressMasker#mask(String)} の単体テスト。
 *
 * <p>仕様: ローカル部の先頭最大2文字＋{@code ***@}＋ドメイン。宛先全体（ローカル部の3文字目以降）は出さない。
 * null・空・空白だけは {@code null}、{@code @} を含まない値は形式が読めないので何も見せず {@code ***} にする。</p>
 */
@DisplayName("CMP-261230-1648 AC-3: EmailAddressMasker の宛先マスク")
class EmailAddressMaskerTest {

    @ParameterizedTest(name = "{0} → {1}")
    @CsvSource({
            // 通常: 先頭2文字＋***＋@ドメイン
            "taro@example.com, ta***@example.com",
            "hanako.yamada+tag@mail.example.co.jp, ha***@mail.example.co.jp",
            // 1文字のローカル部は1文字だけ見せる
            "a@x.jp, a***@x.jp",
            // 2文字のローカル部は2文字（全体）を見せ、*** を付けて長さを隠す
            "ab@x.jp, ab***@x.jp",
    })
    @DisplayName("ローカル部の先頭最大2文字＋***@ドメインにする")
    void 先頭最大2文字とドメインだけを見せる(String address, String expected) {
        assertThat(EmailAddressMasker.mask(address)).isEqualTo(expected);
    }

    @Test
    @DisplayName("マスク結果に宛先のローカル部全体が含まれない")
    void ローカル部全体は出さない() {
        String masked = EmailAddressMasker.mask("secretlocal@example.com");
        assertThat(masked).doesNotContain("secretlocal").startsWith("se***@");
    }

    @ParameterizedTest(name = "[{0}]")
    @NullAndEmptySource
    @ValueSource(strings = {"   "})
    @DisplayName("null・空・空白だけは null を返す（例外にしない）")
    void null空はnull(String address) {
        assertThat(EmailAddressMasker.mask(address)).isNull();
    }

    @ParameterizedTest(name = "[{0}]")
    @ValueSource(strings = {"not-an-address", "localonly", "x"})
    @DisplayName("@ を含まない値は中身を一切見せず *** にする")
    void アットなしは伏字だけ(String address) {
        String masked = EmailAddressMasker.mask(address);
        assertThat(masked).isEqualTo("***");
    }
}
