package com.mannschaft.app.auth.service;

import com.mannschaft.app.auth.MfaEmailOtpPurpose;
import com.mannschaft.app.auth.dto.WebAuthnReauthenticateCompleteRequest;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.common.BusinessException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.*;

/** 支払承認はDB確定後にだけ発行し、メール変更・消費済み状態を通さない。 */
@ExtendWith(MockitoExtension.class)
class PaymentApprovalServiceTest {
    private static final Instant EMAIL_CONFIRMED_AT = Instant.parse("2026-12-15T01:00:00Z");

    @Mock private PaymentApprovalStore store;
    @Mock private AuthWebAuthnService passkey;
    @Mock private MfaEmailOtpService emailOtp;
    @Mock private UserRepository users;
    @InjectMocks private PaymentApprovalService service;
    private UUID id;
    private PaymentApprovalStore.Binding binding;

    @BeforeEach
    void prepare() {
        id = UUID.randomUUID();
        binding = new PaymentApprovalStore.Binding("1", "session", "BUY", "10", "20", 1000,
                "JPY", "100:price_test", "STRIPE_CHECKOUT");
    }

    @AfterEach
    void cleanupSynchronization() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    void パスキー検証後もDBコミット前は承認を発行しない() {
        given(store.isPending(id.toString(), binding)).willReturn(true);
        given(store.verify(id.toString(), binding)).willReturn(true);
        var request = new WebAuthnReauthenticateCompleteRequest("id", "a", "c", "s", 0);
        TransactionSynchronizationManager.initSynchronization();
        service.completePasskey(id, binding, request);
        verify(passkey).completePaymentApproval(1L, "session", id, request);
        verify(store, never()).verify(anyString(), any());
        TransactionSynchronizationManager.getSynchronizations().forEach(s -> s.afterCommit());
        verify(store).verify(id.toString(), binding);
    }

    @Test
    void 検証済みまたは消費済みの取引を再認証で復活させない() {
        given(store.isPending(id.toString(), binding)).willReturn(false);
        assertThatThrownBy(() -> service.beginPasskey(id, binding)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> service.sendEmail(id, binding)).isInstanceOf(BusinessException.class);
        verifyNoInteractions(passkey, emailOtp, users);
    }

    @Test
    void 有効なアカウントでも登録メールの確認証拠がなければコードを送信も照合もしない() {
        given(store.isPending(id.toString(), binding)).willReturn(true);
        given(users.findByIdForUpdate(1L)).willReturn(Optional.of(UserEntity.builder().email("buyer@example.com")
                .status(UserEntity.UserStatus.ACTIVE).build()));

        assertThatThrownBy(() -> service.sendEmail(id, binding)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> service.verifyEmail(id, binding, "123456")).isInstanceOf(BusinessException.class);
        verifyNoInteractions(emailOtp);
        verify(store, never()).verify(anyString(), any());
    }

    @Test
    void 確認済みの記録があっても内部メールにはコードを送らない() {
        given(store.isPending(id.toString(), binding)).willReturn(true);
        given(users.findByIdForUpdate(1L)).willReturn(Optional.of(UserEntity.builder()
                .email("buyer@proxy.mannschaft.internal").emailVerifiedAt(EMAIL_CONFIRMED_AT)
                .status(UserEntity.UserStatus.ACTIVE).build()));

        assertThatThrownBy(() -> service.sendEmail(id, binding)).isInstanceOf(BusinessException.class);
        verifyNoInteractions(emailOtp);
    }

    @Test
    void 登録メール変更後に古い送信のコードを利用できない() {
        given(store.isPending(id.toString(), binding)).willReturn(true);
        var user = UserEntity.builder().email("old@example.com").emailVerifiedAt(EMAIL_CONFIRMED_AT)
                .status(UserEntity.UserStatus.ACTIVE).build();
        given(users.findByIdForUpdate(1L)).willReturn(Optional.of(user));
        service.sendEmail(id, binding);
        var subject = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(emailOtp).send(eq(MfaEmailOtpPurpose.PAYMENT_APPROVAL), subject.capture(), eq(1L), isNull());
        given(emailOtp.verifyAndConsume(eq(MfaEmailOtpPurpose.PAYMENT_APPROVAL), anyString(), eq("123456")))
                .willAnswer(inv -> subject.getValue().equals(inv.getArgument(1)));
        user.updateEmail("new@example.com");
        assertThat(user.getEmailVerifiedAt()).isNull();
        user.markEmailVerified(EMAIL_CONFIRMED_AT.plusSeconds(1));
        user.updateEmail("old@example.com");
        user.markEmailVerified(EMAIL_CONFIRMED_AT.plusSeconds(2));
        assertThatThrownBy(() -> service.verifyEmail(id, binding, "123456")).isInstanceOf(BusinessException.class);
        verify(store, never()).verify(anyString(), any());
        assertThat(subject.getValue()).contains(id.toString()).doesNotContain("old@example.com");
    }

    @Test
    void メール照合成功でも並行消費や期限切れなら承認を発行しない() {
        given(store.isPending(id.toString(), binding)).willReturn(true);
        given(users.findByIdForUpdate(1L)).willReturn(Optional.of(UserEntity.builder().email("buyer@example.com")
                .emailVerifiedAt(EMAIL_CONFIRMED_AT).status(UserEntity.UserStatus.ACTIVE).build()));
        given(emailOtp.verifyAndConsume(eq(MfaEmailOtpPurpose.PAYMENT_APPROVAL), anyString(), eq("123456")))
                .willReturn(true);
        given(store.verify(id.toString(), binding)).willReturn(false);
        assertThatThrownBy(() -> service.verifyEmail(id, binding, "123456")).isInstanceOf(BusinessException.class);
    }

    @Test
    void 不一致の承認や旧クライアントの取引なし要求を拒否する() {
        assertThatThrownBy(() -> service.consume(null, binding)).isInstanceOf(BusinessException.class);
        given(store.consume(id.toString(), binding)).willReturn(false);
        assertThatThrownBy(() -> service.consume(id, binding)).isInstanceOf(BusinessException.class);
    }
}
