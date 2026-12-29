package com.mannschaft.app.auth.service;

import com.mannschaft.app.auth.ReauthPurpose;
import com.mannschaft.app.auth.dto.WebAuthnReauthenticateCompleteRequest;
import com.mannschaft.app.auth.entity.WebAuthnCredentialEntity;
import com.mannschaft.app.auth.repository.RefreshTokenRepository;
import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.auth.repository.WebAuthnCredentialRepository;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.DomainEventPublisher;
import com.webauthn4j.converter.util.ObjectConverter;
import com.webauthn4j.data.attestation.authenticator.EC2COSEKey;
import com.webauthn4j.data.attestation.statement.COSEAlgorithmIdentifier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.lenient;

/**
 * F10.9 サポート閲覧の許可用パスキー再認証（{@link AuthWebAuthnService#verifyReauthenticationAssertionOnly}）の
 * チャレンジ消費・用途拒否・境界値。
 *
 * <p>Valkey を Map ベースの fake で置き換え、getAndDelete が実際に値を消すこと（使い捨て）を確かめる。
 * 署名は実際の ECDSA で組み立て、WebAuthn4J の検証を通す（モックで署名検証を飛ばさない）。</p>
 *
 * <p>用途違いの提出で拒否したときもチャレンジは消費する（fail-closed。再発行を強いる）。成功には決して使えないことを
 * 「拒否後は正規経路でも AUTH_027」として固定する。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("サポート閲覧の許可用パスキー再認証: チャレンジの使い捨て・用途拒否の網羅・境界値")
class AuthWebAuthnSupportAccessReauthConsumptionTest {

    private static final String RP_ID = "mannschaft.app";
    private static final String ORIGIN = "https://mannschaft.app";
    private static final Long USER_ID = 1L;
    private static final String SESSION = "session-hash";
    private static final String CHALLENGE_KEY = "mannschaft:auth:webauthn_reauth_challenge:" + USER_ID + ":" + SESSION;
    private static final String VERIFIED_KEY_PREFIX = "mannschaft:auth:webauthn_reauth_verified:";
    private static final byte FLAGS_UP_UV = 0x01 | 0x04;

    @Mock private WebAuthnCredentialRepository webAuthnCredentialRepository;
    @Mock private UserRepository userRepository;
    @Mock private RefreshTokenRepository refreshTokenRepository;
    @Mock private AuthTokenService authTokenService;
    @Mock private StringRedisTemplate redisTemplate;
    @Mock private ValueOperations<String, String> valueOperations;
    @Mock private DomainEventPublisher eventPublisher;
    @Mock private RoleClaimResolver roleClaimResolver;
    @Mock private StatusClaimResolver statusClaimResolver;
    @Mock private AuthService authService;
    @Mock private Clock clock;

    @InjectMocks private AuthWebAuthnService authWebAuthnService;

    /** Valkey の fake。getAndDelete は値を返して消し、get は消さない。 */
    private final Map<String, String> store = new HashMap<>();

    private KeyPair keyPair;
    private byte[] credentialIdBytes;
    private byte[] challenge;

    @BeforeEach
    void setUp() throws Exception {
        ReflectionTestUtils.setField(authWebAuthnService, "rpId", RP_ID);
        ReflectionTestUtils.setField(authWebAuthnService, "rpOrigin", ORIGIN);
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"));
        keyPair = generator.generateKeyPair();
        credentialIdBytes = "credential-id-0001".getBytes(StandardCharsets.UTF_8);
        challenge = "support-access-reauth-challenge".getBytes(StandardCharsets.UTF_8);

        lenient().when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        lenient().when(valueOperations.getAndDelete(anyString()))
                .thenAnswer(inv -> store.remove(inv.<String>getArgument(0)));
        lenient().when(valueOperations.get(anyString()))
                .thenAnswer(inv -> store.get(inv.<String>getArgument(0)));
        lenient().doAnswer(inv -> {
            store.put(inv.getArgument(0), inv.getArgument(1));
            return null;
        }).when(valueOperations).set(anyString(), anyString(), anyLong(), any(TimeUnit.class));
        lenient().when(clock.instant()).thenReturn(Instant.parse("2026-12-15T03:00:00Z"));
        lenient().when(clock.getZone()).thenReturn(ZoneOffset.UTC);
    }

    private static String b64(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private void storeChallenge(ReauthPurpose purpose) {
        store.put(CHALLENGE_KEY, purpose.name() + ":" + b64(challenge));
    }

    private WebAuthnCredentialEntity storedCredential(long signCount) {
        EC2COSEKey coseKey = EC2COSEKey.create((ECPublicKey) keyPair.getPublic(), COSEAlgorithmIdentifier.ES256);
        byte[] cbor = new ObjectConverter().getCborConverter().writeValueAsBytes(coseKey);
        WebAuthnCredentialEntity credential = WebAuthnCredentialEntity.builder()
                .id(10L).userId(USER_ID).credentialId(b64(credentialIdBytes))
                .publicKey(b64(cbor)).signCount(signCount).deviceName("phone").build();
        lenient().when(webAuthnCredentialRepository.findByCredentialId(b64(credentialIdBytes)))
                .thenReturn(Optional.of(credential));
        return credential;
    }

    /** 実署名つき（UV・UP あり）のアサーション。 */
    private WebAuthnReauthenticateCompleteRequest assertion(int counter) throws Exception {
        byte[] rpIdHash = MessageDigest.getInstance("SHA-256").digest(RP_ID.getBytes(StandardCharsets.UTF_8));
        byte[] authenticatorData = ByteBuffer.allocate(37).put(rpIdHash).put(FLAGS_UP_UV).putInt(counter).array();
        byte[] clientDataJson = ("{\"type\":\"webauthn.get\",\"challenge\":\"" + b64(challenge)
                + "\",\"origin\":\"" + ORIGIN + "\",\"crossOrigin\":false}").getBytes(StandardCharsets.UTF_8);
        byte[] clientDataHash = MessageDigest.getInstance("SHA-256").digest(clientDataJson);
        Signature signer = Signature.getInstance("SHA256withECDSA");
        signer.initSign(keyPair.getPrivate());
        signer.update(ByteBuffer.allocate(authenticatorData.length + clientDataHash.length)
                .put(authenticatorData).put(clientDataHash).array());
        return new WebAuthnReauthenticateCompleteRequest(b64(credentialIdBytes), b64(authenticatorData),
                b64(clientDataJson), b64(signer.sign()), 0L);
    }

    private static String codeOf(Throwable t) {
        assertThat(t).isInstanceOf(BusinessException.class);
        return ((BusinessException) t).getErrorCode().getCode();
    }

    private boolean anyReauthVerifiedFlag() {
        return store.keySet().stream().anyMatch(k -> k.startsWith(VERIFIED_KEY_PREFIX));
    }

    @Test
    @DisplayName("使い捨て: 同じセッション・同じチャレンジ・正しい署名の2回目は AUTH_027（1回目で消費済み）")
    void 同一セッションでの再提出は拒否() throws Exception {
        WebAuthnCredentialEntity credential = storedCredential(0L);
        storeChallenge(ReauthPurpose.SUPPORT_ACCESS_GRANT);
        WebAuthnReauthenticateCompleteRequest req = assertion(0);

        authWebAuthnService.verifyReauthenticationAssertionOnly(USER_ID, SESSION, req);
        assertThat(store).doesNotContainKey(CHALLENGE_KEY);
        assertThat(credential.getLastUsedAt()).isNotNull();

        assertThatThrownBy(() -> authWebAuthnService.verifyReauthenticationAssertionOnly(USER_ID, SESSION, req))
                .satisfies(t -> assertThat(codeOf(t)).isEqualTo("AUTH_027"));
        assertThat(anyReauthVerifiedFlag()).isFalse();
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = ReauthPurpose.class, names = "SUPPORT_ACCESS_GRANT", mode = EnumSource.Mode.EXCLUDE)
    @DisplayName("用途拒否の網羅: サポート閲覧以外の用途のチャレンジは正しい署名でも AUTH_027。カウンタ・最終利用日時・再認証済みフラグは変わらない")
    void サポート閲覧以外の用途は拒否(ReauthPurpose purpose) throws Exception {
        WebAuthnCredentialEntity credential = storedCredential(5L);
        storeChallenge(purpose);

        assertThatThrownBy(() -> authWebAuthnService.verifyReauthenticationAssertionOnly(USER_ID, SESSION,
                assertion(6)))
                .satisfies(t -> assertThat(codeOf(t)).isEqualTo("AUTH_027"));
        assertThat(credential.getSignCount()).isEqualTo(5L);
        assertThat(credential.getLastUsedAt()).isNull();
        assertThat(anyReauthVerifiedFlag()).isFalse();
        // fail-closed: 用途違いの提出でもチャレンジは消費する（再発行を強いる）
        assertThat(store).doesNotContainKey(CHALLENGE_KEY);
    }

    @Test
    @DisplayName("fail-closed の固定: 用途違いで拒否された F18 提示モード用チャレンジは、正規経路（completeReauthenticate）でも AUTH_027")
    void 用途違いで拒否されたチャレンジは正規経路でも使えない() throws Exception {
        WebAuthnCredentialEntity credential = storedCredential(0L);
        storeChallenge(ReauthPurpose.POINTCARD_PRESENT);
        WebAuthnReauthenticateCompleteRequest req = assertion(0);

        assertThatThrownBy(() -> authWebAuthnService.verifyReauthenticationAssertionOnly(USER_ID, SESSION, req))
                .satisfies(t -> assertThat(codeOf(t)).isEqualTo("AUTH_027"));
        assertThatThrownBy(() -> authWebAuthnService.completeReauthenticate(USER_ID, SESSION, req))
                .satisfies(t -> assertThat(codeOf(t)).isEqualTo("AUTH_027"));
        assertThat(credential.getLastUsedAt()).isNull();
        assertThat(anyReauthVerifiedFlag()).isFalse();
    }

    @Test
    @DisplayName("fail-closed の固定: completeReauthenticate に渡して拒否されたサポート閲覧用チャレンジは、専用経路でも AUTH_027。フラグは立たない")
    void サポート閲覧用チャレンジを誤経路に出すと専用経路でも使えない() throws Exception {
        WebAuthnCredentialEntity credential = storedCredential(0L);
        storeChallenge(ReauthPurpose.SUPPORT_ACCESS_GRANT);
        WebAuthnReauthenticateCompleteRequest req = assertion(0);

        assertThatThrownBy(() -> authWebAuthnService.completeReauthenticate(USER_ID, SESSION, req))
                .satisfies(t -> assertThat(codeOf(t)).isEqualTo("AUTH_027"));
        assertThat(anyReauthVerifiedFlag()).isFalse();
        assertThatThrownBy(() -> authWebAuthnService.verifyReauthenticationAssertionOnly(USER_ID, SESSION, req))
                .satisfies(t -> assertThat(codeOf(t)).isEqualTo("AUTH_027"));
        assertThat(credential.getLastUsedAt()).isNull();
        assertThat(anyReauthVerifiedFlag()).isFalse();
    }

    @ParameterizedTest(name = "[{0}]")
    @NullAndEmptySource
    @ValueSource(strings = {" ", "\t"})
    @DisplayName("境界値: セッションが null・空文字・空白なら AUTH_087。チャレンジは消費しない")
    void セッション不明はAUTH_087(String sessionHash) throws Exception {
        WebAuthnCredentialEntity credential = storedCredential(0L);
        storeChallenge(ReauthPurpose.SUPPORT_ACCESS_GRANT);

        assertThatThrownBy(() -> authWebAuthnService.verifyReauthenticationAssertionOnly(USER_ID, sessionHash,
                assertion(0)))
                .satisfies(t -> assertThat(codeOf(t)).isEqualTo("AUTH_087"));
        assertThat(store).containsKey(CHALLENGE_KEY);
        assertThat(credential.getLastUsedAt()).isNull();
    }

    @Test
    @DisplayName("境界値: 保存チャレンジが無い（null）なら AUTH_027")
    void 保存チャレンジ無しはAUTH_027() throws Exception {
        WebAuthnCredentialEntity credential = storedCredential(0L);

        assertThatThrownBy(() -> authWebAuthnService.verifyReauthenticationAssertionOnly(USER_ID, SESSION,
                assertion(0)))
                .satisfies(t -> assertThat(codeOf(t)).isEqualTo("AUTH_027"));
        assertThat(credential.getLastUsedAt()).isNull();
    }

    @ParameterizedTest(name = "[{0}]")
    @ValueSource(strings = {"", "   "})
    @DisplayName("境界値: 保存値の「用途:」の後ろが空・空白なら AUTH_027（カウンタ・最終利用日時は変わらない）")
    void 用途の後ろが空や空白はAUTH_027(String tail) throws Exception {
        WebAuthnCredentialEntity credential = storedCredential(0L);
        store.put(CHALLENGE_KEY, ReauthPurpose.SUPPORT_ACCESS_GRANT.name() + ":" + tail);

        assertThatThrownBy(() -> authWebAuthnService.verifyReauthenticationAssertionOnly(USER_ID, SESSION,
                assertion(0)))
                .satisfies(t -> assertThat(codeOf(t)).isEqualTo("AUTH_027"));
        assertThat(credential.getSignCount()).isZero();
        assertThat(credential.getLastUsedAt()).isNull();
        assertThat(store).doesNotContainKey(CHALLENGE_KEY);
    }
}
