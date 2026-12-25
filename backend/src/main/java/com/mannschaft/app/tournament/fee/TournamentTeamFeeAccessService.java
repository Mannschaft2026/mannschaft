package com.mannschaft.app.tournament.fee;

import com.mannschaft.app.auth.PaymentApprovalErrorCode;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.NameResolverService;
import com.mannschaft.app.payment.service.PaymentItemCheckoutReadService;
import com.mannschaft.app.tournament.TournamentErrorCode;
import com.mannschaft.app.tournament.fee.dto.TournamentFeeResponse;
import java.math.BigDecimal;
import java.time.OffsetDateTime;
import com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** 大会とチームの認可を評価し、決済項目は公開値APIから取得する。 */
@Service
@RequiredArgsConstructor
public class TournamentTeamFeeAccessService {
    private final TournamentFeeService tournaments;
    private final TournamentFeeRepository fees;
    private final TournamentFeeTargetRepository targets;
    private final PaymentItemCheckoutReadService items;
    private final NameResolverService names;
    public record TeamApprovalContext(Long organizationId, Long tournamentId, String tournamentName,
                                      UUID feeId, Long teamId, String teamSlug, Long paymentItemId, String feeTitle,
                                      Long divisionId, TournamentFeeTargetScope targetScope, OffsetDateTime paymentDue,
                                      BigDecimal amount, String currency, String stripePriceId) { }

    public void requireTeamFeeAccess(Long org, Long tournamentId, UUID feeId, Long team, Long user) {
        tournaments.findTournamentInOrgOrThrow(org, tournamentId);
        var fee = tournaments.findFeeInScopeOrThrow(feeId, org, tournamentId);
        tournaments.requireTeamRepresentative(user, team);
        tournaments.requireTeamIsTarget(fee, team);
    }
    public TeamApprovalContext resolveTeamApprovalContext(Long org, Long tournamentId, UUID feeId, Long team, Long user) {
        var tournament = tournaments.findTournamentInOrgOrThrow(org, tournamentId);
        var fee = tournaments.findFeeInScopeOrThrow(feeId, org, tournamentId);
        tournaments.requireTeamRepresentative(user, team);
        tournaments.requireTeamIsTarget(fee, team);
        var item = items.find(fee.getPaymentItemId());
        if (!org.equals(item.organizationId()) || item.teamId() != null) {
            throw new BusinessException(TournamentErrorCode.FEE_PAYMENT_ITEM_SCOPE_MISMATCH);
        }
        if (!Boolean.TRUE.equals(item.active()) || item.stripePriceId() == null || item.stripePriceId().isBlank()
                || item.amount() == null || item.amount().signum() <= 0 || !"JPY".equalsIgnoreCase(item.currency())) {
            throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
        }
        try { item.amount().longValueExact(); }
        catch (ArithmeticException ex) { throw new BusinessException(PaymentApprovalErrorCode.REQUIRED); }
        String slug = names.resolveTeamSlugs(List.of(team)).get(team);
        if (slug == null || slug.isBlank()) throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
        return new TeamApprovalContext(org, tournamentId, tournament.getName(), feeId, team, slug, item.id(), fee.getTitle(),
                fee.getDivisionId(), fee.getTargetScope(), fee.getPaymentDue() == null ? null : fee.getPaymentDue().atZone(UserZoneLocalDateTimeParser.SERVER_ZONE).toOffsetDateTime(), item.amount(), item.currency(), item.stripePriceId());
    }
    public List<TournamentFeeResponse> listFeesForTeam(Long org, Long tournament, Long team, Long user) {
        tournaments.findTournamentInOrgOrThrow(org, tournament);
        tournaments.requireTeamRepresentative(user, team);
        return fees.findByTournamentIdOrderByCreatedAtAsc(tournament).stream()
                .filter(fee -> org.equals(fee.getOrganizationId()))
                .filter(fee -> fee.getTargetScope() != TournamentFeeTargetScope.SPECIFIC_TEAMS
                        || targets.existsByFeeIdAndTeamId(fee.getId(), team))
                .map(fee -> {
                    var item = items.find(fee.getPaymentItemId());
                    return TournamentFeeResponse.of(fee, fee.getTargetScope() == TournamentFeeTargetScope.SPECIFIC_TEAMS
                            ? List.of(team) : List.of(), item.amount(), item.currency());
                }).toList();
    }
}
