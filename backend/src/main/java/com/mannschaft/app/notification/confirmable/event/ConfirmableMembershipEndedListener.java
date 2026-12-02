package com.mannschaft.app.notification.confirmable.event;

import com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode;
import com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy;
import com.mannschaft.app.membership.ScopeType;
import com.mannschaft.app.membership.event.MembershipEndedEvent;
import com.mannschaft.app.notification.confirmable.service.ConfirmableNotificationMembershipEndedService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * F04.9 確認通知: チーム・組織からの脱退（{@link MembershipEndedEvent}）を受け、そのスコープの確認通知を
 * 本人から見えなくする（CMP-261002-1602 AC1-11）。
 *
 * <p>{@link MembershipEndedEvent} は membership ドメインの {@code MembershipService#leave}（自主退会・除名・
 * フォロー解除・退会処理の各経路が集約される窓口）で、{@code left_at} を入れた直後に発行される。
 * 脱退のコミット後（{@code AFTER_COMMIT}）に、notification ドメインの
 * {@link ConfirmableNotificationMembershipEndedService}（{@code REQUIRES_NEW}）へ渡す。ドメインをまたぐのは
 * イベントだけで、membership の表は触らない（CLAUDE.md 原則5）。</p>
 *
 * <p>後始末が失敗しても脱退自体は確定済みのため巻き戻さない。失敗は ERROR で記録する（握りつぶさない）。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ConfirmableMembershipEndedListener {

    private final ConfirmableNotificationMembershipEndedService membershipEndedService;

    /**
     * 脱退した本人の、そのスコープの確認通知の受信者行を除外し、ベルの通知の行を消す。
     *
     * @param event メンバーシップ終了イベント
     */
    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "対応する gate_key が無く停止条件を宣言できないため常時実行する。脱退者に旧所属スコープの確認通知を見せない後始末で、停止すると脱退後も確認通知の閲覧・確認ができてしまい、イベントは再生されない")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onMembershipEnded(MembershipEndedEvent event) {
        ScopeType scopeType = switch (event.scopeType()) {
            case TEAM -> ScopeType.TEAM;
            case ORGANIZATION -> ScopeType.ORGANIZATION;
        };
        try {
            membershipEndedService.handleMembershipEnded(event.userId(), scopeType, event.scopeId());
        } catch (RuntimeException ex) {
            log.error("脱退に伴う確認通知の後始末に失敗: userId={}, scopeType={}, scopeId={}",
                    event.userId(), event.scopeType(), event.scopeId(), ex);
        }
    }
}
