package com.mannschaft.app.auth.service;

import com.mannschaft.app.auth.ReauthPurpose;
import com.mannschaft.app.auth.PasskeyManageReauthMethod;
import com.mannschaft.app.auth.dto.WebAuthnReauthenticateCompleteRequest;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.entity.WebAuthnCredentialEntity;
import com.mannschaft.app.auth.event.ReauthenticationSucceededEvent;
import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.auth.repository.WebAuthnCredentialRepository;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.DomainEventPublisher;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.*;

/** 実署名で支払取引の束縛と F18 との分離を確認する。外部サービスには接続しない。 */
@ExtendWith(MockitoExtension.class)
class PaymentApprovalPasskeyTest {
    private static final Long USER_ID = 1L;
    private static final String SESSION = "payment-session";
    private static final String ORIGIN = "https://mannschaft.app";
    private static final String RP_ID = "mannschaft.app";

    @Mock private WebAuthnCredentialRepository credentials;
    @Mock private UserRepository users;
    @Mock private AuthService authService;
    @Mock private RoleClaimResolver roleClaimResolver;
    @Spy private Clock clock = Clock.fixed(Instant.parse("2026-12-15T05:00:00Z"), ZoneOffset.UTC);
    @Mock private StringRedisTemplate redis;
    @Mock private DomainEventPublisher events;
    @Mock private ValueOperations<String, String> values;
    @InjectMocks private AuthWebAuthnService service;

    private final Map<String, String> stored = new ConcurrentHashMap<>();
    private PasskeyAssertionFixture authenticator;
    private WebAuthnCredentialEntity credential;
    private UUID transactionId;

    @BeforeEach
    void prepare() throws Exception {
        ReflectionTestUtils.setField(service, "rpId", RP_ID);
        ReflectionTestUtils.setField(service, "rpOrigin", ORIGIN);
        authenticator = new PasskeyAssertionFixture();
        credential = WebAuthnCredentialEntity.builder().id(10L).userId(USER_ID)
                .credentialId(authenticator.credentialId()).publicKey(authenticator.publicKey())
                .signCount(0L).build();
        transactionId = UUID.randomUUID();
    }

    private String begin() {
        return begin(ReauthPurpose.PAYMENT_APPROVAL);
    }

    private String begin(ReauthPurpose purpose) {
        var user = UserEntity.builder().email("buyer@example.com").status(UserEntity.UserStatus.ACTIVE).build();
        ReflectionTestUtils.setField(user, "id", USER_ID);
        given(users.findById(USER_ID)).willReturn(Optional.of(user));
        given(credentials.findByUserId(USER_ID)).willReturn(List.of(credential));
        given(redis.opsForValue()).willReturn(values);
        doAnswer(inv -> {
            stored.put(inv.getArgument(0), inv.getArgument(1));
            return null;
        }).when(values).set(anyString(), anyString(), anyLong(), any());
        return purpose == ReauthPurpose.PAYMENT_APPROVAL
                ? service.beginPaymentApproval(USER_ID, SESSION, transactionId).getData().getChallenge()
                : service.beginReauthenticate(USER_ID, SESSION, purpose).getData().getChallenge();
    }

    private void prepareComplete() {
        given(credentials.findByCredentialId(authenticator.credentialId())).willReturn(Optional.of(credential));
        given(values.getAndDelete(anyString())).willAnswer(inv -> stored.remove(inv.getArgument(0)));
    }

    private WebAuthnReauthenticateCompleteRequest assertion(String challenge, String origin, String rpId,
                                                            int flags, long count) throws Exception {
        var assertion = authenticator.assertion(challenge, origin, rpId, flags, count, 999L);
        return new WebAuthnReauthenticateCompleteRequest(assertion.getCredentialId(),
                assertion.getAuthenticatorData(), assertion.getClientDataJson(), assertion.getSignature(),
                assertion.getSignCount());
    }

    @Test
    void 正常な本人署名は一度だけ検証しF18フラグやトークンを発行しない() throws Exception {
        String challenge = begin();
        prepareComplete();
        var request = assertion(challenge, ORIGIN, RP_ID, 5, 1);
        service.completePaymentApproval(USER_ID, SESSION, transactionId, request);

        assertThat(credential.getSignCount()).isEqualTo(1L);
        assertThat(credential.getLastUsedAt()).isNotNull();
        assertThat(stored).isEmpty();
        verifyNoInteractions(authService);
        var audit = org.mockito.ArgumentCaptor.forClass(ReauthenticationSucceededEvent.class);
        verify(events).publish(audit.capture());
        assertThat(audit.getValue().getPurpose()).isEqualTo(ReauthPurpose.PAYMENT_APPROVAL);
        assertThat(audit.getValue().getMethod()).isEqualTo(PasskeyManageReauthMethod.PASSKEY);
        assertThatThrownBy(() -> service.completePaymentApproval(USER_ID, SESSION, transactionId, request))
                .isInstanceOf(BusinessException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"session", "transaction", "f18"})
    void 別スコープではchallengeを使えず元の取引だけで成功する(String scope) throws Exception {
        var request = assertion(begin(), ORIGIN, RP_ID, 5, 1);
        prepareComplete();
        assertThatThrownBy(() -> {
            if (scope.equals("f18")) service.completeReauthenticate(USER_ID, SESSION, request);
            else service.completePaymentApproval(USER_ID, scope.equals("session") ? "other-session" : SESSION,
                    scope.equals("transaction") ? UUID.randomUUID() : transactionId, request);
        }).isInstanceOf(BusinessException.class);
        assertUnverified(0L);
        service.completePaymentApproval(USER_ID, SESSION, transactionId, request);
        assertThat(stored).isEmpty();
    }

    @Test
    void 他人のcredentialではchallengeを消費しない() throws Exception {
        var request = assertion(begin(), ORIGIN, RP_ID, 5, 1);
        given(credentials.findByCredentialId(authenticator.credentialId())).willReturn(Optional.of(credential));
        assertThatThrownBy(() -> service.completePaymentApproval(2L, SESSION, transactionId, request))
                .isInstanceOf(BusinessException.class);
        verify(values, never()).getAndDelete(anyString());
        assertUnverified(0L);
    }

    @ParameterizedTest
    @ValueSource(strings = {"up", "uv", "origin", "rp", "challenge", "counter"})
    void 不正な署名コンテキストとcounterを拒否する(String invalid) throws Exception {
        String challenge = begin();
        prepareComplete();
        if (invalid.equals("counter")) credential = credential.toBuilder().signCount(5L).build();
        given(credentials.findByCredentialId(authenticator.credentialId())).willReturn(Optional.of(credential));
        var request = assertion(invalid.equals("challenge") ? "b3RoZXItY2hhbGxlbmdl" : challenge,
                invalid.equals("origin") ? "https://other.example" : ORIGIN,
                invalid.equals("rp") ? "other.example" : RP_ID, invalid.equals("uv") ? 1 : invalid.equals("up") ? 4 : 5, 1);
        assertThatThrownBy(() -> service.completePaymentApproval(USER_ID, SESSION, transactionId, request))
                .isInstanceOf(BusinessException.class);
        assertUnverified(invalid.equals("counter") ? 5L : 0L);
        assertThat(stored).isEmpty();
    }

    @ParameterizedTest
    @EnumSource(value = ReauthPurpose.class, names = "PAYMENT_APPROVAL", mode = EnumSource.Mode.EXCLUDE)
    void 用途別の本人確認フラグは支払取引には使えない(ReauthPurpose purpose) throws Exception {
        var request = assertion(begin(purpose), ORIGIN, RP_ID, 5, 1);
        prepareComplete();
        assertThatThrownBy(() -> service.completePaymentApproval(USER_ID, SESSION, transactionId, request))
                .isInstanceOf(BusinessException.class);
        if (purpose == ReauthPurpose.SUPPORT_ACCESS_GRANT) {
            // F10.9 サポート閲覧用のチャレンジは再認証済みフラグを立てない専用経路でだけ消費できる
            service.verifyReauthenticationAssertionOnly(USER_ID, SESSION, request);
            assertThat(stored).isEmpty();
            return;
        }
        assertThat(service.completeReauthenticate(USER_ID, SESSION, request).getData().getVerifiedUntil()).isNotNull();
        assertThat(stored).containsOnlyKeys(
                "mannschaft:auth:webauthn_reauth_verified:" + purpose.name() + ":" + USER_ID + ":" + SESSION);
    }

    @Test
    void 保存された用途が違えば有効な署名でも拒否する() throws Exception {
        String challenge = begin();
        stored.replaceAll((key, value) -> "POINTCARD_PRESENT:" + challenge);
        prepareComplete();
        var request = assertion(challenge, ORIGIN, RP_ID, 5, 1);
        assertThatThrownBy(() -> service.completePaymentApproval(USER_ID, SESSION, transactionId, request))
                .isInstanceOf(BusinessException.class);
        assertUnverified(0L);
    }

    private void assertUnverified(long expectedSignCount) {
        assertThat(credential.getSignCount()).isEqualTo(expectedSignCount);
        assertThat(credential.getLastUsedAt()).isNull();
        verify(events, never()).publish(any(ReauthenticationSucceededEvent.class));
    }

    @Test
    void challengeは本人セッションと取引に束縛し5分だけ保持する() {
        begin();
        verify(values).set(eq("mannschaft:auth:webauthn_reauth_challenge:PAYMENT_APPROVAL:"
                + USER_ID + ":" + SESSION + ":" + transactionId), startsWith("PAYMENT_APPROVAL:"),
                eq(5L), eq(java.util.concurrent.TimeUnit.MINUTES));
    }

    @Test
    void F18入口は支払用途を受け付けない() {
        assertThatThrownBy(() -> service.beginReauthenticate(USER_ID, SESSION, ReauthPurpose.PAYMENT_APPROVAL))
                .isInstanceOf(BusinessException.class);
        verifyNoInteractions(redis, credentials);
    }

    @Test
    void 取引やセッションが欠落したら保存前に拒否する() {
        assertThatThrownBy(() -> service.beginPaymentApproval(USER_ID, SESSION, null))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> service.beginPaymentApproval(USER_ID, " ", transactionId))
                .isInstanceOf(BusinessException.class);
        verifyNoInteractions(redis, credentials);
    }
}
