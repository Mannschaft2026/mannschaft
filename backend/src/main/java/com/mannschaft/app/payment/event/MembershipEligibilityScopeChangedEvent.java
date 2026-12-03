package com.mannschaft.app.payment.event;

import com.mannschaft.app.payment.connect.ScopeKind;

/**
 * 会費の受益者適格に関わるスコープ設定（「受益者は会員のみ」）が変わったことを知らせるイベント（CMP-261203-1520）。
 *
 * <p>{@code PaymentBeneficiarySettingService} が設定を更新した tx の内側で publish し、
 * {@link MembershipEligibilityLossListener}（{@code AFTER_COMMIT}）がスコープ全体の契約を再判定する。</p>
 *
 * @param scopeKind 設定を変えたスコープの種別（TEAM / ORG）
 * @param scopeId   スコープ ID（teams.id / organizations.id）
 */
public record MembershipEligibilityScopeChangedEvent(ScopeKind scopeKind, Long scopeId) {
}
