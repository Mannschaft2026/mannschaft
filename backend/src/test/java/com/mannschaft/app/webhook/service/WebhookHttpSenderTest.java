package com.mannschaft.app.webhook.service;

import com.mannschaft.app.webhook.WebhookDeliveryFormat;
import com.mannschaft.app.webhook.util.HmacSignatureUtil;
import com.mannschaft.app.webhook.util.SsrfGuard;
import com.sun.net.httpserver.Headers;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 送信 Webhook の送信を、手元（127.0.0.1）に立てた HTTPS の受信サーバーで確かめる。外部へは送らない。
 *
 * <p>手元の受信サーバーへ届かせるため、アドレスの検査だけは「本番の検査 − 127.0.0.1」に差し替える。
 * 拒否を確かめるテストは本番の検査のまま使う。</p>
 */
@ExtendWith(OutputCaptureExtension.class)
@DisplayName("送信 Webhook の HTTPS 送信")
class WebhookHttpSenderTest {

    private static final String HOST = LocalHttpsReceiver.HOST;
    private static final String SECRET = "very-secret-signing-key";
    private static final String BODY = "{\"eventId\":\"e\",\"title\":\"総会\"}";
    private static final Instant NOW = Instant.parse("2026-12-26T01:02:03.456Z");

    @TempDir
    static Path tempDir;

    private static LocalHttpsReceiver.Tls tls;

    private final List<String> resolvedHosts = new CopyOnWriteArrayList<>();
    private LocalHttpsReceiver receiver;

    @BeforeAll
    static void createCertificate() throws Exception {
        tls = LocalHttpsReceiver.Tls.create(tempDir);
    }

    @BeforeEach
    void startServer() throws IOException {
        receiver = new LocalHttpsReceiver(tls);
    }

    @AfterEach
    void stopServer() {
        receiver.close();
    }

    // 送る内容 -----------------------------------------------------------------

    @Test
    @DisplayName("本文をそのまま POST し、時刻と本文を連結したものへの署名・識別子・種別をヘッダーに付ける")
    void 署名とヘッダー() throws Exception {
        assertThat(sender(NOW).send(delivery(receiver.url("/hook?a=1"), 5000)))
                .isEqualTo(new WebhookSendResult(200, null));

        assertThat(receiver.received).hasSize(1);
        LocalHttpsReceiver.Received request = receiver.received.get(0);
        assertThat(request.method()).isEqualTo("POST");
        assertThat(request.path()).isEqualTo("/hook?a=1");
        assertThat(request.body()).isEqualTo(BODY);
        assertThat(request.headers().getFirst("Host")).startsWith(HOST);
        assertThat(request.headers().getFirst("Content-Type")).isEqualTo("application/json; charset=UTF-8");
        assertThat(request.headers().getFirst("X-Mannschaft-Event-Id")).isEqualTo("event-1");
        assertThat(request.headers().getFirst("X-Mannschaft-Event-Type")).isEqualTo("team.member.joined");
        assertThat(request.headers().getFirst("X-Mannschaft-Timestamp")).isEqualTo("1798246923");
        assertThat(request.headers().getFirst("X-Mannschaft-Signature"))
                .isEqualTo(LocalHttpsReceiver.signature(SECRET, "1798246923", BODY));
    }

    @Test
    @DisplayName("日本語を含むパスは、UTF-8 で符号化して送る")
    void 日本語のパス() {
        assertThat(sender(NOW).send(delivery(receiver.url("/フック?名=値"), 5000)).succeeded()).isTrue();
        assertThat(receiver.received).extracting(LocalHttpsReceiver.Received::path)
                .containsExactly("/%E3%83%95%E3%83%83%E3%82%AF?%E5%90%8D=%E5%80%A4");
    }

    @Test
    @DisplayName("再送では時刻と署名だけが変わり、本文と event_id は変わらない")
    void 再送は時刻と署名だけ変わる() {
        sender(NOW).send(delivery(receiver.url("/"), 5000));
        sender(NOW.plusSeconds(60)).send(delivery(receiver.url("/"), 5000));

        assertThat(receiver.received).hasSize(2);
        Headers first = receiver.received.get(0).headers();
        Headers second = receiver.received.get(1).headers();
        assertThat(second.getFirst("X-Mannschaft-Timestamp")).isNotEqualTo(first.getFirst("X-Mannschaft-Timestamp"));
        assertThat(second.getFirst("X-Mannschaft-Signature")).isNotEqualTo(first.getFirst("X-Mannschaft-Signature"));
        assertThat(second.getFirst("X-Mannschaft-Event-Id")).isEqualTo(first.getFirst("X-Mannschaft-Event-Id"));
        assertThat(receiver.received.get(1).body()).isEqualTo(receiver.received.get(0).body());
    }

    // 応答 -------------------------------------------------------------------

    @ParameterizedTest
    @ValueSource(ints = {201, 204, 299})
    @DisplayName("2xx は成功")
    void 二百番台は成功(int status) {
        receiver.handler = exchange -> exchange.sendResponseHeaders(status, -1);
        assertThat(sender(NOW).send(delivery(receiver.url("/"), 5000))).isEqualTo(new WebhookSendResult(status, null));
    }

    @ParameterizedTest
    @ValueSource(ints = {400, 404, 410, 500, 503})
    @DisplayName("4xx・5xx は失敗で、自動では送り直さない")
    void 四百五百番台は失敗(int status) {
        receiver.handler = exchange -> exchange.sendResponseHeaders(status, -1);
        assertThat(sender(NOW).send(delivery(receiver.url("/"), 5000)))
                .isEqualTo(new WebhookSendResult(status, WebhookDeliveryFailure.HTTP_STATUS));
        assertThat(receiver.received).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(ints = {301, 302, 307, 308})
    @DisplayName("リダイレクトは追わずに失敗とする")
    void リダイレクトは追わない(int status) {
        receiver.handler = exchange -> {
            exchange.getResponseHeaders().add("Location", receiver.url("/moved"));
            exchange.sendResponseHeaders(status, -1);
        };
        assertThat(sender(NOW).send(delivery(receiver.url("/start"), 5000)))
                .isEqualTo(new WebhookSendResult(status, WebhookDeliveryFailure.HTTP_STATUS));
        assertThat(receiver.received).extracting(LocalHttpsReceiver.Received::path).containsExactly("/start");
    }

    @Test
    @DisplayName("応答の途中で切られたら失敗とし、同じ要求を自動では送り直さない")
    void 切断は送り直さない() {
        receiver.handler = exchange -> {
            throw new IOException("応答せずに切る");
        };
        WebhookSendResult result = sender(NOW).send(delivery(receiver.url("/"), 5000));
        assertThat(result.responseStatus()).isNull();
        assertThat(result.failure()).isEqualTo(WebhookDeliveryFailure.CONNECTION);
        assertThat(receiver.received).hasSize(1);
    }

    @Test
    @DisplayName("本文が終わらない応答でも、状態コードだけで終わり本文を待たない")
    void 終わらない本文を待たない() {
        receiver.handler = exchange -> {
            exchange.sendResponseHeaders(200, 0);
            OutputStream out = exchange.getResponseBody();
            byte[] chunk = new byte[8192];
            while (!Thread.currentThread().isInterrupted()) {
                out.write(chunk);
                out.flush();
            }
        };
        Instant start = Instant.now();
        assertThat(sender(NOW).send(delivery(receiver.url("/"), 20_000))).isEqualTo(new WebhookSendResult(200, null));
        assertThat(Duration.between(start, Instant.now())).isLessThan(Duration.ofSeconds(10));
    }

    // 時間の上限 ---------------------------------------------------------------

    @Test
    @DisplayName("応答が無ければ時間切れにする。1秒未満の設定は1秒に丸める")
    void 応答が無ければ時間切れ() {
        receiver.handler = exchange -> sleep(10_000);
        Instant start = Instant.now();
        assertThat(sender(NOW).send(delivery(receiver.url("/"), 1)))
                .isEqualTo(new WebhookSendResult(null, WebhookDeliveryFailure.TIMEOUT));
        assertThat(Duration.between(start, Instant.now()))
                .isBetween(Duration.ofMillis(950), Duration.ofSeconds(6));
    }

    @Test
    @DisplayName("名前解決に時間がかかっても、全体の上限で時間切れになり、後から送ることもない")
    void 名前解決も全体の上限に含む() {
        WebhookHttpSender sender = sender(host -> {
            sleep(3000);
            return new InetAddress[] {InetAddress.getByName("127.0.0.1")};
        });
        Instant start = Instant.now();
        assertThat(sender.send(delivery(receiver.url("/"), 1000)))
                .isEqualTo(new WebhookSendResult(null, WebhookDeliveryFailure.TIMEOUT));
        assertThat(Duration.between(start, Instant.now())).isLessThan(Duration.ofMillis(2800));
        sleep(3000);
        assertThat(receiver.received).isEmpty();
    }

    @Test
    @DisplayName("回収の期限は、1回の送信の全体上限より長い")
    void 回収の期限は送信の上限より長い() {
        assertThat(WebhookHttpSender.MAX_TIMEOUT).isEqualTo(Duration.ofSeconds(30));
        assertThat(WebhookDeliveryStore.CLAIM_TIMEOUT).isGreaterThan(WebhookHttpSender.MAX_TIMEOUT.multipliedBy(2));
    }

    // 接続先の検査 --------------------------------------------------------------

    @Test
    @DisplayName("名前解決は1回だけで、検査した IP にだけ繋ぐ（検査の後に答えが変わっても影響しない）")
    void 名前解決は1回だけ() {
        List<String> calls = new ArrayList<>();
        WebhookHttpSender sender = sender(host -> {
            calls.add(host);
            // 2回目に内部の IP を返す DNS の付け替え
            return new InetAddress[] {InetAddress.getByName(calls.size() == 1 ? "127.0.0.1" : "10.0.0.1")};
        });
        assertThat(sender.send(delivery(receiver.url("/"), 5000)).succeeded()).isTrue();
        assertThat(calls).containsExactly(HOST);
    }

    @Test
    @DisplayName("名前が複数の IP を持ち、1つでも許可できなければ、どこにも繋がない")
    void 一つでも内部IPなら拒否() {
        WebhookHttpSender sender = sender(host -> new InetAddress[] {
                InetAddress.getByName("127.0.0.1"), InetAddress.getByName("10.0.0.1")});
        assertThat(sender.send(delivery(receiver.url("/"), 5000)))
                .isEqualTo(new WebhookSendResult(null, WebhookDeliveryFailure.BLOCKED_ADDRESS));
        assertThat(receiver.received).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"127.0.0.1", "[::1]", "[::ffff:127.0.0.1]", "[0:0:0:0:0:ffff:7f00:1]"})
    @DisplayName("IP を直書きした URL は名前解決を通らなくても拒否し、接続しない")
    void IP直書きも拒否(String host) {
        WebhookHttpSender production = new WebhookHttpSender(new HmacSignatureUtil(), clock(NOW), name -> {
            resolvedHosts.add(name);
            // 検査がこの答えだけを見ていれば通ってしまう、許可できる IP
            return new InetAddress[] {InetAddress.getByName("203.0.113.10")};
        }, SsrfGuard::isBlocked, tls.client());
        assertThat(production.send(delivery("https://" + host + ":" + receiver.port() + "/", 3000)))
                .isEqualTo(new WebhookSendResult(null, WebhookDeliveryFailure.BLOCKED_ADDRESS));
        assertThat(resolvedHosts).isEmpty();
        assertThat(receiver.received).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"https://2130706433:%d/", "https://0x7f000001:%d/", "https://127.1:%d/",
            "https://0177.0.0.1:%d/", "https://localhost:%d/"})
    @DisplayName("127.0.0.1 の別の書き方でも接続しない")
    void 別表記でも接続しない(String template) {
        WebhookSendResult result = new WebhookHttpSender(new HmacSignatureUtil(), clock(NOW),
                InetAddress::getAllByName, SsrfGuard::isBlocked, tls.client())
                .send(delivery(template.formatted(receiver.port()), 2000));
        assertThat(result.succeeded()).isFalse();
        assertThat(result.responseStatus()).isNull();
        assertThat(receiver.received).isEmpty();
    }

    @Test
    @DisplayName("名前を解決できなければ、その理由で失敗とする")
    void 名前を解決できない() {
        assertThat(sender(host -> {
            throw new UnknownHostException(host);
        }).send(delivery(receiver.url("/"), 5000)))
                .isEqualTo(new WebhookSendResult(null, WebhookDeliveryFailure.UNRESOLVED_HOST));
    }

    @ParameterizedTest
    @ValueSource(strings = {"http://hook.example.test/", "ftp://hook.example.test/", "https:///x", "::", "https://a b/"})
    @DisplayName("https 以外と読めない URL へは送らない")
    void https以外は送らない(String url) {
        assertThat(sender(NOW).send(delivery(url, 5000)))
                .isEqualTo(new WebhookSendResult(null, WebhookDeliveryFailure.INVALID_URL));
        assertThat(resolvedHosts).isEmpty();
    }

    @Test
    @DisplayName("JVM のプロキシ設定を使わず、検査した IP へ直接繋ぐ")
    void プロキシを使わない() {
        System.setProperty("https.proxyHost", "127.0.0.1");
        System.setProperty("https.proxyPort", "1");
        try {
            assertThat(sender(NOW).send(delivery(receiver.url("/"), 5000)).succeeded()).isTrue();
        } finally {
            System.clearProperty("https.proxyHost");
            System.clearProperty("https.proxyPort");
        }
    }

    // 証明書 -----------------------------------------------------------------

    @Test
    @DisplayName("信頼できる証明書でも、ホスト名が違えば送らない")
    void 証明書のホスト名を検証する() {
        assertThat(sender(NOW).send(delivery("https://other.example.test:" + receiver.port() + "/", 5000)))
                .isEqualTo(new WebhookSendResult(null, WebhookDeliveryFailure.TLS));
        assertThat(receiver.received).isEmpty();
    }

    @Test
    @DisplayName("本番の設定では、JVM が信頼しない証明書の相手へ送らない")
    void 信頼できない証明書へ送らない() {
        WebhookHttpSender sender = new WebhookHttpSender(new HmacSignatureUtil(), clock(NOW), this::loopback,
                address -> false, WebhookHttpSender.jvmTrustedContext());
        assertThat(sender.send(delivery(receiver.url("/"), 5000)))
                .isEqualTo(new WebhookSendResult(null, WebhookDeliveryFailure.TLS));
        assertThat(receiver.received).isEmpty();
    }

    // 秘密の扱い ---------------------------------------------------------------

    @Test
    @DisplayName("URL・署名鍵・応答本文をログに出さず、文字列化しても出さない")
    void 秘密を出さない(CapturedOutput output) {
        receiver.handler = exchange -> {
            byte[] body = "response-body-secret".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(500, body.length);
            exchange.getResponseBody().write(body);
        };
        ClaimedWebhookDelivery delivery = delivery(receiver.url("/url-path-secret"), 2000);
        WebhookSendResult failed = sender(NOW).send(delivery);
        receiver.handler = exchange -> {
            throw new IOException("切る");
        };
        WebhookSendResult cut = sender(NOW).send(delivery);

        assertThat(output.getAll() + delivery + failed + cut)
                .doesNotContain("url-path-secret", SECRET, "response-body-secret");
    }

    // 補助 ------------------------------------------------------------------

    private WebhookHttpSender sender(Instant now) {
        return LocalHttpsReceiver.sender(tls, clock(now), this::loopback);
    }

    private WebhookHttpSender sender(WebhookHttpSender.HostResolver resolver) {
        return LocalHttpsReceiver.sender(tls, clock(NOW), resolver);
    }

    private InetAddress[] loopback(String host) throws UnknownHostException {
        resolvedHosts.add(host);
        return new InetAddress[] {InetAddress.getByName("127.0.0.1")};
    }

    private static Clock clock(Instant now) {
        return Clock.fixed(now, ZoneOffset.UTC);
    }

    private static ClaimedWebhookDelivery delivery(String url, int timeoutMs) {
        return new ClaimedWebhookDelivery(1L, UUID.randomUUID(), "event-1", "team.member.joined", BODY,
                2L, "TEAM", 3L, url, SECRET, timeoutMs, WebhookDeliveryFormat.GENERIC);
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
