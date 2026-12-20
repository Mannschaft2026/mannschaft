package com.mannschaft.app.auth.service;

import com.mannschaft.app.auth.AuthErrorCode;
import com.mannschaft.app.auth.MfaEmailOtpPurpose;
import com.mannschaft.app.auth.PaymentApprovalErrorCode;
import com.mannschaft.app.auth.dto.MfaEmailSendResponse;
import com.mannschaft.app.auth.dto.WebAuthnReauthenticateBeginResponse;
import com.mannschaft.app.auth.dto.WebAuthnReauthenticateCompleteRequest;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.UuidV7;
import com.mannschaft.app.common.token.SecretTokenVault;
import java.time.Instant;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** サーバー確定の購入情報に対するパスキー・登録メールOTPの共通本人確認。 */
@Service
@RequiredArgsConstructor
public class PaymentApprovalService {
    private final PaymentApprovalStore store;
    private final AuthWebAuthnService passkey;
    private final MfaEmailOtpService emailOtp;
    private final UserRepository users;
    private final SecretTokenVault vault = new SecretTokenVault();

    public UUID prepare(PaymentApprovalStore.ApprovalBinding binding) {
        UUID id = UuidV7.generate();
        if (!store.create(id.toString(), binding)) throw required();
        return id;
    }

    public ApiResponse<WebAuthnReauthenticateBeginResponse> beginPasskey(
            UUID id, PaymentApprovalStore.ApprovalBinding binding) {
        requirePending(id, binding);
        return passkey.beginPaymentApproval(Long.valueOf(binding.user()), binding.session(), id);
    }

    /** credential 更新がロールバックされた場合は承認を発行しない。 */
    @Transactional
    public void completePasskey(UUID id, PaymentApprovalStore.ApprovalBinding binding,
                                WebAuthnReauthenticateCompleteRequest request) {
        requirePending(id, binding);
        passkey.completePaymentApproval(Long.valueOf(binding.user()), binding.session(), id, request);
        afterCommitVerify(id, binding);
    }

    /** 宛先変更と直列化し、送信と照合に同じ登録先の識別情報を使う。 */
    @Transactional
    public MfaEmailSendResponse sendEmail(UUID id, PaymentApprovalStore.ApprovalBinding binding) {
        requirePending(id, binding);
        return emailOtp.send(MfaEmailOtpPurpose.PAYMENT_APPROVAL, emailSubject(id, binding),
                Long.valueOf(binding.user()), null);
    }

    @Transactional
    public void verifyEmail(UUID id, PaymentApprovalStore.ApprovalBinding binding, String code) {
        requirePending(id, binding);
        if (!emailOtp.verifyAndConsume(MfaEmailOtpPurpose.PAYMENT_APPROVAL, emailSubject(id, binding), code)) {
            throw new BusinessException(AuthErrorCode.AUTH_074);
        }
        afterCommitVerify(id, binding);
    }

    /** Checkout の副作用より先に、一致する承認を原子的に一度だけ消費する。 */
    public void consume(UUID id, PaymentApprovalStore.ApprovalBinding binding) {
        if (id == null || !store.consume(id.toString(), binding)) throw required();
    }

    public void requireConsumed(UUID id, PaymentApprovalStore.ApprovalBinding binding) {
        if (id == null || !store.isConsumed(id.toString(), binding)) throw required();
    }

    public Instant requireConsumedExpiry(UUID id, PaymentApprovalStore.ApprovalBinding binding) {
        if (id == null) throw required();
        return store.consumedExpiresAt(id.toString(), binding).orElseThrow(this::required);
    }

    /** 承認IDを購入予約と決済に一意に結び付ける呼び出し元専用。同じ操作だけを再試行できる。 */
    public void consumeForRetry(UUID id, PaymentApprovalStore.Binding binding) {
        if (id == null || !store.consumeForRetry(id.toString(), binding)) throw required();
    }

    private void requirePending(UUID id, PaymentApprovalStore.ApprovalBinding binding) {
        if (id == null || !store.isPending(id.toString(), binding)) throw required();
    }

    private String emailSubject(UUID id, PaymentApprovalStore.ApprovalBinding binding) {
        UserEntity user = users.findByIdForUpdate(Long.valueOf(binding.user()))
                .filter(u -> u.getStatus() == UserEntity.UserStatus.ACTIVE)
                .filter(u -> u.getEmailVerifiedAt() != null && MfaMethodPolicy.isEmailDeliverable(u.getEmail()))
                .orElseThrow(() -> new BusinessException(AuthErrorCode.AUTH_081));
        // 宛先の確認時刻も束縛し、変更後に元の宛先を確認しても旧コードを復活させない。
        // 生の宛先は Valkey キーへ出さない。
        return id + ":" + vault.hash(binding.user() + ":" + binding.session() + ":"
                + user.getEmail() + ":" + user.getEmailVerifiedAt());
    }

    private void afterCommitVerify(UUID id, PaymentApprovalStore.ApprovalBinding binding) {
        Runnable verify = () -> {
            if (!store.verify(id.toString(), binding)) throw required();
        };
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void afterCommit() { verify.run(); }
            });
        } else {
            verify.run();
        }
    }

    private BusinessException required() {
        return new BusinessException(PaymentApprovalErrorCode.REQUIRED);
    }
}
