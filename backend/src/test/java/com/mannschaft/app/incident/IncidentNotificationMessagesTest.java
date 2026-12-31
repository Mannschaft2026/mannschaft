package com.mannschaft.app.incident;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.text.MessageFormat;
import java.util.List;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * インシデントの通知の種別ラベルと文面が、7つの messages すべてにあることの検査（CMP-261230-0855 AC-12）。
 *
 * <p>既定ファイルへのフォールバックで日本語が出るのを防ぐため、{@code MessageSource} を通さず各ファイルを直接読む。</p>
 */
@DisplayName("インシデントの通知の文面（7ファイル）")
class IncidentNotificationMessagesTest {

    private static final List<String> TYPES = List.of("REPORTED", "ASSIGNED", "ACKNOWLEDGED", "RESOLVED",
            "REOPENED", "CLOSED", "FORCE_CLOSED", "SLA_BREACHED");
    private static final List<String> TEXTS = List.of("reported", "assigned", "acknowledged", "resolved",
            "reopened", "closed", "forceClosed", "slaBreached");

    @ParameterizedTest(name = "messages{0}.properties")
    @ValueSource(strings = {"", "_ja", "_en", "_zh", "_ko", "_es", "_de"})
    @DisplayName("ラベル・題・本文がそろい、本文は件名（再オープンは理由も）を差し込む")
    void 文面がそろっている(String suffix) throws IOException {
        Properties messages = load("/messages" + suffix + ".properties");

        assertThat(TYPES).allSatisfy(type ->
                assertThat(messages.getProperty("notification.type.INCIDENT_" + type + ".label")).isNotBlank());
        assertThat(TEXTS).allSatisfy(text -> {
            assertThat(messages.getProperty("notification.incident." + text + ".title")).isNotBlank()
                    .doesNotContain("{");
            assertThat(messages.getProperty("notification.incident." + text + ".body")).contains("{0}");
        });
        assertThat(messages.getProperty("notification.incident.reopened.body")).contains("{1}");
    }

    @ParameterizedTest(name = "messages{0}.properties")
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            ``  | チーム「N」: B      | 組織「N」: B
            _ja | チーム「N」: B      | 組織「N」: B
            _en | Team "N": B         | Organization "N": B
            _zh | 团队“N”：B          | 组织“N”：B
            _ko | 팀 「N」: B         | 조직 「N」: B
            _es | Equipo «N»: B       | Organización «N»: B
            _de | Team „N“: B         | Organisation „N“: B
            """)
    @DisplayName("1619 AC-7: 本文を包む文面がチーム・組織の2つそろい、{0} に名前・{1} に本文が入る")
    void 接頭辞の文面がそろっている(String suffix, String team, String organization) throws IOException {
        Properties messages = load("/messages" + suffix + ".properties");

        assertThat(format(messages, "notification.incident.scoped.team")).isEqualTo(team);
        assertThat(format(messages, "notification.incident.scoped.organization")).isEqualTo(organization);
    }

    private static String format(Properties messages, String key) {
        String pattern = messages.getProperty(key);
        assertThat(pattern).as(key).isNotNull().contains("{0}", "{1}");
        return MessageFormat.format(pattern, "N", "B");
    }

    private static Properties load(String path) throws IOException {
        Properties properties = new Properties();
        try (Reader reader = new InputStreamReader(
                IncidentNotificationMessagesTest.class.getResourceAsStream(path), StandardCharsets.UTF_8)) {
            properties.load(reader);
        }
        return properties;
    }
}
