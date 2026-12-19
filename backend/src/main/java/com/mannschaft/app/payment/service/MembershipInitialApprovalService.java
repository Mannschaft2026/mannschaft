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
import java.time.Instant;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** 初回加入と次回集金の内容に対する本人確認。 */
@Service
@RequiredArgsConstructor
public class MembershipInitialApprovalService {
    private final MembershipInitialQuoteService quotes;
    private final MembershipApprovalAttemptStore attempts;
    private final PaymentApprovalService approvals;
    private final ObjectMapper mapper;
    private final MembershipSubscriptionService subscriptions;
    private final PaymentItemAccessFacade access;

    public record Prepared(UUID transactionId, Long itemId, Long beneficiaryUserId, String itemName,
                           long amount, String currency, String interval, String nextChargeAt) { }

    public Prepared prepare(Long itemId, Long beneficiaryId, Short anchorDay, PaymentApprovalActor actor) {
        var quote = quotes.resolve(itemId, beneficiaryId, actor.userId(), anchorDay, null);
        String snapshot = serialize(quote);
        UUID approval = approvals.prepare(binding(actor, quote, snapshot));
        attempts.prepare(new MembershipApprovalAttemptStore.Attempt(UUID.randomUUID(), approval, "SUBSCRIBE", itemId,
                beneficiaryId, actor.userId(), actor.sessionHash(), snapshot, "PREPARED", null, null));
        return new Prepared(approval, itemId, beneficiaryId, quote.itemName(), quote.fee().chargeAmount(), "JPY",
                quote.interval().name(), Instant.ofEpochSecond(quote.nextChargeAt()).toString());
    }

    public ApiResponse<WebAuthnReauthenticateBeginResponse> begin(Long itemId, Long beneficiaryId, Short anchorDay,
                                                                  PaymentApprovalActor actor, UUID approval) {
        return approvals.beginPasskey(approval, currentBinding(itemId, beneficiaryId, anchorDay, actor, approval));
    }
    public void complete(Long itemId, Long beneficiaryId, Short anchorDay, PaymentApprovalActor actor, UUID approval,
                         WebAuthnReauthenticateCompleteRequest assertion) {
        approvals.completePasskey(approval, currentBinding(itemId, beneficiaryId, anchorDay, actor, approval), assertion);
    }
    public MfaEmailSendResponse send(Long itemId, Long beneficiaryId, Short anchorDay, PaymentApprovalActor actor, UUID approval) {
        return approvals.sendEmail(approval, currentBinding(itemId, beneficiaryId, anchorDay, actor, approval));
    }
    public void verify(Long itemId, Long beneficiaryId, Short anchorDay, PaymentApprovalActor actor, UUID approval, String code) {
        approvals.verifyEmail(approval, currentBinding(itemId, beneficiaryId, anchorDay, actor, approval), code);
    }

    /** 承認を消費後、サーバー生成の永続意図だけを同一キーで継続する。 */
    public com.mannschaft.app.payment.dto.MembershipSubscriptionResponse execute(Long itemId, Long beneficiaryId,
            Short anchorDay, PaymentApprovalActor actor, UUID approval) {
        var attempt = attempts.findByApproval(approval).orElseThrow(this::required);
        if (!"SUBSCRIBE".equals(attempt.operation()) || attempt.actorId() != actor.userId()
                || !attempt.tokenHash().equals(actor.sessionHash()) || attempt.itemId() != itemId
                || attempt.beneficiaryId() != beneficiaryId) throw required();
        var saved = parse(attempt.snapshot());
        if (!java.util.Objects.equals(saved.anchorDay(), anchorDay)) throw required();
        quotes.requireProxyPayment(actor.userId());
        quotes.requireActiveActors(actor.userId(), beneficiaryId);
        quotes.requireSameProxyContext(saved);
        access.requireSubscriptionPurchase(itemId, actor.userId(), beneficiaryId);
        var binding = binding(actor, saved, attempt.snapshot());
        String stage = attempt.stage();
        if ("COMPLETED".equals(stage)) {
            if (attempt.subscriptionId() == null) throw required();
            return com.mannschaft.app.payment.dto.MembershipSubscriptionResponse.from(
                    subscriptions.findApprovedInitialReplay(UUID.fromString(attempt.subscriptionId()), saved));
        }
        if ("PREPARED".equals(stage)) {
            if (!attempts.advance(attempt.id(), "PREPARED", "RESERVED", null, null)) throw required();
            stage = "RESERVED";
        }
        if ("RESERVED".equals(stage)) {
            if (!attempts.advance(attempt.id(), "RESERVED", "CONSUMING", null, null)) throw required();
            stage = "CONSUMING";
        }
        if ("CONSUMING".equals(stage)) {
            try { approvals.consume(approval, binding); }
            catch (BusinessException e) {
                try { approvals.requireConsumed(approval, binding); }
                catch (BusinessException invalid) {
                    attempts.advance(attempt.id(), "CONSUMING", "ABANDONED", null, null);
                    throw invalid;
                }
            }
            if (!attempts.advance(attempt.id(), "CONSUMING", "AUTHORIZED", null, null)) throw required();
            stage = "AUTHORIZED";
        }
        if ("AUTHORIZED".equals(stage)) {
            try {
                if (!serialize(quotes.resolve(itemId, beneficiaryId, actor.userId(), anchorDay, saved.nextChargeAt())).equals(attempt.snapshot())) throw required();
            } catch (BusinessException e) {
                // STARTED 前なので外部起票はなく、新しい見積と本人確認でやり直せる。
                attempts.advance(attempt.id(), "AUTHORIZED", "ABANDONED", null, null);
                throw e;
            }
            if (!attempts.advance(attempt.id(), "AUTHORIZED", "STARTED", null, null)) throw required();
            stage = "STARTED";
        }
        if (!"STARTED".equals(stage) || !attempts.withinRetryWindow(attempt.id())) throw required();
        if (!serialize(quotes.resolve(itemId, beneficiaryId, actor.userId(), anchorDay, saved.nextChargeAt(), true))
                .equals(attempt.snapshot())) throw required();
        var result = subscriptions.subscribeApproved(saved, attempt.id());
        if (!attempts.advance(attempt.id(), "STARTED", "COMPLETED", null, result.getId().toString())) {
            var actual = attempts.findByApproval(approval).orElseThrow(this::required);
            if (!"COMPLETED".equals(actual.stage())) throw required();
        }
        return com.mannschaft.app.payment.dto.MembershipSubscriptionResponse.from(result);
    }

    private PaymentApprovalStore.Binding currentBinding(Long itemId, Long beneficiaryId, Short anchorDay,
                                                         PaymentApprovalActor actor, UUID approval) {
        var attempt = attempts.findByApproval(approval).orElseThrow(this::required);
        if (!"SUBSCRIBE".equals(attempt.operation()) || !"PREPARED".equals(attempt.stage())
                || attempt.actorId() != actor.userId() || !attempt.tokenHash().equals(actor.sessionHash())
                || attempt.itemId() != itemId || attempt.beneficiaryId() != beneficiaryId) throw required();
        MembershipInitialQuoteService.Quote saved = parse(attempt.snapshot());
        if (!java.util.Objects.equals(saved.anchorDay(), anchorDay)) throw required();
        var current = quotes.resolve(itemId, beneficiaryId, actor.userId(), anchorDay, saved.nextChargeAt());
        String snapshot = serialize(current);
        if (!snapshot.equals(attempt.snapshot())) throw required();
        return binding(actor, current, snapshot);
    }

    private PaymentApprovalStore.Binding binding(PaymentApprovalActor actor, MembershipInitialQuoteService.Quote quote,
                                                  String snapshot) {
        return new PaymentApprovalStore.Binding(actor.userId().toString(), actor.sessionHash(), "MEMBERSHIP_SUBSCRIBE",
                quote.scopeKind() + ":" + quote.scopeId(), quote.itemId() + ":" + quote.beneficiaryId(),
                quote.fee().chargeAmount(), "JPY", snapshot, quote.paymentMethodId());
    }
    private String serialize(MembershipInitialQuoteService.Quote quote) {
        try { return mapper.writeValueAsString(quote); }
        catch (JsonProcessingException e) { throw new IllegalStateException("加入条件を保存できません", e); }
    }
    private MembershipInitialQuoteService.Quote parse(String json) {
        try { return mapper.readValue(json, MembershipInitialQuoteService.Quote.class); }
        catch (JsonProcessingException e) { throw required(); }
    }
    private BusinessException required() { return new BusinessException(PaymentApprovalErrorCode.REQUIRED); }
}
