package com.mannschaft.app.payment.event;

import com.mannschaft.app.payment.connect.ScopeKind;

import java.time.LocalDate;
import java.util.UUID;

/**
 * 受益者が適格を失い会費契約を期末解約したことを知らせる通知の発火イベント（CMP-261203-1520）。
 *
 * <p>宛先は払い手・受益者（別人なら両方）・スコープの管理者。業務 tx 内では publish のみで、
 * 配送は {@link MembershipEligibilityLossNotificationListener}（{@code AFTER_COMMIT}）が行う
 * （通知側の DB 例外が rollback-only を立てて期末解約の反映ごと巻き戻る事故の防止）。</p>
 *
 * @param subscriptionId    継続課金 ID（ログの相関キー）
 * @param beneficiaryUserId 受益者
 * @param payerUserId       払い手
 * @param scopeKind         受領主体の種別
 * @param scopeId           受領主体 ID
 * @param currentPeriodEnd  期末日（未確定なら null）
 */
public record MembershipEligibilityLossNotificationEvent(
        UUID subscriptionId,
        Long beneficiaryUserId,
        Long payerUserId,
        ScopeKind scopeKind,
        Long scopeId,
        LocalDate currentPeriodEnd) {
}
