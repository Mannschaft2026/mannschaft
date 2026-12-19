package com.mannschaft.app.payment.escrow;

import com.mannschaft.app.auth.PaymentApprovalErrorCode;
import com.mannschaft.app.auth.service.PaymentApprovalService;
import com.mannschaft.app.auth.service.PaymentApprovalStore;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.NameResolverService;
import com.mannschaft.app.common.token.SecretTokenVault;
import com.mannschaft.app.payment.connect.ConnectPaymentErrorCode;
import com.mannschaft.app.payment.connect.ConnectAccountRepository;
import com.mannschaft.app.payment.connect.ScopeKind;
import com.mannschaft.app.payment.stripe.StripePaymentProvider;
import com.mannschaft.app.recruitment.service.RecruitmentListingService;
import java.util.Objects;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** エスクロー決済の本人確認と、同じ PaymentIntent の再取得を結び付ける。 */
@Service
@RequiredArgsConstructor
public class EscrowPaymentApprovalService {
    private final EscrowTransactionRepository escrows;
    private final EscrowApprovalAttemptRepository attempts;
    private final ConnectAccountRepository accounts;
    private final NameResolverService names;
    private final RecruitmentListingService listings;
    private final PaymentApprovalService approvals;
    private final StripePaymentProvider stripe;
    private final SecretTokenVault vault = new SecretTokenVault();

    public record Prepared(UUID transactionId, UUID escrowId, long amount, String currency,
                           long faceAmount, long applicationFeeAmount, String payeeName, String listingTitle) { }

    @Transactional(readOnly = true)
    public Prepared prepare(UUID escrowId, Long actor, String session) {
        var e = requirePayable(escrowId, actor, false);
        var binding = binding(e, actor, session);
        UUID approval = approvals.prepare(binding);
        return new Prepared(approval, e.getId(), e.getAmount(), e.getCurrency(), e.getFaceAmount(),
                e.getApplicationFeeAmount(), payeeName(e), listingTitle(e));
    }

    @Transactional(readOnly = true)
    public PaymentApprovalStore.Binding currentBinding(UUID escrowId, Long actor, String session) {
        return binding(requirePayable(escrowId, actor, false), actor, session);
    }

    /** DB行ロック下で状態を再確認し、消費・記録・Stripe 読取を直列化する。 */
    @Transactional
    public String reserve(UUID escrowId, UUID approvalId, Long actor, String session) {
        var e = requirePayable(escrowId, actor, true);
        var binding = binding(e, actor, session);
        if (approvalId == null) throw required();
        String hash = vault.hash(binding.toString());
        var existing = attempts.findByApprovalId(approvalId);
        if (existing.isPresent()) {
            var a = existing.get();
            if (!a.getEscrowId().equals(escrowId) || !a.getBindingHash().equals(hash)) throw required();
            // 元の承認の TTL は延長せず、消費済み状態の存在も確認する。
            approvals.requireConsumed(approvalId, binding);
        } else {
            approvals.consume(approvalId, binding);
            attempts.saveAndFlush(EscrowApprovalAttempt.builder().approvalId(approvalId)
                    .escrowId(escrowId).bindingHash(hash).build());
        }
        return stripe.retrievePaymentIntentClientSecret(e.getStripePaymentIntentId()).clientSecret();
    }

    private EscrowTransactionEntity requirePayable(UUID id, Long actor, boolean lock) {
        var e = (lock ? escrows.findByIdForUpdate(id) : escrows.findById(id))
                .orElseThrow(() -> new BusinessException(ConnectPaymentErrorCode.PAYMENT_RESOURCE_NOT_FOUND));
        if (e.getPayerScopeKind() != ScopeKind.USER || !Objects.equals(e.getPayerScopeId(), actor)) {
            throw new BusinessException(ConnectPaymentErrorCode.PAYMENT_RESOURCE_NOT_FOUND);
        }
        boolean payable = e.getStatus() == EscrowStatus.PENDING_CONFIRMATION
                || (e.getStatus() == EscrowStatus.AUTHORIZED && e.getCaptureMode() == EscrowCaptureMode.AUTOMATIC);
        if (e.getSourceKind() != EscrowSourceKind.RECRUITMENT || !payable || e.getStripePaymentIntentId() == null || e.getAmount() == null || e.getAmount() <= 0
                || e.getCurrency() == null || e.getCurrency().isBlank()) throw required();
        return e;
    }

    private PaymentApprovalStore.Binding binding(EscrowTransactionEntity e, Long actor, String session) {
        if (actor == null || session == null || session.isBlank()) throw required();
        var payee = accounts.findById(e.getPayeeConnectAccountId())
                .filter(a -> a.getDeletedAt() == null)
                .orElseThrow(this::required);
        if (!Boolean.TRUE.equals(payee.getPayoutsEnabled())) throw required();
        String contents = String.join(":", e.getSourceKind().name(), e.getSourceId().toString(),
                Objects.toString(e.getSourceParticipantId(), "none"), e.getPayeeConnectAccountId().toString(),
                e.getPayeeKind().name(), payee.getScopeKind().name(), payee.getScopeId().toString(), payee.getStripeAccountId(),
                Objects.toString(payee.getOnboardingStatus()), Objects.toString(payee.getChargesEnabled()),
                Objects.toString(payee.getPayoutsEnabled()),
                e.getStripePaymentIntentId(), e.getFaceAmount().toString(), e.getApplicationFeeAmount().toString(),
                e.getCaptureMode().name(), Objects.toString(e.getPayerStripeCustomerId(), "none"),
                vault.hash(listingTitle(e)));
        return new PaymentApprovalStore.Binding(actor.toString(), session, "RECRUITMENT_ESCROW_CONFIRM",
                e.getPayerScopeKind() + ":" + e.getPayerScopeId(), e.getId().toString(), e.getAmount(),
                e.getCurrency(), contents, "STRIPE_PAYMENT_ELEMENT");
    }

    private String listingTitle(EscrowTransactionEntity e) {
        return listings.getTitleForPaymentApproval(e.getSourceId());
    }

    private String payeeName(EscrowTransactionEntity e) {
        var payee = accounts.findById(e.getPayeeConnectAccountId())
                .filter(a -> a.getDeletedAt() == null).orElseThrow(this::required);
        return switch (payee.getScopeKind()) {
            case USER -> names.resolveUserDisplayName(payee.getScopeId());
            case TEAM -> names.resolveScopeName("TEAM", payee.getScopeId());
            case ORG -> names.resolveScopeName("ORGANIZATION", payee.getScopeId());
        };
    }

    private BusinessException required() { return new BusinessException(PaymentApprovalErrorCode.REQUIRED); }
}
