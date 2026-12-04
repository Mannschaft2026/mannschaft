package com.mannschaft.app.payment;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.text.MessageFormat;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261203-1520 AC10（i18n）: 適格喪失の通知文言と新しいエラーコードの訳が 7 つの messages*.properties
 * （無印・ja・en・de・es・ko・zh）に揃っていること。ja 以外に日本語を置かない。
 */
@DisplayName("適格喪失の通知文言・エラー文言の 7 言語キー（CMP-261203-1520・AC10）")
class MembershipEligibilityLossMessagesTest {

    private static final List<String> SUFFIXES = List.of("", "_ja", "_en", "_de", "_es", "_ko", "_zh");

    private static final String P = "notification.membership.eligibility_lost.";
    private static final List<String> ROLES = List.of("beneficiary", "payer", "admin");
    private static final List<String> CAUSES = List.of("membership_ended", "scope_ended");

    /** 通知（役 3 × きっかけ 2 × 件名・本文）と既定語 2 本。無印・ja を含む 7 ファイルすべてに必要。 */
    private static final List<String> NOTIFICATION_KEYS = notificationKeys();

    private static List<String> notificationKeys() {
        List<String> keys = new ArrayList<>();
        for (String role : ROLES) {
            for (String cause : CAUSES) {
                keys.add(P + role + "." + cause + ".title");
                keys.add(P + role + "." + cause + ".body");
            }
        }
        keys.add(P + "scope_unknown");
        keys.add(P + "member_unknown");
        return keys;
    }

    /** エラー文言（SUBSCRIPTION_ENDING_AT_PERIOD_END）。ja は enum 文言が正本なので訳 5 言語に必要。 */
    private static final String ERROR_KEY = "error.membership.billing.026";

    /** 期末日が未確定のときに {0} へ差し込む語（N2: 日本語の「期末」を引数へ直書きしない）。7 ファイルすべてに必要。 */
    private static final List<String> PERIOD_END_UNSET_KEYS = List.of(
            "error.membership.billing.026.period_end_unset",
            "notification.membership.eligibility_lost.period_end_unset");

    /** 日本語（ひらがな・カタカナ）。中国語の漢字は誤検出するため対象にしない（zh は漢字のみで書かれる）。 */
    private static final Pattern JAPANESE = Pattern.compile("[\\u3040-\\u30ff]");

    private static Properties load(String suffix) throws IOException {
        String path = "/messages" + suffix + ".properties";
        try (InputStream in = MembershipEligibilityLossMessagesTest.class.getResourceAsStream(path)) {
            assertThat(in).as(path).isNotNull();
            Properties properties = new Properties();
            properties.load(new InputStreamReader(in, StandardCharsets.UTF_8));
            return properties;
        }
    }

    @Test
    @DisplayName("通知キーが 7 ファイルすべてに存在し、本文は役ごとの引数（受益者 {0}{1}・払い手/管理者 {0}{1}{2}）を持つ")
    void 通知キーが7ファイルに揃う() throws IOException {
        for (String suffix : SUFFIXES) {
            Properties properties = load(suffix);
            for (String key : NOTIFICATION_KEYS) {
                assertThat(properties.getProperty(key)).as("messages%s.properties の %s", suffix, key)
                        .isNotBlank();
            }
            for (String cause : CAUSES) {
                assertThat(properties.getProperty(P + "beneficiary." + cause + ".body"))
                        .as("messages%s.properties の受益者向け本文（%s）", suffix, cause)
                        .contains("{0}").contains("{1}").doesNotContain("{2}");
                for (String role : List.of("payer", "admin")) {
                    assertThat(properties.getProperty(P + role + "." + cause + ".body"))
                            .as("messages%s.properties の %s 本文（%s）は会員名・団体名・期末", suffix, role, cause)
                            .contains("{0}").contains("{1}").contains("{2}");
                    assertThat(properties.getProperty(P + role + "." + cause + ".title"))
                            .as("messages%s.properties の %s 件名（%s）は会員名・団体名", suffix, role, cause)
                            .contains("{0}").contains("{1}");
                }
                assertThat(properties.getProperty(P + "beneficiary." + cause + ".title"))
                        .as("messages%s.properties の受益者向け件名（%s）は団体名", suffix, cause).contains("{0}");
            }
        }
    }

    @Test
    @DisplayName("ALC-3: MessageFormat で整形でき（アポストロフィ事故なし）、引数が全て本文へ入る")
    void 引数が本文に入る() throws IOException {
        for (String suffix : SUFFIXES) {
            Properties properties = load(suffix);
            for (String role : List.of("payer", "admin")) {
                for (String cause : CAUSES) {
                    String body = new MessageFormat(properties.getProperty(P + role + "." + cause + ".body"))
                            .format(new Object[] {"MEMBERNAME", "SCOPENAME", "PERIODEND"});
                    assertThat(body).as("messages%s.properties %s.%s", suffix, role, cause)
                            .contains("MEMBERNAME").contains("SCOPENAME").contains("PERIODEND");
                }
            }
            for (String cause : CAUSES) {
                String body = new MessageFormat(properties.getProperty(P + "beneficiary." + cause + ".body"))
                        .format(new Object[] {"SCOPENAME", "PERIODEND"});
                assertThat(body).as("messages%s.properties beneficiary.%s", suffix, cause)
                        .contains("SCOPENAME").contains("PERIODEND");
            }
        }
    }

    @Test
    @DisplayName("ALC-3: 日本語の団体終了文は「アーカイブ・削除に伴い」、所属終了文は「所属の終了に伴い」。取り違えない")
    void きっかけごとに文言が違う() throws IOException {
        for (String suffix : List.of("", "_ja")) {
            Properties properties = load(suffix);
            for (String role : ROLES) {
                assertThat(properties.getProperty(P + role + ".scope_ended.body"))
                        .contains("団体のアーカイブ・削除に伴い").doesNotContain("所属の終了");
                assertThat(properties.getProperty(P + role + ".membership_ended.body"))
                        .contains("所属の終了に伴い").doesNotContain("アーカイブ");
            }
        }
        for (String suffix : SUFFIXES) {
            Properties properties = load(suffix);
            for (String role : ROLES) {
                assertThat(properties.getProperty(P + role + ".scope_ended.body"))
                        .as("messages%s.properties %s", suffix, role)
                        .isNotEqualTo(properties.getProperty(P + role + ".membership_ended.body"));
            }
        }
    }

    @Test
    @DisplayName("ja 以外の 5 言語（en/de/es/ko/zh）の通知文言に日本語を置かない")
    void 訳に日本語を置かない() throws IOException {
        for (String suffix : List.of("_en", "_de", "_es", "_ko", "_zh")) {
            Properties properties = load(suffix);
            for (String key : NOTIFICATION_KEYS) {
                assertThat(JAPANESE.matcher(properties.getProperty(key, "")).find())
                        .as("messages%s.properties の %s に日本語がある", suffix, key).isFalse();
            }
        }
    }

    @Test
    @DisplayName("N4: es の通知文はアクセント記号を省かない（terminará・finalizará・deberá）")
    void esのアクセント() throws IOException {
        Properties es = load("_es");
        for (String key : NOTIFICATION_KEYS) {
            String value = es.getProperty(key);
            assertThat(value).as(key).doesNotContain("terminara").doesNotContain("finalizara")
                    .doesNotContain("debera");
        }
        assertThat(es.getProperty(P + "payer.membership_ended.body")).contains("finalizará");
        assertThat(es.getProperty(P + "admin.membership_ended.body")).contains("deberá");
    }

    @Test
    @DisplayName("N3: MEMBERSHIP_BILLING_026 の文言はスキップにも触れる（7 言語）")
    void エラー文言はスキップに触れる() throws IOException {
        assertThat(com.mannschaft.app.payment.MembershipBillingErrorCode.SUBSCRIPTION_ENDING_AT_PERIOD_END
                .getMessage()).contains("スキップ");
        assertThat(load("_en").getProperty(ERROR_KEY)).contains("skip");
        assertThat(load("_de").getProperty(ERROR_KEY)).contains("Aussetzung");
        assertThat(load("_es").getProperty(ERROR_KEY)).contains("omitir");
        assertThat(load("_ko").getProperty(ERROR_KEY)).contains("건너뛸");
        assertThat(load("_zh").getProperty(ERROR_KEY)).contains("跳过");
    }

    @Test
    @DisplayName("エラー MEMBERSHIP_BILLING_026 の訳が 5 言語（en/de/es/ko/zh）に存在し、期末日 {0} を持ち日本語を含まない")
    void エラー文言が5言語に揃う() throws IOException {
        for (String suffix : List.of("_en", "_de", "_es", "_ko", "_zh")) {
            String value = load(suffix).getProperty(ERROR_KEY);
            assertThat(value).as("messages%s.properties の %s", suffix, ERROR_KEY).isNotBlank().contains("{0}");
            assertThat(JAPANESE.matcher(value).find()).as("%s に日本語", suffix).isFalse();
        }
    }

    @Test
    @DisplayName("N2: 期末日が未確定のときの語が 7 ファイルすべてに存在し、ja 以外に日本語を置かない")
    void 期末日未確定の語が7ファイルに揃う() throws IOException {
        for (String suffix : SUFFIXES) {
            Properties properties = load(suffix);
            for (String key : PERIOD_END_UNSET_KEYS) {
                String value = properties.getProperty(key);
                assertThat(value).as("messages%s.properties の %s", suffix, key).isNotBlank();
                if (!suffix.isEmpty() && !suffix.equals("_ja")) {
                    assertThat(JAPANESE.matcher(value).find())
                            .as("messages%s.properties の %s に日本語がある", suffix, key).isFalse();
                }
            }
        }
    }
}
