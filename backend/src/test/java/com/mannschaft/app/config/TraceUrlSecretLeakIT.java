package com.mannschaft.app.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.mannschaft.app.auth.service.AuthTokenService;
import com.mannschaft.app.auth.service.RoleClaimResolver;
import com.mannschaft.app.auth.service.StatusClaimResolver;
import com.mannschaft.app.common.token.SecretTokenVault;
import com.mannschaft.app.role.entity.InviteTokenEntity;
import com.mannschaft.app.role.repository.InviteTokenRepository;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tag;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 試練（CMP-261227-0802）: 秘密を含むパスを実 HTTP で叩いても、外へ送り出す span のどこにも平文が載らない。
 *
 * <p><b>なぜ RANDOM_PORT か</b>: {@code http.url} の値は、Spring MVC がハンドラを解決したか・Security フィルタで
 * 止まったか・非同期で完了したかで決まるため、実 Tomcat と実フィルタ連鎖を通し、エクスポーターが受け取った span で確かめる。</p>
 *
 * <p><b>専用コンテキストの理由</b>: Boot のテストは既定で tracing を無効にするので {@code @AutoConfigureObservability} が要る。
 * 送信先を差し替えた構成は共通基底と揃えられないため、{@code @DirtiesContext(AFTER_CLASS)} で閉じる。</p>
 *
 * <p>要求ごとに新しい trace ID を {@code traceparent} で渡し、その trace ID の span だけを見る。
 * サーバー span が届き {@code http.url} が期待値であることを先に確かめるので、span が 0 件なら失敗する。</p>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "management.tracing.sampling.probability=1.0",
        "management.otlp.tracing.export.enabled=false"})
@AutoConfigureObservability
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("試練 CMP-261227-0802: 送り出す span に URL の秘密が載らない（実 HTTP）")
class TraceUrlSecretLeakIT extends AbstractMySqlIntegrationTest {

    private static final AttributeKey<String> HTTP_URL = AttributeKey.stringKey("http.url");

    private static final AttributeKey<String> PATH_IDS = AttributeKey.stringKey("path.ids");

    private static final Duration HTTP_TIMEOUT = Duration.ofSeconds(20);

    private static final Duration SPAN_WAIT = Duration.ofSeconds(20);

    /** ひな形が無い5階層のパス。 */
    private static final String FIVE_SEGMENTS = "/{segment}/{segment}/{segment}/{segment}/{segment}";

    @LocalServerPort
    private int port;

    @Autowired
    private CollectingSpanExporter exporter;

    @Autowired
    private SdkTracerProvider tracerProvider;

    @Autowired
    private MeterRegistry meterRegistry;

    @Autowired
    private AuthTokenService authTokenService;

    @Autowired
    private RoleClaimResolver roleClaimResolver;

    @Autowired
    private StatusClaimResolver statusClaimResolver;

    @Autowired
    private InviteTokenRepository inviteTokenRepository;

    @Autowired
    private SecretTokenVault vault;

    @Autowired
    private PlatformTransactionManager txManager;

    @PersistenceContext
    private EntityManager em;

    private final HttpClient client = HttpClient.newBuilder()
            .connectTimeout(HTTP_TIMEOUT)
            .version(HttpClient.Version.HTTP_1_1)
            .build();

    static Stream<Arguments> secretPaths() {
        // 名前, メソッド, パス（{t} に秘密が入る）, Accept, ログインするか, 期待する状態コード, 期待する http.url
        return Stream.of(
                Arguments.of("401（Security フィルタで止まる）", "GET", "/api/v1/invite/{t}/qr", "*/*", false, 401,
                        "/api/v1/invite/{token}/qr"),
                Arguments.of("404（ログイン後の存在しないパス）", "GET", "/api/v1/cmp0802-no-such-route/{t}", "*/*", true,
                        404, "/**"),
                Arguments.of("405", "POST", "/api/v1/invite/{t}/qr", "*/*", true, 405, FIVE_SEGMENTS),
                Arguments.of("LINE Webhook", "POST", "/api/v1/line/webhook/{t}", "*/*", false, 400,
                        "/api/v1/line/webhook/{webhookSecret}"),
                Arguments.of("Incoming Webhook", "POST", "/incoming/{t}", "*/*", false, 401, "/incoming/{token}"),
                Arguments.of("招待の QR（無効なトークン・Accept: image/png）", "GET", "/api/v1/invite/{t}/qr",
                        "image/png", true, 404, "/api/v1/invite/{token}/qr"));
    }

    @ParameterizedTest(name = "[{index}] {0}")
    @MethodSource("secretPaths")
    void 秘密を含むパスの平文がspanに載らない(String name, String method, String pathTemplate, String accept,
            boolean login, int expectedStatus, String expectedUrl) throws Exception {
        String secret = newSecret();
        String traceId = newTraceId();

        HttpResponse<byte[]> response = send(method, pathTemplate.replace("{t}", secret), accept,
                login ? bearer(newUser(false)) : null, traceId);

        SpanData server = awaitServerSpan(traceId, expectedUrl);
        assertNoSecret(traceId, secret);
        assertThat(response.statusCode()).as("狙った応答の経路を通ったこと").isEqualTo(expectedStatus);
        assertThat(server.getAttributes().get(PATH_IDS)).as("数字の ID が無いので path.ids は付かない").isNull();
    }

    @Test
    @DisplayName("成功（200）: 有効な招待の QR でも平文が載らない")
    void 成功した要求の平文がspanに載らない() throws Exception {
        String secret = newSecret();
        String traceId = newTraceId();
        InviteTokenEntity invite = inviteTokenRepository.save(InviteTokenEntity.builder()
                .tokenHash(vault.hash(secret)).teamId(1L).roleId(1L).usedCount(0).build());
        try {
            HttpResponse<byte[]> response = send("GET", "/api/v1/invite/" + secret + "/qr", "image/png",
                    bearer(newUser(false)), traceId);

            awaitServerSpan(traceId, "/api/v1/invite/{token}/qr");
            assertNoSecret(traceId, secret);
            assertThat(response.statusCode()).isEqualTo(200);
        } finally {
            inviteTokenRepository.deleteById(invite.getId());
        }
    }

    @Test
    @DisplayName("成功（200）: 数字の ID は path.ids に入り、Prometheus のタグには入らない")
    void 数字のIDはpathIdsに入りMeterのタグには入らない() throws Exception {
        String traceId = newTraceId();
        Long userId = newUser(true);

        HttpResponse<byte[]> response = send("GET", "/api/v1/system-admin/gdpr/purge-status/" + userId, "*/*",
                bearer(userId), traceId);

        SpanData server = awaitServerSpan(traceId, "/api/v1/system-admin/gdpr/purge-status/{userId}");
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(server.getAttributes().get(PATH_IDS)).isEqualTo("userId=" + userId);

        Collection<Meter> meters = meterRegistry.find("http.server.requests").meters();
        assertThat(meters).as("この要求の Meter があること（空検証の防止）")
                .anyMatch(meter -> "/api/v1/system-admin/gdpr/purge-status/{userId}".equals(meter.getId().getTag("uri")));
        assertThat(meters).allSatisfy(meter -> assertThat(meter.getId().getTags()).extracting(Tag::getKey)
                .doesNotContain("path.ids", "http.url", "path_ids", "http_url"));
    }

    @Test
    @DisplayName("非同期の応答（StreamingResponseBody）: 完了時も生の URI に戻らない")
    void 非同期の応答でも生のURIが載らない() throws Exception {
        String traceId = newTraceId();
        Long userId = newUser(true);

        // このパスには変数が無い。生の URI とひな形を見分けるため、1文字だけパーセント符号化して送る（%74 = t）。
        HttpResponse<byte[]> response = send("GET", "/api/v1/system-admin/gdpr/purge-status/expor%74.csv", "*/*",
                bearer(userId), traceId);

        assertThat(response.statusCode()).isEqualTo(200);
        // 現状は本文の送信後の ASYNC ディスパッチを Security が拒否し、span のひな形が /error に変わる（本件とは別の不具合）。
        // その修正で赤にならないよう、直った後のひな形も認める。
        assertThat(awaitServerSpan(traceId).getAttributes().get(HTTP_URL))
                .isIn("/error", "/api/v1/system-admin/gdpr/purge-status/export.csv");
        assertNoSecret(traceId, "expor%74");
    }

    /** その要求のサーバー span が届き、{@code http.url} が期待値と一致することを確かめて返す。 */
    private SpanData awaitServerSpan(String traceId, String expectedUrl) {
        SpanData server = awaitServerSpan(traceId);
        assertThat(server.getAttributes().get(HTTP_URL)).as("http.url（全属性: %s）", server.getAttributes())
                .isEqualTo(expectedUrl);
        return server;
    }

    private SpanData awaitServerSpan(String traceId) {
        await().atMost(SPAN_WAIT).untilAsserted(() -> {
            tracerProvider.forceFlush().join(5, TimeUnit.SECONDS);
            assertThat(serverSpans(traceId)).as("要求のサーバー span が1件届くこと").hasSize(1);
        });
        return serverSpans(traceId).get(0);
    }

    private List<SpanData> serverSpans(String traceId) {
        return exporter.spansOf(traceId).stream().filter(span -> span.getKind() == SpanKind.SERVER).toList();
    }

    /** 同じ trace の全 span について、名前・全属性・全 event（例外の文面とスタックトレースを含む）・status を調べる。 */
    private void assertNoSecret(String traceId, String secret) {
        assertThat(exporter.spansOf(traceId)).isNotEmpty().allSatisfy(span -> {
            assertThat(span.getName()).as("span 名").doesNotContain(secret);
            assertThat(span.getAttributes().asMap().toString()).as("属性: %s", span.getName()).doesNotContain(secret);
            assertThat(span.getStatus().getDescription()).as("status: %s", span.getName()).doesNotContain(secret);
            assertThat(span.getEvents()).allSatisfy(event -> {
                assertThat(event.getName()).as("event 名: %s", span.getName()).doesNotContain(secret);
                assertThat(event.getAttributes().asMap().toString()).as("event: %s", span.getName())
                        .doesNotContain(secret);
            });
        });
    }

    private HttpResponse<byte[]> send(String method, String path, String accept, String bearer, String traceId)
            throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .timeout(HTTP_TIMEOUT)
                .header("Accept", accept)
                .header("Content-Type", "application/json")
                .header("traceparent", "00-" + traceId + "-" + traceId.substring(16) + "-01")
                .method(method, "POST".equals(method)
                        ? HttpRequest.BodyPublishers.ofString("{}")
                        : HttpRequest.BodyPublishers.noBody());
        if (bearer != null) {
            request.header("Authorization", "Bearer " + bearer);
        }
        return client.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    private String bearer(Long userId) {
        return authTokenService.issueAccessToken(userId, roleClaimResolver.resolveRoles(userId),
                statusClaimResolver.isPendingParentalConsent(userId));
    }

    private Long newUser(boolean systemAdmin) {
        long id = UUID.randomUUID().getMostSignificantBits() & Long.MAX_VALUE;
        new TransactionTemplate(txManager).executeWithoutResult(status -> {
            MembershipTestHelper.insertActiveUser(em, id);
            if (systemAdmin) {
                MembershipTestHelper.insertUserRole(em, id, "SYSTEM_ADMIN", null, null);
            }
        });
        return id;
    }

    private static String newSecret() {
        return "cmp0802probe" + newTraceId();
    }

    private static String newTraceId() {
        return UUID.randomUUID().toString().replace("-", "");
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class SpanExporterConfiguration {

        @Bean
        CollectingSpanExporter collectingSpanExporter() {
            return new CollectingSpanExporter();
        }
    }

    /** 送り出される span をためるだけの送信先。 */
    static class CollectingSpanExporter implements SpanExporter {

        private final Queue<SpanData> spans = new ConcurrentLinkedQueue<>();

        List<SpanData> spansOf(String traceId) {
            return spans.stream().filter(span -> traceId.equals(span.getTraceId())).toList();
        }

        @Override
        public CompletableResultCode export(Collection<SpanData> batch) {
            spans.addAll(batch);
            return CompletableResultCode.ofSuccess();
        }

        @Override
        public CompletableResultCode flush() {
            return CompletableResultCode.ofSuccess();
        }

        @Override
        public CompletableResultCode shutdown() {
            return CompletableResultCode.ofSuccess();
        }
    }
}
