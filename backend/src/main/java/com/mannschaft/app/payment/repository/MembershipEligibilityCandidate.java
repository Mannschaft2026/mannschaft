package com.mannschaft.app.payment.repository;

import java.time.LocalDate;
import java.util.UUID;

/**
 * 適格喪失の再判定の候補契約（CMP-261124-0159）。期末（{@code current_period_end}）が近い契約から処理するために期末を添える。
 *
 * @param id               契約 ID
 * @param currentPeriodEnd 現在の請求期間の終わり（未取得なら null。期末が分からない契約は先に処理する）
 */
public record MembershipEligibilityCandidate(UUID id, LocalDate currentPeriodEnd) {
}
