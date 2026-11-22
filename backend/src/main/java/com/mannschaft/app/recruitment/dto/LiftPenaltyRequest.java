package com.mannschaft.app.recruitment.dto;

import jakarta.validation.constraints.NotNull;
import lombok.Getter;
import lombok.NoArgsConstructor;

/**
 * F03.11 Phase 5b: ペナルティ手動解除リクエスト DTO。
 */
@Getter
@NoArgsConstructor
public class LiftPenaltyRequest {

    @NotNull
    private LegacyLiftReason liftReason;

    /** 解除メモ（任意）。 */
    private String liftNote;

    /** Request values accepted by the legacy endpoint, independent of the persisted enum. */
    enum LegacyLiftReason {
        AUTO_EXPIRED,
        ADMIN_MANUAL,
        DISPUTE_REVOKED
    }
}
