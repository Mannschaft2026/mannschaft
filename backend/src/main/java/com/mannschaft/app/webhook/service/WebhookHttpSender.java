package com.mannschaft.app.webhook.service;

import com.mannschaft.app.webhook.util.HmacSignatureUtil;
import com.mannschaft.app.webhook.util.SsrfGuard;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelOption;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.resolver.AddressResolver;
import io.netty.resolver.AddressResolverGroup;
import io.netty.resolver.InetNameResolver;
import io.netty.util.NetUtil;
import io.netty.util.concurrent.EventExecutor;
import io.netty.util.concurrent.Promise;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import reactor.core.Exceptions;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import reactor.netty.http.client.HttpClient;
import reactor.netty.resources.ConnectionProvider;

import javax.net.ssl.SSLException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeoutException;
import java.util.function.Predicate;

/**
 * 送信 Webhook を HTTPS の POST で送る（F09.9）。
 *
 * <h2>内部のアドレスへ送らせない（SSRF）</h2>
 * <p>名前解決は送るたびに自分で1回だけ行い、得られたすべての IP を検査して、1つでも許可できなければ送らない。
 * 接続には検査した IP だけを渡すので、検査の後に DNS の答えが変わっても別の IP へは繋がらない。URL が IP の直書きだと
 * Netty は名前解決の口を呼ばないが、検査は接続の前に済ませているので同じように拒否できる。
 * リダイレクトとプロキシは使わず、接続も使い回さない。SNI と証明書の検証は URL のホスト名のまま行う。</p>
 *
 * <h2>時間と大きさの上限</h2>
 * <p>名前解決から応答までの全体を {@link #MAX_TIMEOUT} 以内に収める。応答は状態コードだけを使い、
 * 本文は読まずに接続を閉じる。</p>
 */
@Component
public class WebhookHttpSender implements WebhookSender {

    static final Duration MIN_TIMEOUT = Duration.ofSeconds(1);

    /** 1回の送信（名前解決・接続・応答）の全体上限。 */
    static final Duration MAX_TIMEOUT = Duration.ofSeconds(30);

    private final HmacSignatureUtil signatureUtil;
    private final Clock clock;
    private final HostResolver hostResolver;
    private final Predicate<InetAddress> blocked;
    private final SslContext sslContext;

    @Autowired
    public WebhookHttpSender(HmacSignatureUtil signatureUtil, Clock clock) {
        this(signatureUtil, clock, InetAddress::getAllByName, SsrfGuard::isBlocked, jvmTrustedContext());
    }

    /** 試験用。名前解決・アドレスの検査・信頼する証明書を差し替える。 */
    WebhookHttpSender(HmacSignatureUtil signatureUtil, Clock clock, HostResolver hostResolver,
                      Predicate<InetAddress> blocked, SslContext sslContext) {
        this.signatureUtil = signatureUtil;
        this.clock = clock;
        this.hostResolver = hostResolver;
        this.blocked = blocked;
        this.sslContext = sslContext;
    }

    /** JVM が信頼する認証局で証明書を確かめる。 */
    static SslContext jvmTrustedContext() {
        try {
            return SslContextBuilder.forClient().build();
        } catch (SSLException e) {
            throw new IllegalStateException("Webhook 送信の TLS を準備できない", e);
        }
    }

    /** ホスト名からすべての IP を得る。 */
    @FunctionalInterface
    interface HostResolver {
        InetAddress[] resolve(String host) throws UnknownHostException;
    }

    @Override
    public WebhookSendResult send(ClaimedWebhookDelivery delivery) {
        URI uri = parse(delivery.url());
        if (uri == null) {
            return WebhookSendResult.noResponse(WebhookDeliveryFailure.INVALID_URL);
        }
        Duration timeout = Duration.ofMillis(Math.clamp(
                delivery.timeoutMs(), MIN_TIMEOUT.toMillis(), MAX_TIMEOUT.toMillis()));
        try {
            // 名前解決は止められない呼び出しなので別スレッドで行い、時間切れなら結果を捨てて送らない
            Integer status = Mono.fromCallable(() -> resolveAllowed(uri.getHost()))
                    .subscribeOn(Schedulers.boundedElastic())
                    .flatMap(addresses -> post(uri, addresses, delivery, timeout))
                    .timeout(timeout)
                    .block();
            return WebhookSendResult.ofStatus(status);
        } catch (RuntimeException e) {
            if (e.getCause() instanceof InterruptedException) {
                // 呼び出し側が、サーバーの停止による中断だと分かるようにする
                Thread.currentThread().interrupt();
            }
            return WebhookSendResult.noResponse(classify(Exceptions.unwrap(e)));
        }
    }

    private static URI parse(String url) {
        try {
            URI uri = URI.create(url);
            return "https".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null ? uri : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private List<InetAddress> resolveAllowed(String host) throws UnknownHostException {
        // IP の直書きは Netty が自分で読んで接続先にするので、Netty の読み方で得た IP を検査する
        byte[] literal = NetUtil.createByteArrayFromIpAddressString(host);
        List<InetAddress> addresses = literal != null
                ? List.of(InetAddress.getByAddress(literal))
                : Arrays.asList(hostResolver.resolve(host));
        if (addresses.isEmpty() || addresses.stream().anyMatch(blocked)) {
            throw new BlockedAddressException();
        }
        return addresses;
    }

    private Mono<Integer> post(URI uri, List<InetAddress> addresses, ClaimedWebhookDelivery delivery,
                               Duration timeout) {
        byte[] body = delivery.payload().getBytes(StandardCharsets.UTF_8);
        String timestamp = Long.toString(Instant.now(clock).getEpochSecond());
        String signature = signatureUtil.sign(timestamp + "." + delivery.payload(), delivery.signingSecret());
        CheckedAddresses resolver = new CheckedAddresses(addresses);

        HttpClient client = HttpClient.create(ConnectionProvider.newConnection())
                .noProxy()
                .followRedirect(false)
                // 接続が切れたときの自動の送り直しも止める。再送は配信ログの予定だけに従う
                .disableRetry(true)
                .keepAlive(false)
                .resolver(resolver)
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, (int) timeout.toMillis())
                .secure(spec -> spec.sslContext(sslContext));

        return client
                .headers(headers -> headers
                        .set("Content-Type", "application/json; charset=UTF-8")
                        .set("Content-Length", body.length)
                        .set("User-Agent", "Mannschaft-Webhook")
                        .set("X-Mannschaft-Timestamp", timestamp)
                        .set("X-Mannschaft-Signature", signature)
                        .set("X-Mannschaft-Event-Id", delivery.eventId())
                        .set("X-Mannschaft-Event-Type", delivery.eventType()))
                .post()
                .uri(uri)
                .send(Mono.fromSupplier(() -> Unpooled.wrappedBuffer(body)))
                .responseConnection((response, connection) ->
                        Mono.just(response.status().code()).doFinally(signal -> connection.dispose()))
                .next()
                .doFinally(signal -> resolver.close());
    }

    private static WebhookDeliveryFailure classify(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof BlockedAddressException) {
                return WebhookDeliveryFailure.BLOCKED_ADDRESS;
            }
            if (cause instanceof UnknownHostException) {
                return WebhookDeliveryFailure.UNRESOLVED_HOST;
            }
            if (cause instanceof SSLException) {
                return WebhookDeliveryFailure.TLS;
            }
            if (cause instanceof TimeoutException || cause instanceof java.net.SocketTimeoutException
                    || cause instanceof io.netty.channel.ConnectTimeoutException) {
                return WebhookDeliveryFailure.TIMEOUT;
            }
        }
        return WebhookDeliveryFailure.CONNECTION;
    }

    private static final class BlockedAddressException extends RuntimeException {
    }

    /** どの名前を聞かれても、検査済みの IP だけを答える名前解決。1回の送信ごとに作って閉じる。 */
    private static final class CheckedAddresses extends AddressResolverGroup<InetSocketAddress> {

        private final List<InetAddress> addresses;

        private CheckedAddresses(List<InetAddress> addresses) {
            this.addresses = addresses;
        }

        @Override
        protected AddressResolver<InetSocketAddress> newResolver(EventExecutor executor) {
            return new InetNameResolver(executor) {
                @Override
                protected void doResolve(String inetHost, Promise<InetAddress> promise) {
                    promise.setSuccess(addresses.get(0));
                }

                @Override
                protected void doResolveAll(String inetHost, Promise<List<InetAddress>> promise) {
                    promise.setSuccess(addresses);
                }
            }.asAddressResolver();
        }
    }
}
