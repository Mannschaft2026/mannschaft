package com.mannschaft.app.tournament.fee;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import java.time.LocalDateTime;
import lombok.AccessLevel;
import lombok.NoArgsConstructor;
import lombok.Getter;

/** 大会チーム費の一意な決済試行。 */
@Entity
@Getter
@Table(name = "tournament_team_fee_approval_attempts", uniqueConstraints = {
        @UniqueConstraint(name = "uk_tournament_team_active_fee", columnNames = "active_obligation"),
        @UniqueConstraint(name = "uk_tournament_team_member_payment", columnNames = "member_payment_id"),
        @UniqueConstraint(name = "uk_tournament_team_stripe_session", columnNames = "stripe_session_id")
})
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class TournamentTeamFeeAttemptEntity extends com.mannschaft.app.common.entity.UuidV7Entity {
    @Column(name = "approval_id", nullable = false, unique = true, length = 36, columnDefinition = "CHAR(36)") private String approvalId;
    @Column(name = "active_obligation", length = 80) private String activeObligation;
    @Column(name = "payer_user_id", nullable = false) private Long payerUserId;
    @Column(name = "team_id", nullable = false) private Long teamId;
    @Column(name = "payment_item_id", nullable = false) private Long paymentItemId;
    @Column(name = "session_hash", nullable = false, length = 128) private String sessionHash;
    @Column(name = "client_key_hash", nullable = false, length = 128) private String clientKeyHash;
    @Column(name = "binding_json", nullable = false, columnDefinition = "TEXT") private String bindingJson;
    @Column(name = "member_payment_id", nullable = false) private Long memberPaymentId;
    @Column(name = "stripe_customer_id", length = 100) private String stripeCustomerId;
    @Column(name = "stripe_session_id", length = 100) private String stripeSessionId;
    @Column(name = "attempt_state", nullable = false, length = 16, columnDefinition = "VARCHAR(16) DEFAULT 'RESERVED'")
    private String attemptState;
    @Column(name = "sending_started_at") private LocalDateTime sendingStartedAt;
    @Column(name = "created_at", nullable = false, columnDefinition = "DATETIME(6) DEFAULT CURRENT_TIMESTAMP(6)")
    private LocalDateTime createdAt;
}
