package com.mannschaft.app.tournament.fee;

import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

/** 署名付きCheckout Webhookの所有試行を決済IDで照合する。 */
public interface TournamentTeamFeeAttemptRepository extends JpaRepository<TournamentTeamFeeAttemptEntity, java.util.UUID> {
    Optional<TournamentTeamFeeAttemptEntity> findByMemberPaymentId(Long memberPaymentId);
}
