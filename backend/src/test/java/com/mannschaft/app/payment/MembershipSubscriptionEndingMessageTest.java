package com.mannschaft.app.payment;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.i18n.ErrorMessageResolver;
import com.mannschaft.app.config.I18nConfig;
import com.mannschaft.app.payment.service.MembershipSubscriptionService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.Locale;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261203-1520 検分指摘 N2: 期末日が未確定のとき、日本語の「期末」を引数へ直書きせず、
 * 利用者のロケールに合わせた語で文言を作ること（ja 以外の応答に日本語が混ざらない）。
 */
@DisplayName("期末解約の予約中エラー（026）の期末日未確定の文言（CMP-261203-1520・N2）")
class MembershipSubscriptionEndingMessageTest {

    private static final Pattern KANA = Pattern.compile("[\\u3040-\\u30ff]");

    private final ErrorMessageResolver resolver = new ErrorMessageResolver(new I18nConfig().messageSource());

    private String resolve(LocalDate periodEnd, Locale locale) {
        BusinessException e = MembershipSubscriptionService.endingAtPeriodEnd(periodEnd);
        return resolver.resolve(e.getErrorCode(), locale, e.getMessageArgs());
    }

    @Test
    @DisplayName("期末日が確定していれば日付を差し込む（全言語）")
    void 期末日が確定していれば日付を差し込む() {
        for (Locale locale : new Locale[]{Locale.JAPANESE, Locale.ENGLISH, Locale.GERMAN, Locale.forLanguageTag("es"),
                Locale.KOREAN, Locale.CHINESE}) {
            assertThat(resolve(LocalDate.of(2027, 1, 31), locale)).contains("2027-01-31");
        }
    }

    @Test
    @DisplayName("期末日が未確定なら、ja は「期末」、ja 以外は各言語の語になり、日本語が混ざらない")
    void 期末日が未確定ならロケールの語になる() {
        assertThat(resolve(null, Locale.JAPANESE)).contains("期末");
        for (Locale locale : new Locale[]{Locale.ENGLISH, Locale.GERMAN, Locale.forLanguageTag("es"), Locale.KOREAN,
                Locale.CHINESE}) {
            String message = resolve(null, locale);
            assertThat(message).as(locale.getLanguage()).isNotBlank();
            assertThat(KANA.matcher(message).find()).as(locale.getLanguage() + " に日本語: " + message).isFalse();
            assertThat(message).as(locale.getLanguage()).doesNotContain("{0}");
        }
    }
}
