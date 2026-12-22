package com.mannschaft.app.cspreport;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.mannschaft.app.cspreport.service.CspReportService;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;

import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 匿名CSPレポートの実TCP受信から実MySQL保存・重複集約までを確認する。
 * MockMvcでは検査しないHTTPクライアント往復も含めるためRANDOM_PORTで起動する。
 * Redis等の外部依存設定とsingleton MySQLは共通基底を継承する。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class CspReportPrivacyHttpIT extends AbstractMySqlIntegrationTest {
    @Autowired
    private TestRestTemplate http;
    @Autowired
    private JdbcTemplate jdbc;
    private final String userAgent = "csp-privacy-" + UUID.randomUUID();
    /**
     * 実行ごとに一意な小文字のパス。UUID や長い hex は CMP-261212-1303 の保険で伏せられ一意性を失うため使わない。
     */
    private final String path = "/privacy/run-" + Long.toString(
            ThreadLocalRandom.current().nextLong(Long.MAX_VALUE), Character.MAX_RADIX) + "/a%2Fb";
    /** 伏せた後の値は実行間で同じになるため、集約先を自分の行に限るよう host を実行ごとに変える。 */
    private final String host = "it-" + Long.toString(
            ThreadLocalRandom.current().nextLong(Long.MAX_VALUE), Character.MAX_RADIX) + ".example.test";
    private final Logger serviceLogger = (Logger) LoggerFactory.getLogger(CspReportService.class);
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    private Level originalLevel;

    @BeforeEach
    void ログを採取する() {
        originalLevel = serviceLogger.getLevel();
        serviceLogger.setLevel(Level.DEBUG);
        logs.start();
        serviceLogger.addAppender(logs);
    }

    @AfterEach
    void 自分の受信行だけを削除する() {
        serviceLogger.detachAppender(logs);
        logs.stop();
        serviceLogger.setLevel(originalLevel);
        jdbc.update("DELETE FROM csp_reports WHERE user_agent = ?", userAgent);
    }

    @Test
    void 未認証の実HTTP受信でURLの秘密部分を保存せず同じ違反に集約する() {
        HttpHeaders headers = new HttpHeaders();
        headers.set("Content-Type", "application/csp-report");
        headers.set("User-Agent", userAgent);

        for (String suffix : new String[]{"first", "second"}) {
            String body = """
                    {"csp-report":{"document-uri":"https://user:private-password@example.test%s?token=private-%s#private-anchor",
                    "blocked-uri":"https://cdn.example.test/script.js?key=private-%s#private-fragment",
                    "violated-directive":"script-src","disposition":"enforce"}}
                    """.formatted(path, suffix, suffix);
            ResponseEntity<String> response = http.postForEntity("/api/v1/security/csp-reports",
                    new HttpEntity<>(body, headers), String.class);
            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
            assertThat(response.getBody()).isNull();
        }

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM csp_reports WHERE user_agent = ?",
                Long.class, userAgent)).isEqualTo(1L);
        Map<String, Object> saved = jdbc.queryForMap(
                "SELECT document_uri, blocked_uri, occurrence_count FROM csp_reports WHERE user_agent = ?", userAgent);
        assertThat(saved.get("document_uri")).isEqualTo("https://example.test" + path);
        assertThat(saved.get("blocked_uri")).isEqualTo("https://cdn.example.test/script.js");
        assertThat(((Number) saved.get("occurrence_count")).intValue()).isEqualTo(2);
    }

    // ---- CMP-261212-1303: パス中の capability（トークン）を伏せる（AC-1/2/4） ----

    private static final String TOKEN_1 = "nCD_cO9V0KmZ5MrMOBkwrpOHSR2BuVfEPmbOnWlDNnU";
    private static final String TOKEN_2 = "BKGYkrtdmfmO6QSbTG0JG6llhjoTMQwikXafvMrRhO4";

    @Test
    void トークンだけが違うプレビューの違反を伏せた値で1行に集約しDBとログに平文トークンを残さない() {
        for (String token : new String[]{TOKEN_1, TOKEN_2}) {
            String body = """
                    {"csp-report":{"document-uri":"http://%s/blog/preview/%s",
                    "referrer":"","blocked-uri":"inline","violated-directive":"script-src-attr",
                    "effective-directive":"script-src-attr","disposition":"enforce","status-code":200}}
                    """.formatted(host, token);
            post(body);
        }

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM csp_reports WHERE user_agent = ?",
                Long.class, userAgent)).isEqualTo(1L);
        Map<String, Object> saved = jdbc.queryForMap(
                "SELECT document_uri, blocked_uri, occurrence_count FROM csp_reports WHERE user_agent = ?", userAgent);
        assertThat(saved.get("document_uri")).isEqualTo("http://" + host + "/blog/preview/{token}");
        assertThat(saved.get("blocked_uri")).isEqualTo("inline");
        assertThat(((Number) saved.get("occurrence_count")).intValue()).isEqualTo(2);
        assertNoTokenInDbOrLog();
    }

    @Test
    void blockedUri側の共有リンクのトークンも伏せる() {
        String body = """
                {"csp-report":{"document-uri":"http://%s/teams/my-team",
                "blocked-uri":"http://%s/shared/%s/","violated-directive":"frame-src","disposition":"enforce"}}
                """.formatted(host, host, TOKEN_1);
        post(body);

        Map<String, Object> saved = jdbc.queryForMap(
                "SELECT document_uri, blocked_uri FROM csp_reports WHERE user_agent = ?", userAgent);
        assertThat(saved.get("document_uri")).isEqualTo("http://" + host + "/teams/my-team");
        assertThat(saved.get("blocked_uri")).isEqualTo("http://" + host + "/shared/{token}/");
        assertNoTokenInDbOrLog();
    }

    /**
     * CMP-261212-1303 の回帰補強: プレビュー以外のトークンページ（共有・招待・委員会招待・連絡先招待・見守り招待）でも、
     * 実 HTTP 受信から実 DB 保存・集約・ログまでトークンが伏せられることを固定する（実機 R4〜R8b に対応する IT）。
     * トークンは各ルートの発行元と同じ形（金庫の base64url 43 字、見守り招待は 16 進 32 字）を実行時に作り、
     * 固定値をソースに置かない。違反は 1 件ずつ順に送る（同時受信の重複行は別件で扱う）。
     */
    @ParameterizedTest(name = "{0}（{1}）")
    @CsvSource({
            "/shared/,base64url",
            "/invite/,base64url",
            "/committee-invitations/,base64url",
            "/contact-invite/,base64url",
            "/care-links/invitations/,hex32"})
    void プレビュー以外のトークンページでもトークンだけが違う違反を伏せた値で1行に集約しDBとログに平文を残さない(
            String route, String format) {
        String first = issueToken(format);
        String second = issueToken(format);
        assertThat(second).isNotEqualTo(first);

        for (String token : new String[]{first, second}) {
            String body = """
                    {"csp-report":{"document-uri":"http://%s%s%s",
                    "referrer":"http://%s%s%s","blocked-uri":"inline","violated-directive":"script-src-attr",
                    "effective-directive":"script-src-attr","disposition":"enforce","status-code":200}}
                    """.formatted(host, route, token, host, route, token);
            post(body);
        }

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM csp_reports WHERE user_agent = ?",
                Long.class, userAgent)).isEqualTo(1L);
        Map<String, Object> saved = jdbc.queryForMap(
                "SELECT document_uri, blocked_uri, occurrence_count FROM csp_reports WHERE user_agent = ?", userAgent);
        assertThat(saved.get("document_uri")).isEqualTo("http://" + host + route + "{token}");
        assertThat(saved.get("blocked_uri")).isEqualTo("inline");
        assertThat(((Number) saved.get("occurrence_count")).intValue()).isEqualTo(2);
        assertNoTokenInDbOrLog(first, second);
    }

    private static final SecureRandom RANDOM = new SecureRandom();

    /** 発行元と同じ形のトークンを実行時に作る（base64url: 32 バイト・パディング無し 43 字、hex32: 16 バイトの 16 進）。 */
    private static String issueToken(String format) {
        byte[] bytes = new byte[format.equals("hex32") ? 16 : 32];
        RANDOM.nextBytes(bytes);
        return format.equals("hex32")
                ? HexFormat.of().formatHex(bytes)
                : Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private void post(String body) {
        HttpHeaders headers = new HttpHeaders();
        headers.set("Content-Type", "application/csp-report");
        headers.set("User-Agent", userAgent);
        ResponseEntity<String> response = http.postForEntity("/api/v1/security/csp-reports",
                new HttpEntity<>(body, headers), String.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
    }

    private void assertNoTokenInDbOrLog() {
        assertNoTokenInDbOrLog(TOKEN_1, TOKEN_2);
    }

    private void assertNoTokenInDbOrLog(String... tokens) {
        for (String token : tokens) {
            assertThat(jdbc.queryForObject("""
                    SELECT COUNT(*) FROM csp_reports
                    WHERE document_uri LIKE ? OR blocked_uri LIKE ? OR original_policy LIKE ?
                       OR script_sample LIKE ? OR violated_directive LIKE ?
                    """, Long.class, "%" + token + "%", "%" + token + "%", "%" + token + "%",
                    "%" + token + "%", "%" + token + "%")).as("csp_reports に平文トークン").isZero();
        }
        String logText = logs.list.stream().map(ILoggingEvent::getFormattedMessage).reduce("", (a, b) -> a + "\n" + b);
        assertThat(logs.list).as("新規記録の INFO ログが採取できている")
                .anySatisfy(e -> assertThat(e.getLevel()).isEqualTo(Level.INFO));
        assertThat(logText).doesNotContain(tokens);
    }
}
