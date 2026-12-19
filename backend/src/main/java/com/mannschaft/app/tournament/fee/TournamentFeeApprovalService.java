package com.mannschaft.app.tournament.fee;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.dto.WebAuthnReauthenticateCompleteRequest;
import com.mannschaft.app.auth.service.PaymentApprovalActor;
import com.mannschaft.app.payment.service.MemberPaymentApprovalService;
import com.mannschaft.app.tournament.fee.dto.TournamentFeeCheckoutResponse;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** 大会・主催者・対象資格を毎回再解決して会費の承認取引へ束縛する。 */
@Service
@RequiredArgsConstructor
public class TournamentFeeApprovalService {
    private final TournamentFeePaymentService tournaments;
    private final MemberPaymentApprovalService approvals;
    private final ObjectMapper json;

    public record Prepared(MemberPaymentApprovalService.Prepared payment, String tournamentName, String feeTitle) { }

    private String serialize(TournamentFeePaymentService.ApprovalContext context) {
        try { return json.writeValueAsString(context); }
        catch (JsonProcessingException ex) { throw new IllegalStateException(ex); }
    }
    public Prepared prepare(UUID feeId, PaymentApprovalActor actor) {
        var context = tournaments.resolveApprovalContext(feeId, actor.userId());
        return new Prepared(approvals.prepareWithContext(context.paymentItemId(), actor.userId(), actor,
                serialize(context)), context.tournamentName(), context.title());
    }
    public Object begin(UUID feeId, PaymentApprovalActor actor, UUID id) {
        var context = tournaments.resolveApprovalContext(feeId, actor.userId());
        return approvals.beginWithContext(context.paymentItemId(), actor.userId(), actor, id, serialize(context));
    }
    public void complete(UUID feeId, PaymentApprovalActor actor, UUID id, WebAuthnReauthenticateCompleteRequest assertion) {
        var context = tournaments.resolveApprovalContext(feeId, actor.userId());
        approvals.completeWithContext(context.paymentItemId(), actor.userId(), actor, id, assertion, serialize(context));
    }
    public Object sendEmail(UUID feeId, PaymentApprovalActor actor, UUID id) {
        var context = tournaments.resolveApprovalContext(feeId, actor.userId());
        return approvals.sendEmailWithContext(context.paymentItemId(), actor.userId(), actor, id, serialize(context));
    }
    public void verifyEmail(UUID feeId, PaymentApprovalActor actor, UUID id, String code) {
        var context = tournaments.resolveApprovalContext(feeId, actor.userId());
        approvals.verifyEmailWithContext(context.paymentItemId(), actor.userId(), actor, id, code, serialize(context));
    }
    public TournamentFeeCheckoutResponse checkout(UUID feeId, PaymentApprovalActor actor, UUID id, String key) {
        var context = tournaments.resolveApprovalContext(feeId, actor.userId());
        var result = approvals.checkoutWithContext(context.paymentItemId(), actor.userId(), actor, id, key,
                serialize(context), () -> serialize(tournaments.resolveApprovalContext(feeId, actor.userId())));
        return new TournamentFeeCheckoutResponse(result.getClientSecret(), result.getMemberPaymentId(), result.getEscrowTransactionId());
    }
}
