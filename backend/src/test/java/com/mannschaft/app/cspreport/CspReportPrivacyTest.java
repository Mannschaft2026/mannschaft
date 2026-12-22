package com.mannschaft.app.cspreport;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.cspreport.controller.CspReportController;
import com.mannschaft.app.cspreport.dto.CspReportRequest;
import com.mannschaft.app.cspreport.entity.CspReportEntity;
import com.mannschaft.app.cspreport.repository.CspReportRepository;
import com.mannschaft.app.cspreport.service.CspReportService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.slf4j.LoggerFactory;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** CSPのURL保存・集約・ログ境界を、外部へ渡す期待値で固定する回帰試験。 */
class CspReportPrivacyTest {
    private final CspReportRepository repository = mock(CspReportRepository.class);
    private final CspReportService service = new CspReportService(repository);
    private final Logger serviceLogger = (Logger) LoggerFactory.getLogger(CspReportService.class);
    private final Logger controllerLogger = (Logger) LoggerFactory.getLogger(CspReportController.class);
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    private Level originalServiceLevel;
    private Level originalControllerLevel;
    private CspReportEntity saved;
    private String lookupHash;

    @BeforeEach
    void ログを採取する() {
        originalServiceLevel = serviceLogger.getLevel();
        originalControllerLevel = controllerLogger.getLevel();
        serviceLogger.setLevel(Level.DEBUG);
        controllerLogger.setLevel(Level.DEBUG);
        logs.start();
        serviceLogger.addAppender(logs);
        controllerLogger.addAppender(logs);
        when(repository.findByReportHash(anyString())).thenAnswer(invocation -> {
            lookupHash = invocation.getArgument(0);
            return Optional.empty();
        });
        when(repository.save(any(CspReportEntity.class))).thenAnswer(invocation -> {
            saved = invocation.getArgument(0);
            return saved;
        });
    }

    @AfterEach
    void ロガーを復元する() {
        serviceLogger.detachAppender(logs);
        controllerLogger.detachAppender(logs);
        logs.stop();
        serviceLogger.setLevel(originalServiceLevel);
        controllerLogger.setLevel(originalControllerLevel);
    }

    @Test
    void URLの秘密部分を除いた同一値を保存とハッシュとログへ渡す() throws Exception {
        service.receive(CspReportRequest.builder()
                .documentUri("https://user:password@example.test:8443/a%2Fb?token=private-query#private-fragment")
                .blockedUri("http://another:password@cdn.example.test/a%20b.js?key=private-key#private-anchor")
                .violatedDirective("script-src").build(), "127.0.0.1", "privacy-test");

        assertThat(saved.getDocumentUri()).isEqualTo("https://example.test:8443/a%2Fb");
        assertThat(saved.getBlockedUri()).isEqualTo("http://cdn.example.test/a%20b.js");
        String expectedHash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(
                "script-src|https://example.test:8443/a%2Fb|http://cdn.example.test/a%20b.js"
                        .getBytes(StandardCharsets.UTF_8)));
        assertThat(saved.getReportHash()).isEqualTo(expectedHash);
        assertThat(lookupHash).isEqualTo(expectedHash);
        assertThat(logText()).contains("https://example.test:8443/a%2Fb", "http://cdn.example.test/a%20b.js")
                .doesNotContain("password", "private-", "user:", "another:");
    }

    @ParameterizedTest
    @CsvSource({"'',''", "inline,inline", "eval,eval", "wasm-eval,wasm-eval", "about:blank,about:blank", "data:text/plain;private-payload,data:",
            "blob:https://example.test/private-identifier,blob:",
            "https://example.test/a%2fb,https://example.test/a%2fb", "https://example.test,https://example.test",
            "/local/path,/local/path", "https://user:private-password@example.test/a%zz?token=private-query,/invalid-uri"})
    void CSP分類と通常パスを保持し埋込み内容を残さない(String input, String expected) {
        service.receive(CspReportRequest.builder().documentUri(input).blockedUri(input).build(), null, null);

        assertThat(saved.getDocumentUri()).isEqualTo(expected);
        assertThat(saved.getBlockedUri()).isEqualTo(expected);
    }

    @Test
    void nullのURLはnullのまま保存する() {
        service.receive(CspReportRequest.builder().build(), null, null);

        assertThat(saved.getDocumentUri()).isNull();
        assertThat(saved.getBlockedUri()).isNull();
    }

    @Test
    void queryとfragmentの違いだけでは集約ハッシュを変えない() {
        service.receive(CspReportRequest.builder().documentUri("https://example.test/page?token=first#first")
                .blockedUri("https://cdn.example.test/script.js?key=first#first").build(), null, null);
        String firstHash = lookupHash;

        service.receive(CspReportRequest.builder().documentUri("https://example.test/page?token=second#second")
                .blockedUri("https://cdn.example.test/script.js?key=second#second").build(), null, null);

        assertThat(lookupHash).isEqualTo(firstHash);
    }

    @Test
    void 保存上限超過のURLは固定値にしてハッシュとログも揃える() throws Exception {
        String origin = "https://example.test/";
        String expected = "/invalid-uri";

        service.receive(CspReportRequest.builder().documentUri(origin + "a".repeat(1100))
                .blockedUri("inline").build(), null, null);

        assertThat(saved.getDocumentUri()).isEqualTo(expected);
        String expectedHash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(
                ("|" + expected + "|inline").getBytes(StandardCharsets.UTF_8)));
        assertThat(lookupHash).isEqualTo(expectedHash);
        assertThat(logText()).contains(expected).doesNotContain("a".repeat(1001));
    }

    @Test
    void 上限ちょうどのencodedパスは保持し上限超過を途中で切断しない() {
        String origin = "https://example.test/";
        String boundary = origin + "a".repeat(1000 - origin.length() - 3) + "%2F";

        service.receive(CspReportRequest.builder().documentUri(boundary).blockedUri("inline").build(), null, null);
        assertThat(saved.getDocumentUri()).isEqualTo(boundary);

        String overflowing = origin + "a".repeat(999 - origin.length()) + "%2F";
        service.receive(CspReportRequest.builder().documentUri(overflowing).blockedUri("inline").build(), null, null);
        assertThat(saved.getDocumentUri()).isEqualTo("/invalid-uri");
    }

    @Test
    void 長さ判定より先にURLの秘密部分を除去する() {
        service.receive(CspReportRequest.builder()
                .documentUri("https://example.test/page?token=" + "x".repeat(2000))
                .blockedUri("https://user:" + "p".repeat(2000) + "@cdn.example.test/script.js")
                .build(), null, null);

        assertThat(saved.getDocumentUri()).isEqualTo("https://example.test/page");
        assertThat(saved.getBlockedUri()).isEqualTo("https://cdn.example.test/script.js");
        assertThat(logText()).doesNotContain("x".repeat(100), "p".repeat(100));
    }

    @Test
    void パース失敗の本文と例外本文をログへ残さず204を返す() throws Exception {
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new CspReportController(service, new ObjectMapper())).build();

        mvc.perform(post("/api/v1/security/csp-reports").contentType("application/csp-report")
                        .content("{\"document-uri\":\"https://example.test/?token=private-body\",private-error"))
                .andExpect(status().isNoContent());
        mvc.perform(post("/api/v1/security/csp-reports").contentType("application/json").content("null"))
                .andExpect(status().isNoContent());

        assertThat(logText()).doesNotContain("private-body", "private-error", "document-uri", "https://", "body=null");
        assertThat(logs.list).anySatisfy(event -> assertThat(event.getLevel()).isEqualTo(Level.WARN));
        assertThat(logs.list).allSatisfy(event -> assertThat(event.getThrowableProxy()).isNull());
    }

    // ---- CMP-261212-1303: パス中の capability（トークン）を伏せる ----

    private static final String TOKEN_1 = "nCD_cO9V0KmZ5MrMOBkwrpOHSR2BuVfEPmbOnWlDNnU";
    private static final String TOKEN_2 = "BKGYkrtdmfmO6QSbTG0JG6llhjoTMQwikXafvMrRhO4";

    @ParameterizedTest
    @CsvSource({
            "/blog/preview/,document", "/shared/,document", "/invite/,document",
            "/committee-invitations/,document", "/contact-invite/,document", "/care-links/invitations/,document",
            "/blog/preview/,blocked", "/shared/,blocked", "/invite/,blocked",
            "/committee-invitations/,blocked", "/contact-invite/,blocked", "/care-links/invitations/,blocked"})
    void トークンページのトークンを伏せた同一値を保存とハッシュとログへ渡す(String route, String field) throws Exception {
        String raw = "http://localhost:3022" + route + TOKEN_1;
        String expected = "http://localhost:3022" + route + "{token}";
        CspReportRequest.CspReportRequestBuilder builder = CspReportRequest.builder().violatedDirective("script-src-attr");
        if (field.equals("document")) {
            builder.documentUri(raw).blockedUri("inline");
        } else {
            builder.documentUri("http://localhost:3022/teams/my-team").blockedUri(raw);
        }

        service.receive(builder.build(), "127.0.0.1", "privacy-test");

        String doc = field.equals("document") ? expected : "http://localhost:3022/teams/my-team";
        String blocked = field.equals("document") ? "inline" : expected;
        assertThat(saved.getDocumentUri()).isEqualTo(doc);
        assertThat(saved.getBlockedUri()).isEqualTo(blocked);
        String expectedHash = sha256("script-src-attr|" + doc + "|" + blocked);
        assertThat(saved.getReportHash()).isEqualTo(expectedHash);
        assertThat(lookupHash).isEqualTo(expectedHash);
        assertThat(logText()).contains(expected).doesNotContain(TOKEN_1);
    }

    @Test
    void 相対パスのトークンも伏せる() {
        service.receive(CspReportRequest.builder().documentUri("/shared/" + TOKEN_1)
                .blockedUri("/invite/" + TOKEN_1 + "?x=" + TOKEN_2 + "#" + TOKEN_2).build(), null, null);

        assertThat(saved.getDocumentUri()).isEqualTo("/shared/{token}");
        assertThat(saved.getBlockedUri()).isEqualTo("/invite/{token}");
        assertThat(logText()).doesNotContain(TOKEN_1, TOKEN_2);
    }

    @Test
    void トークンだけが違うレポートは同じハッシュに集約する() {
        service.receive(CspReportRequest.builder().violatedDirective("script-src-attr")
                .documentUri("https://example.test/blog/preview/" + TOKEN_1).blockedUri("inline").build(), null, null);
        String firstHash = lookupHash;

        service.receive(CspReportRequest.builder().violatedDirective("script-src-attr")
                .documentUri("https://example.test/blog/preview/" + TOKEN_2).blockedUri("inline").build(), null, null);

        assertThat(lookupHash).isEqualTo(firstHash);
    }

    @ParameterizedTest
    @CsvSource({
            "'https://example.test/BLOG/Preview/" + TOKEN_1 + "',https://example.test/blog/preview/{token}",
            "'https://example.test/shared/" + TOKEN_1 + "/',https://example.test/shared/{token}/",
            "'https://example.test/shared/" + TOKEN_1 + "/x',https://example.test/shared/{token}/x",
            "'https://example.test/invite/abc%2Ddef',https://example.test/invite/{token}",
            "'https://user:pw@example.test:8443/contact-invite/" + TOKEN_1 + "?a=b#c',https://example.test:8443/contact-invite/{token}",
            "'https://example.test/unknown/" + TOKEN_1 + "',https://example.test/unknown/{redacted}",
            "https://example.test/unknown/123e4567-e89b-12d3-a456-426614174000,https://example.test/unknown/{redacted}",
            "https://example.test/blog/preview,https://example.test/blog/preview",
            "https://example.test/blog/preview/,https://example.test/blog/preview/",
            "https://example.test/blog/previewx/abcdefgh,https://example.test/blog/previewx/abcdefgh",
            "https://example.test/teams/my-team/blog/12,https://example.test/teams/my-team/blog/12",
            "https://example.test/teams/my-team/blog/some-long-lowercase-slug-1a2b3c4d,https://example.test/teams/my-team/blog/some-long-lowercase-slug-1a2b3c4d"})
    void パスの変形と保険と対照(String input, String expected) {
        service.receive(CspReportRequest.builder().documentUri(input).blockedUri(input).build(), null, null);

        assertThat(saved.getDocumentUri()).isEqualTo(expected);
        assertThat(saved.getBlockedUri()).isEqualTo(expected);
        assertThat(logText()).doesNotContain(TOKEN_1, "abc%2Ddef");
    }

    @Test
    void 上限判定は伏せた後の長さで行う() {
        // 伏せる前は 1000 字を超えるが、伏せた後は収まる
        String longToken = "Ab3".repeat(330);
        String before = "https://example.test/shared/" + longToken;
        assertThat(before.length()).isGreaterThan(1000);

        service.receive(CspReportRequest.builder().documentUri(before).blockedUri("inline").build(), null, null);
        assertThat(saved.getDocumentUri()).isEqualTo("https://example.test/shared/{token}");

        // 伏せた後でも 1001 字なら固定値
        String prefix = "https://example.test/shared/{token}/";
        String afterOver = "https://example.test/shared/" + TOKEN_1 + "/" + "a".repeat(1001 - prefix.length());
        service.receive(CspReportRequest.builder().documentUri(afterOver).blockedUri("inline").build(), null, null);
        assertThat(saved.getDocumentUri()).isEqualTo("/invalid-uri");

        // 伏せた後ちょうど 1000 字なら保持
        String afterExact = "https://example.test/shared/" + TOKEN_1 + "/" + "a".repeat(1000 - prefix.length());
        service.receive(CspReportRequest.builder().documentUri(afterExact).blockedUri("inline").build(), null, null);
        assertThat(saved.getDocumentUri()).hasSize(1000).startsWith(prefix);
    }

    @Test
    void referrerとsourceFileのトークンは保存もログもしない() throws Exception {
        // 回帰固定: 現行 DTO は referrer・source-file を捨てる。DTO に足したときに漏れないことを固定する。
        // 本番の ObjectMapper（Spring Boot 既定）と同じく未知の項目で失敗しない設定にする
        ObjectMapper bootLikeMapper = new ObjectMapper()
                .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new CspReportController(service, bootLikeMapper)).build();
        String body = """
                {"csp-report":{"document-uri":"https://example.test/blog/preview/%s",
                "referrer":"https://example.test/shared/%s","source-file":"https://example.test/invite/%s",
                "blocked-uri":"inline","violated-directive":"script-src-attr","line-number":1627,"column-number":12}}
                """.formatted(TOKEN_1, TOKEN_2, TOKEN_2);

        mvc.perform(post("/api/v1/security/csp-reports").contentType("application/csp-report").content(body))
                .andExpect(status().isNoContent());

        assertThat(saved).isNotNull();
        assertThat(String.join("|", String.valueOf(saved.getDocumentUri()), String.valueOf(saved.getBlockedUri()),
                String.valueOf(saved.getViolatedDirective()), String.valueOf(saved.getEffectiveDirective()),
                String.valueOf(saved.getOriginalPolicy()), String.valueOf(saved.getScriptSample()),
                String.valueOf(saved.getDisposition()), String.valueOf(saved.getReportHash())))
                .doesNotContain(TOKEN_1, TOKEN_2);
        assertThat(logText()).doesNotContain(TOKEN_1, TOKEN_2);
    }

    private static String sha256(String input) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(input.getBytes(StandardCharsets.UTF_8)));
    }

    private String logText() {
        return logs.list.stream().map(ILoggingEvent::getFormattedMessage).reduce("", (a, b) -> a + "\n" + b);
    }
}
