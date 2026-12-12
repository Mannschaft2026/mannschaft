package com.mannschaft.app.schedule.listener;

import com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode;
import com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.membership.event.MembershipEndedEvent;
import com.mannschaft.app.schedule.entity.ScheduleDelegationEntity;
import com.mannschaft.app.schedule.service.ScheduleDelegationService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.List;

/**
 * F03.10 §5.8: メンバー退会時にスケジュール代理出席を自動取消するリスナー。
 *
 * <p>{@link MembershipEndedEvent}（{@code MembershipService.leave} の AFTER_COMMIT 相当）を受信し、
 * 退会したユーザーが委任者または代理人として関与する PENDING/ACCEPTED 代理を CANCELLED にして
 * 相手方に通知する。手本: {@code com.mannschaft.app.scopefolder.listener.MembershipEventListener}。</p>
 *
 * <p>クロスドメインデッドロック回避のため {@code AFTER_COMMIT} + {@code REQUIRES_NEW} で処理する
 * （CLAUDE.md 原則5）。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ScheduleDelegationMembershipListener {

    private final ScheduleDelegationService delegationService;

    /**
     * メンバー退会時に該当ユーザーが関与するスケジュール代理を取り消す。
     *
     * @param event メンバーシップ終了イベント
     */
    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "対応する gate_key が無く停止条件を宣言できないため常時実行する。所属終了に伴う予定代理権限の失効。機能単位の閉栓が要るようになった時点で gate_key の発行から検討すること")
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void handleMembershipEnded(MembershipEndedEvent event) {
        try {
            Long organizationId = event.scopeType() == ScopeType.ORGANIZATION ? event.scopeId() : null;
            Long teamId = event.scopeType() == ScopeType.TEAM ? event.scopeId() : null;

            List<ScheduleDelegationEntity> delegations =
                    delegationService.findActiveByScopeAndInvolvedUser(organizationId, teamId, event.userId());
            // CMP-261124-0159: 終えた加入期間に由来する代理（終了時刻以前に作られたもの）だけを取り消す。後始末が遅れて届く間に
            // 再加入して作り直した代理は残す（終了時刻が無い従来のイベントでは従来どおり全件）
            if (event.endedAt() != null) {
                java.time.LocalDateTime endedAt = java.time.LocalDateTime.ofInstant(event.endedAt(),
                        com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser.SERVER_ZONE);
                delegations = delegations.stream()
                        .filter(d -> d.getCreatedAt() == null || !d.getCreatedAt().isAfter(endedAt))
                        .toList();
            }
            for (ScheduleDelegationEntity delegation : delegations) {
                delegationService.cancelOnMemberLeft(delegation, event.userId());
            }
            if (!delegations.isEmpty()) {
                log.info("退会連動 スケジュール代理取消: userId={}, scopeType={}, scopeId={}, 件数={}",
                        event.userId(), event.scopeType(), event.scopeId(), delegations.size());
            }
        } catch (Exception ex) {
            log.warn("MembershipEndedEvent スケジュール代理取消失敗: userId={}, scopeType={}, scopeId={}, error={}",
                    event.userId(), event.scopeType(), event.scopeId(), ex.getMessage(), ex);
        }
    }
}
