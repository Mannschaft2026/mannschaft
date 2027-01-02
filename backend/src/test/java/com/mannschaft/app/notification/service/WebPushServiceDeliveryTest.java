package com.mannschaft.app.notification.service;

import com.mannschaft.app.notification.config.VapidConfig;
import com.mannschaft.app.notification.entity.PushSubscriptionEntity;
import com.mannschaft.app.notification.repository.PushSubscriptionRepository;
import com.sun.net.httpserver.HttpServer;
import nl.martijndwars.webpush.Notification;
import nl.martijndwars.webpush.PushAsyncService;
import nl.martijndwars.webpush.Subscription;
import org.asynchttpclient.Response;
import org.jose4j.jws.JsonWebSignature;
import org.jose4j.jwt.JwtClaims;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import javax.crypto.Cipher;
import javax.crypto.KeyAgreement;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.interfaces.ECPrivateKey;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECPoint;
import java.security.spec.ECPublicKeySpec;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * {@link WebPushService} の送信経路を、実際の web-push（PushService）・jose4j・HTTP クライアントで通す試験（CMP-261225-2113）。
 *
 * <p>web-push 5.1.1 の推移依存（jose4j・async-http-client）を constraints で上げたため、
 * VAPID 鍵で通知を暗号化（RFC 8291 aes128gcm）・署名（RFC 8292 VAPID の ES256 JWT）して HTTP 要求を組み立てるところまでを、
 * 外部へ出さずローカルの HTTP サーバーで受けて確かめる。{@link WebPushServiceTest} は doSend を差し替えて分岐だけを見るので、
 * 暗号・署名・HTTP の実処理はこの試験だけが通る。</p>
 *
 * <p>受け側の検証は web-push の実装に頼らず、JDK の暗号 API で RFC 8291 の復号と JWT の署名検証を独立に行う。</p>
 */
@DisplayName("WebPushService の送信経路（実暗号・実署名・ローカル HTTP）")
class WebPushServiceDeliveryTest {

    private static final Base64.Encoder B64URL = Base64.getUrlEncoder().withoutPadding();

    /** 受け側で記録した要求。 */
    private record Received(String method, String path, Map<String, List<String>> headers, byte[] body) {
        String header(String name) {
            return headers.entrySet().stream()
                    .filter(e -> e.getKey().equalsIgnoreCase(name))
                    .map(e -> e.getValue().get(0))
                    .findFirst().orElse(null);
        }
    }

    private HttpServer server;
    private final List<Received> received = new CopyOnWriteArrayList<>();
    private volatile int responseStatus = 201;

    private KeyPair vapidKeyPair;
    private String vapidPublicKey;
    private String vapidPrivateKey;
    private KeyPair userAgentKeyPair;
    private byte[] authSecret;

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/push/", exchange -> {
            byte[] body = exchange.getRequestBody().readAllBytes();
            received.add(new Received(exchange.getRequestMethod(), exchange.getRequestURI().getPath(),
                    Map.copyOf(exchange.getRequestHeaders()), body));
            exchange.sendResponseHeaders(responseStatus, -1);
            exchange.close();
        });
        server.start();

        // VAPID 鍵（P-256）。web-push の形式（公開鍵＝非圧縮点 65 バイト、秘密鍵＝d の 32 バイト、どちらも base64url）に直す。
        vapidKeyPair = generateP256();
        vapidPublicKey = B64URL.encodeToString(uncompressedPoint((ECPublicKey) vapidKeyPair.getPublic()));
        vapidPrivateKey = B64URL.encodeToString(unsigned32(((ECPrivateKey) vapidKeyPair.getPrivate()).getS()));

        // ブラウザ側の購読鍵（p256dh）と認証秘密（auth、16 バイト）。
        userAgentKeyPair = generateP256();
        authSecret = new byte[16];
        new SecureRandom().nextBytes(authSecret);
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    private String endpoint() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/push/subscription-abc";
    }

    private PushSubscriptionEntity subscription() {
        return PushSubscriptionEntity.builder()
                .userId(1L)
                .endpoint(endpoint())
                .p256dhKey(B64URL.encodeToString(uncompressedPoint((ECPublicKey) userAgentKeyPair.getPublic())))
                .authKey(B64URL.encodeToString(authSecret))
                .build();
    }

    private WebPushService initializedService(PushSubscriptionRepository repository) {
        VapidConfig config = new VapidConfig();
        config.setPublicKey(vapidPublicKey);
        config.setPrivateKey(vapidPrivateKey);
        WebPushService service = new WebPushService(config, repository);
        service.init();
        return service;
    }

    @Test
    @DisplayName("VAPID 鍵を設定すると init で PushService が作られる（鍵の読み込みに失敗して Web Push が無効にならない）")
    void init_withVapidKeys_createsPushService() {
        WebPushService service = initializedService(mock(PushSubscriptionRepository.class));

        assertThat(ReflectionTestUtils.getField(service, "pushService"))
                .as("VAPID 鍵の読み込みに失敗すると pushService が null のまま、送信が黙って止まる")
                .isNotNull();
    }

    @Test
    @DisplayName("201: 暗号化した本文と VAPID 署名付きの要求がプッシュサービスに届き、購読は消さない")
    void send_201_deliversEncryptedAndSignedRequest() throws Exception {
        PushSubscriptionRepository repository = mock(PushSubscriptionRepository.class);
        WebPushService service = initializedService(repository);
        String payload = "{\"title\":\"お知らせ\",\"body\":\"新しい通知があります\"}";

        service.sendPushNotification(subscription(), payload);

        assertThat(received).hasSize(1);
        Received request = received.get(0);
        assertThat(request.method()).isEqualTo("POST");
        assertThat(request.path()).isEqualTo("/push/subscription-abc");
        assertThat(request.header("Content-Encoding")).isEqualTo("aes128gcm");
        assertThat(request.header("TTL")).isNotBlank();

        // VAPID（RFC 8292）: Authorization: vapid t=<JWT>, k=<VAPID 公開鍵>
        String authorization = request.header("Authorization");
        assertThat(authorization).startsWith("vapid t=").contains(", k=" + vapidPublicKey);
        String jwt = authorization.substring("vapid t=".length(), authorization.indexOf(", k="));
        JsonWebSignature jws = new JsonWebSignature();
        jws.setCompactSerialization(jwt);
        jws.setKey(vapidKeyPair.getPublic());
        assertThat(jws.getAlgorithmHeaderValue()).isEqualTo("ES256");
        assertThat(jws.verifySignature()).as("VAPID の JWT が VAPID 公開鍵で検証できる").isTrue();
        JwtClaims claims = JwtClaims.parse(jws.getPayload());
        // web-push 5.1.1 は aud を「スキーム://ホスト」で作る（ポートを含めない。実際のプッシュサービスは 443 なので差は出ない）。
        assertThat(claims.getAudience()).containsExactly("http://127.0.0.1");
        assertThat(claims.getExpirationTime().getValueInMillis()).isGreaterThan(System.currentTimeMillis());

        // 本文（RFC 8291 aes128gcm）をブラウザ側の鍵で復号すると元のペイロードに戻る。
        assertThat(new String(decryptAes128gcm(request.body()), StandardCharsets.UTF_8)).isEqualTo(payload);

        verify(repository, never()).deleteByEndpoint(anyString());
    }

    @Test
    @DisplayName("410: プッシュサービスが購読失効を返すと、その購読を消す")
    void send_410_deletesSubscription() {
        responseStatus = 410;
        PushSubscriptionRepository repository = mock(PushSubscriptionRepository.class);
        WebPushService service = initializedService(repository);

        service.sendPushNotification(subscription(), "{\"title\":\"t\"}");

        assertThat(received).hasSize(1);
        verify(repository).deleteByEndpoint(endpoint());
    }

    @Test
    @DisplayName("上書きした async-http-client でも web-push の PushAsyncService が要求を組み立てて送れる（ライブラリ互換の確認）")
    void pushAsyncService_worksWithOverriddenAsyncHttpClient() throws Exception {
        // アプリは PushService（Apache HttpAsyncClient）を使い、PushAsyncService は使わない。
        // async-http-client を web-push の想定（2.10.x）より新しい 2.x に上げたので、それを使う側の互換だけを確かめる。
        initializedService(mock(PushSubscriptionRepository.class)); // BouncyCastle の登録を WebPushService に任せる
        PushAsyncService asyncService = new PushAsyncService(vapidPublicKey, vapidPrivateKey);
        PushSubscriptionEntity entity = subscription();
        Notification notification = new Notification(
                new Subscription(entity.getEndpoint(), new Subscription.Keys(entity.getP256dhKey(), entity.getAuthKey())),
                "{\"title\":\"async\"}");

        Response response = asyncService.send(notification).get(10, TimeUnit.SECONDS);

        assertThat(response.getStatusCode()).isEqualTo(201);
        assertThat(received).hasSize(1);
        assertThat(received.get(0).header("Authorization")).startsWith("vapid t=");
        assertThat(new String(decryptAes128gcm(received.get(0).body()), StandardCharsets.UTF_8))
                .isEqualTo("{\"title\":\"async\"}");
    }

    // ---------------------------------------------------------------------
    // RFC 8291（Message Encryption for Web Push）の受け側。JDK の暗号 API だけで復号する。
    // ---------------------------------------------------------------------

    private byte[] decryptAes128gcm(byte[] body) throws Exception {
        ByteBuffer buf = ByteBuffer.wrap(body);
        byte[] salt = new byte[16];
        buf.get(salt);
        int recordSize = buf.getInt();
        int keyIdLength = buf.get() & 0xff;
        byte[] serverPublic = new byte[keyIdLength];
        buf.get(serverPublic);
        byte[] ciphertext = new byte[buf.remaining()];
        buf.get(ciphertext);
        assertThat(keyIdLength).as("keyid は送信側の一時公開鍵（非圧縮点 65 バイト）").isEqualTo(65);
        assertThat(ciphertext.length).isLessThanOrEqualTo(recordSize);

        ECPublicKey uaPublic = (ECPublicKey) userAgentKeyPair.getPublic();
        KeyAgreement agreement = KeyAgreement.getInstance("ECDH");
        agreement.init(userAgentKeyPair.getPrivate());
        agreement.doPhase(toPublicKey(serverPublic, uaPublic), true);
        byte[] ecdhSecret = agreement.generateSecret();

        byte[] prkKey = hmac(authSecret, ecdhSecret);
        byte[] keyInfo = concat("WebPush: info\0".getBytes(StandardCharsets.US_ASCII), uncompressedPoint(uaPublic), serverPublic);
        byte[] ikm = hmac(prkKey, concat(keyInfo, new byte[]{1}));
        byte[] prk = hmac(salt, ikm);
        byte[] cek = Arrays.copyOf(hmac(prk, concat("Content-Encoding: aes128gcm\0".getBytes(StandardCharsets.US_ASCII), new byte[]{1})), 16);
        byte[] nonce = Arrays.copyOf(hmac(prk, concat("Content-Encoding: nonce\0".getBytes(StandardCharsets.US_ASCII), new byte[]{1})), 12);

        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(cek, "AES"), new GCMParameterSpec(128, nonce));
        byte[] padded = cipher.doFinal(ciphertext);

        // 最後のレコードは「本文 + 0x02 + 0 埋め」。末尾の 0 を落とし、区切りの 0x02 を外す。
        int end = padded.length - 1;
        while (end >= 0 && padded[end] == 0) {
            end--;
        }
        assertThat(padded[end]).as("最後のレコードの区切り（0x02）").isEqualTo((byte) 2);
        return Arrays.copyOf(padded, end);
    }

    private static KeyPair generateP256() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"));
        return generator.generateKeyPair();
    }

    private static PublicKey toPublicKey(byte[] uncompressed, ECPublicKey sameCurve) throws Exception {
        assertThat(uncompressed[0]).isEqualTo((byte) 4);
        BigInteger x = new BigInteger(1, Arrays.copyOfRange(uncompressed, 1, 33));
        BigInteger y = new BigInteger(1, Arrays.copyOfRange(uncompressed, 33, 65));
        return KeyFactory.getInstance("EC").generatePublic(new ECPublicKeySpec(new ECPoint(x, y), sameCurve.getParams()));
    }

    private static byte[] uncompressedPoint(ECPublicKey key) {
        return concat(new byte[]{4}, unsigned32(key.getW().getAffineX()), unsigned32(key.getW().getAffineY()));
    }

    /** BigInteger を符号なしの 32 バイト（左を 0 で詰める）に直す。 */
    private static byte[] unsigned32(BigInteger value) {
        byte[] raw = value.toByteArray();
        byte[] out = new byte[32];
        int copy = Math.min(raw.length, 32);
        System.arraycopy(raw, raw.length - copy, out, 32 - copy, copy);
        return out;
    }

    private static byte[] hmac(byte[] key, byte[] data) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        return mac.doFinal(data);
    }

    private static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] part : parts) {
            out.writeBytes(part);
        }
        return out.toByteArray();
    }
}
