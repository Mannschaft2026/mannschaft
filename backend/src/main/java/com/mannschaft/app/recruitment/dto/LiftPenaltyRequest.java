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

    /** 旧解除APIが受け付ける値。永続化する列挙型から分離する。 */
    enum LegacyLiftReason {
        AUTO_EXPIRED,
        ADMIN_MANUAL,
        DISPUTE_REVOKED
    }
}
