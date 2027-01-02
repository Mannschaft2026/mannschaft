package com.mannschaft.app.payment.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.PaymentApprovalErrorCode;
import com.mannschaft.app.auth.dto.MfaEmailSendResponse;
import com.mannschaft.app.auth.dto.WebAuthnReauthenticateBeginResponse;
import com.mannschaft.app.auth.dto.WebAuthnReauthenticateCompleteRequest;
import com.mannschaft.app.auth.service.PaymentApprovalActor;
import com.mannschaft.app.auth.service.PaymentApprovalService;
import com.mannschaft.app.auth.service.PaymentApprovalStore;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.auth.service.WithdrawalStateQueryService;
import com.mannschaft.app.proxy.ProxyInputContext;
import java.time.Instant;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** 再開用の本人確認。決済条件はサーバーが照合し、PM の内部IDは画面へ返さない。 */
@Service
@RequiredArgsConstructor
public class MembershipResumeApprovalService {
    private final PaymentItemAccessFacade access;
    private final MembershipApprovalAttemptStore attempts;
    private final PaymentApprovalService approvals;
    private final ObjectMapper mapper;
    private final ProxyInputContext proxy;
    private final WithdrawalStateQueryService withdrawal;

    public record Snapshot(MembershipSubscriptionService.ResumeTerms terms, boolean proxyMode,
                            Long proxySubjectId, Long proxyConsentId, String proxyInputSource) { }

    private void requireProxyAndActor(PaymentApprovalActor actor) {
        if (proxy.isProxy() && (!java.util.Objects.equals(proxy.getValidatedActorUserId(), actor.userId())
                || !proxy.hasScope("PAYMENT"))) throw required();
        if (!withdrawal.isActiveForPayment(actor.userId())) throw required();
    }

    private Snapshot snapshot(MembershipSubscriptionService.ResumeTerms terms, PaymentApprovalActor actor) {
        requireProxyAndActor(actor);
        if (!withdrawal.isActiveForPayment(terms.payerId())
                || !withdrawal.isActiveForPayment(terms.beneficiaryId())) throw required();
        return new Snapshot(terms, proxy.isProxy(), proxy.getSubjectUserId(), proxy.getConsentId(), proxy.getInputSource());
    }

    public record Prepared(UUID transactionId, Long itemId, Long beneficiaryUserId, String itemName,
                           long amount, String currency, String interval, String nextChargeAt) { }

    public Prepared prepare(UUID subscriptionId, PaymentApprovalActor actor) {
        requireProxyAndActor(actor);
        var terms = access.readResumeTerms(subscriptionId, actor.userId());
        String snapshot = serialize(snapshot(terms, actor));
        var binding = binding(actor, terms, snapshot);
        UUID approvalId = approvals.prepare(binding);
        attempts.prepare(new MembershipApprovalAttemptStore.Attempt(UUID.randomUUID(), approvalId, "RESUME",
                terms.itemId(), terms.beneficiaryId(), actor.userId(), actor.sessionHash(), snapshot,
                "PREPARED", null, null));
        var stripe = terms.stripe();
        return new Prepared(approvalId, terms.itemId(), terms.beneficiaryId(), terms.itemName(),
                stripe.amountDue(), stripe.currency().toUpperCase(java.util.Locale.ROOT),
                "year".equals(stripe.items().get(0).interval()) ? "YEARLY" : "MONTHLY",
                Instant.ofEpochSecond(stripe.nextChargeAt()).toString());
    }

    public ApiResponse<WebAuthnReauthenticateBeginResponse> begin(UUID subscriptionId, PaymentApprovalActor actor, UUID approvalId) {
        return approvals.beginPasskey(approvalId, currentBinding(subscriptionId, actor, approvalId));
    }

    public void complete(UUID subscriptionId, PaymentApprovalActor actor, UUID approvalId,
                         WebAuthnReauthenticateCompleteRequest assertion) {
        approvals.completePasskey(approvalId, currentBinding(subscriptionId, actor, approvalId), assertion);
    }

    public MfaEmailSendResponse send(UUID subscriptionId, PaymentApprovalActor actor, UUID approvalId) {
        return approvals.sendEmail(approvalId, currentBinding(subscriptionId, actor, approvalId));
    }

    public void verify(UUID subscriptionId, PaymentApprovalActor actor, UUID approvalId, String code) {
        approvals.verifyEmail(approvalId, currentBinding(subscriptionId, actor, approvalId), code);
    }

    /** 実行前に本人確認を一度だけ消費し、永続意図の同じキーで再開する。 */
    public com.mannschaft.app.payment.dto.MembershipSubscriptionResponse execute(
            UUID subscriptionId, PaymentApprovalActor actor, UUID approvalId) {
        var attempt = attempts.findByApproval(approvalId).orElseThrow(this::required);
        if (!"RESUME".equals(attempt.operation()) || attempt.actorId() != actor.userId()
                || !attempt.tokenHash().equals(actor.sessionHash())) throw required();
        Snapshot saved;
        try { saved = mapper.readValue(attempt.snapshot(), Snapshot.class); }
        catch (JsonProcessingException e) { throw required(); }
        var expected = saved.terms();
        if (expected == null || !expected.id().equals(subscriptionId)
                || !snapshot(expected, actor).equals(saved)) throw required();
        access.requireResumeAllowed(subscriptionId, actor.userId());
        var binding = binding(actor, expected, attempt.snapshot());
        String stage = attempt.stage();
        if ("COMPLETED".equals(stage)) return access.resumeReplay(subscriptionId, actor.userId());
        if ("PREPARED".equals(stage)) {
            // 未認証の取引IDだけでは Stripe を読まず、先に承認を消費する。
            if (!attempts.advance(attempt.id(), "PREPARED", "RESERVED", null, null)) throw required();
            stage = "RESERVED";
        }
        if ("RESERVED".equals(stage)) {
            if (!attempts.advance(attempt.id(), "RESERVED", "CONSUMING", null, null)) throw required();
            stage = "CONSUMING";
        }
        if ("CONSUMING".equals(stage)) {
            try {
                approvals.consume(approvalId, binding);
            } catch (BusinessException e) {
                // 消費応答の喪失後は同じ内容・元期限内の消費済み状態だけを回収する。
                try {
                    approvals.requireConsumed(approvalId, binding);
                } catch (BusinessException invalid) {
                    // 外部操作はまだ始まっていないため、新しい承認を許せる。
                    attempts.advance(attempt.id(), "CONSUMING", "ABANDONED", null, null);
                    throw invalid;
                }
            }
            if (!attempts.advance(attempt.id(), "CONSUMING", "AUTHORIZED", null, null)) throw required();
            stage = "AUTHORIZED";
        }
        if ("AUTHORIZED".equals(stage)) {
            try {
                if (!serialize(snapshot(access.readResumeTerms(subscriptionId, actor.userId()), actor)).equals(attempt.snapshot())) throw required();
            } catch (BusinessException e) {
                attempts.advance(attempt.id(), "AUTHORIZED", "ABANDONED", null, null);
                throw e;
            }
            if (!attempts.advance(attempt.id(), "AUTHORIZED", "STARTED", null, null)) throw required();
            stage = "STARTED";
        }
        if (!"STARTED".equals(stage) || !attempts.withinRetryWindow(attempt.id())) throw required();
        var result = access.resumeApproved(subscriptionId, actor.userId(), expected, "membership-resume-" + attempt.id());
        if (!attempts.advance(attempt.id(), "STARTED", "COMPLETED", null, expected.stripe().subscriptionId())) {
            var actual = attempts.findByApproval(approvalId).orElseThrow(this::required);
            if (!"COMPLETED".equals(actual.stage())) throw required();
        }
        return result;
    }

    private PaymentApprovalStore.Binding currentBinding(UUID subscriptionId, PaymentApprovalActor actor, UUID approvalId) {
        var attempt = attempts.findByApproval(approvalId).orElseThrow(this::required);
        if (!"RESUME".equals(attempt.operation()) || !"PREPARED".equals(attempt.stage())
                || attempt.actorId() != actor.userId() || !attempt.tokenHash().equals(actor.sessionHash())) throw required();
        requireProxyAndActor(actor);
        var current = access.readResumeTerms(subscriptionId, actor.userId());
        String snapshot = serialize(snapshot(current, actor));
        if (!snapshot.equals(attempt.snapshot()) || !current.id().equals(subscriptionId)) throw required();
        return binding(actor, current, snapshot);
    }

    private PaymentApprovalStore.Binding binding(PaymentApprovalActor actor, MembershipSubscriptionService.ResumeTerms terms,
                                                  String snapshot) {
        return new PaymentApprovalStore.Binding(actor.userId().toString(), actor.sessionHash(), "MEMBERSHIP_RESUME",
                "MEMBERSHIP:" + terms.id(), terms.id().toString(), terms.stripe().amountDue(), "JPY", snapshot,
                terms.stripe().paymentMethodId());
    }

    private String serialize(Snapshot terms) {
        try { return mapper.writeValueAsString(terms); }
        catch (JsonProcessingException e) { throw new IllegalStateException("再開条件を保存できません", e); }
    }

    private BusinessException required() { return new BusinessException(PaymentApprovalErrorCode.REQUIRED); }
}
