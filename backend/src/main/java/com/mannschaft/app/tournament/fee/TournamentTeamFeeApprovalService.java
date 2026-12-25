package com.mannschaft.app.tournament.fee;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.PaymentApprovalErrorCode;
import com.mannschaft.app.auth.dto.WebAuthnReauthenticateCompleteRequest;
import com.mannschaft.app.auth.service.PaymentApprovalActor;
import com.mannschaft.app.auth.service.PaymentApprovalService;
import com.mannschaft.app.auth.service.PaymentApprovalStore;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.NameResolverService;
import com.mannschaft.app.payment.stripe.StripePaymentProvider;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** チーム参加費の表示額と、Stripe Price の額・通貨の一致を毎段階で確認する。 */
@Service
@RequiredArgsConstructor
public class TournamentTeamFeeApprovalService {
    private final TournamentTeamFeeAccessService tournaments;
    private final PaymentApprovalService approvals;
    private final StripePaymentProvider stripe;
    private final NameResolverService names;
    private final ObjectMapper json;

    public record Prepared(UUID transactionId, String tournamentName, String feeTitle, String teamName,
                           String organizerName, String recipient, long amount, String currency) { }
    public record Quote(PaymentApprovalStore.Binding binding, Prepared prepared,
                        TournamentTeamFeeAccessService.TeamApprovalContext context) { }

    public Prepared prepare(Long orgId, Long tournamentId, UUID feeId, Long teamId, PaymentApprovalActor actor) {
        var quote = quote(orgId, tournamentId, feeId, teamId, actor);
        var p = quote.prepared();
        return new Prepared(approvals.prepare(quote.binding()), p.tournamentName(), p.feeTitle(), p.teamName(),
                p.organizerName(), p.recipient(), p.amount(), p.currency());
    }
    public Object begin(Long org, Long tournament, UUID fee, Long team, PaymentApprovalActor actor, UUID id) {
        return approvals.beginPasskey(id, quote(org, tournament, fee, team, actor).binding());
    }
    public void complete(Long org, Long tournament, UUID fee, Long team, PaymentApprovalActor actor,
                         UUID id, WebAuthnReauthenticateCompleteRequest assertion) {
        approvals.completePasskey(id, quote(org, tournament, fee, team, actor).binding(), assertion);
    }
    public Object sendEmail(Long org, Long tournament, UUID fee, Long team, PaymentApprovalActor actor, UUID id) {
        return approvals.sendEmail(id, quote(org, tournament, fee, team, actor).binding());
    }
    public void verifyEmail(Long org, Long tournament, UUID fee, Long team, PaymentApprovalActor actor, UUID id, String code) {
        approvals.verifyEmail(id, quote(org, tournament, fee, team, actor).binding(), code);
    }

    public Quote quote(Long org, Long tournament, UUID fee, Long team, PaymentApprovalActor actor) {
        var context = tournaments.resolveTeamApprovalContext(org, tournament, fee, team, actor.userId());
        var price = stripe.retrievePrice(context.stripePriceId());
        if (price == null || price.unitAmount() == null || !"JPY".equalsIgnoreCase(price.currency())
                || price.unitAmount().compareTo(context.amount()) != 0 || !context.stripePriceId().equals(price.priceId())) {
            throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
        }
        String organizerName = names.resolveScopeName("ORGANIZATION", org);
        // この hosted Checkout は Connect destination ではなく、プラットフォーム口座が直接集金する。
        String platformAccount = stripe.retrieveTeamTournamentPlatformAccountId();
        if (platformAccount == null || platformAccount.isBlank()) throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
        String recipient = "Mannschaft";
        String teamName = names.resolveScopeName("TEAM", team);
        String contents;
        try { contents = json.writeValueAsString(java.util.List.of(context, organizerName, recipient, teamName, platformAccount)); }
        catch (JsonProcessingException ex) { throw new IllegalStateException(ex); }
        long amount = context.amount().longValueExact();
        var binding = new PaymentApprovalStore.Binding(actor.userId().toString(), actor.sessionHash(),
                "TOURNAMENT_TEAM_FEE_CHECKOUT", "TEAM:" + team, fee.toString(), amount, "JPY", contents, "STRIPE_CHECKOUT");
        return new Quote(binding, new Prepared(null, context.tournamentName(), context.feeTitle(), teamName,
                organizerName, recipient, amount, "JPY"), context);
    }
}
