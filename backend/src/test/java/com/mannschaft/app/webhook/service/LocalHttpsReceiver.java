package com.mannschaft.app.webhook.service;

import com.mannschaft.app.webhook.util.HmacSignatureUtil;
import com.mannschaft.app.webhook.util.SsrfGuard;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.time.Clock;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 手元（127.0.0.1）に立てる HTTPS の受信サーバー。送信 Webhook を外部へ送らずに確かめる。
 */
final class LocalHttpsReceiver implements AutoCloseable {

    static final String HOST = "hook.example.test";

    final List<Received> received = new CopyOnWriteArrayList<>();
    volatile HttpHandler handler = exchange -> exchange.sendResponseHeaders(200, -1);

    private final HttpsServer server;
    private final ExecutorService pool = Executors.newCachedThreadPool();

    record Received(String method, String path, Headers headers, String body) {
    }

    /** 自己署名の証明書と、それだけを信頼する送信側の設定。 */
    record Tls(SSLContext server, SslContext client) {

        static Tls create(Path directory) throws Exception {
            Path store = directory.resolve("server.p12");
            Process keytool = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
                    "-genkeypair", "-alias", "server", "-keyalg", "EC", "-dname", "CN=" + HOST,
                    "-ext", "san=dns:" + HOST, "-validity", "3650", "-storetype", "PKCS12",
                    "-keystore", store.toString(), "-storepass", "changeit").inheritIO().start();
            assertThat(keytool.waitFor(60, TimeUnit.SECONDS)).isTrue();
            assertThat(keytool.exitValue()).isZero();

            KeyStore keyStore = KeyStore.getInstance("PKCS12");
            try (InputStream in = Files.newInputStream(store)) {
                keyStore.load(in, "changeit".toCharArray());
            }
            KeyManagerFactory keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            keys.init(keyStore, "changeit".toCharArray());
            SSLContext server = SSLContext.getInstance("TLS");
            server.init(keys.getKeyManagers(), null, null);
            return new Tls(server, SslContextBuilder.forClient()
                    .trustManager((X509Certificate) keyStore.getCertificate("server")).build());
        }
    }

    LocalHttpsReceiver(Tls tls) throws IOException {
        server = HttpsServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
        server.setHttpsConfigurator(new HttpsConfigurator(tls.server()));
        server.setExecutor(pool);
        server.createContext("/", exchange -> {
            received.add(new Received(exchange.getRequestMethod(), exchange.getRequestURI().toString(),
                    exchange.getRequestHeaders(),
                    new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
            try (HttpExchange closing = exchange) {
                handler.handle(closing);
            }
        });
        server.start();
    }

    @Override
    public void close() {
        server.stop(0);
        pool.shutdownNow();
    }

    int port() {
        return server.getAddress().getPort();
    }

    String url(String path) {
        return "https://" + HOST + ":" + port() + path;
    }

    /** この受信サーバーへ届く送信役。アドレスの検査は「本番の検査 − 127.0.0.1」。 */
    static WebhookHttpSender sender(Tls tls, Clock clock, WebhookHttpSender.HostResolver resolver) {
        return new WebhookHttpSender(new HmacSignatureUtil(), clock, resolver,
                address -> !address.isLoopbackAddress() && SsrfGuard.isBlocked(address), tls.client());
    }

    /** {@code X-Mannschaft-Signature} の期待値を、実装と別に計算する。 */
    static String signature(String secret, String timestamp, String body) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return "sha256=" + HexFormat.of()
                .formatHex(mac.doFinal((timestamp + "." + body).getBytes(StandardCharsets.UTF_8)));
    }
}
