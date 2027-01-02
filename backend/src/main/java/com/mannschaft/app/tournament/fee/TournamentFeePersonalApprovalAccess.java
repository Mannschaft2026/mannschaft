package com.mannschaft.app.tournament.fee;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.payment.service.PaymentItemCheckoutReadService;
import com.mannschaft.app.tournament.TournamentErrorCode;
import com.mannschaft.app.tournament.repository.TournamentRepository;
import java.time.OffsetDateTime;
import com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** 本人の大会資格と決済項目の主催者を再評価する。 */
@Service
@RequiredArgsConstructor
public class TournamentFeePersonalApprovalAccess {
    private final TournamentFeePaymentService payments;
    private final TournamentFeeRepository fees;
    private final TournamentFeeTargetRepository targets;
    private final TournamentRepository tournaments;
    private final PaymentItemCheckoutReadService items;
    public record ApprovalContext(UUID feeId, Long tournamentId, String tournamentName, Long organizationId,
                                  Long divisionId, Long paymentItemId, String title,
                                  TournamentFeeTargetScope targetScope, OffsetDateTime paymentDue, List<Long> targetTeams) { }
    public ApprovalContext resolve(UUID feeId, Long userId) {
        boolean eligible = payments.getMyTournamentFees(userId).fees().stream().anyMatch(f -> feeId.equals(f.feeId()));
        if (!eligible) throw new BusinessException(TournamentErrorCode.FEE_NOT_FOUND);
        var fee = fees.findById(feeId).orElseThrow(() -> new BusinessException(TournamentErrorCode.FEE_NOT_FOUND));
        var item = items.find(fee.getPaymentItemId());
        if (item.teamId() != null || !fee.getOrganizationId().equals(item.organizationId())) {
            throw new BusinessException(TournamentErrorCode.FEE_PAYMENT_ITEM_SCOPE_MISMATCH);
        }
        var tournament = tournaments.findById(fee.getTournamentId())
                .filter(t -> fee.getOrganizationId().equals(t.getOrganizationId()))
                .orElseThrow(() -> new BusinessException(TournamentErrorCode.FEE_NOT_FOUND));
        var teamIds = targets.findByFeeId(feeId).stream().map(TournamentFeeTargetEntity::getTeamId).sorted().toList();
        return new ApprovalContext(feeId, fee.getTournamentId(), tournament.getName(), fee.getOrganizationId(),
                fee.getDivisionId(), fee.getPaymentItemId(), fee.getTitle(), fee.getTargetScope(), fee.getPaymentDue() == null ? null : fee.getPaymentDue().atZone(UserZoneLocalDateTimeParser.SERVER_ZONE).toOffsetDateTime(), teamIds);
    }
}
