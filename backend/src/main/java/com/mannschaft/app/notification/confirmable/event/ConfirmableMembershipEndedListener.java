package com.mannschaft.app.notification.confirmable.event;

import com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode;
import com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy;
import com.mannschaft.app.membership.ScopeType;
import com.mannschaft.app.membership.event.MembershipEndedEvent;
import com.mannschaft.app.notification.confirmable.service.ConfirmableNotificationMembershipEndedService;
import com.mannschaft.app.organization.service.OrganizationHierarchyService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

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
 * <p><b>上位の組織スコープ</b>（マスター裁定「抜けたら消える」）: 抜けたスコープを含む上位の組織（組織なら祖先、
 * チームなら ACTIVE 所属の組織とその祖先）の ID を、organization ドメインの {@link OrganizationHierarchyService}
 * から ID だけで求めて渡す。この問い合わせは他ドメインへ届くため、tx を持たない本リスナーで行い、notification
 * ドメインの {@code REQUIRES_NEW} の中では行わない（D-3T）。その組織の確認通知を本当に見せなくするかは、
 * 受け取った側が配信と同じ展開で判定する（{@code ConfirmableRecipientReachService}）。</p>
 *
 * <p>後始末が失敗しても脱退自体は確定済みのため巻き戻さない。失敗は ERROR で記録する（握りつぶさない）。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ConfirmableMembershipEndedListener {

    private final ConfirmableNotificationMembershipEndedService membershipEndedService;
    /** CMP-261002-1602: 抜けたスコープを含む上位の組織 ID を求める（organization ドメインの公開窓口・ID のみ）。 */
    private final OrganizationHierarchyService organizationHierarchyService;
    /** 退出後の再加入の確認（CMP-261124-0159）。 */
    private final com.mannschaft.app.common.ScopeContentAccessGate scopeContentAccessGate;

    /**
     * 脱退した本人の、そのスコープの確認通知の受信者行を除外し、ベルの通知の行を消す。
     *
     * @param event メンバーシップ終了イベント
     */
    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "対応する gate_key が無く停止条件を宣言できないため常時実行する。脱退者に旧所属スコープの確認通知を見せない後始末で、停止すると脱退後も確認通知の閲覧・確認ができてしまい、イベントは再生されない")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onMembershipEnded(MembershipEndedEvent event) {
        if (rejoinedSinceEnded(event)) {
            return;
        }
        ScopeType scopeType = switch (event.scopeType()) {
            case TEAM -> ScopeType.TEAM;
            case ORGANIZATION -> ScopeType.ORGANIZATION;
        };
        try {
            membershipEndedService.handleMembershipEnded(event.userId(), scopeType, event.scopeId(),
                    findEnclosingOrganizationIds(scopeType, event.scopeId()));
        } catch (RuntimeException ex) {
            log.error("脱退に伴う確認通知の後始末に失敗: userId={}, scopeType={}, scopeId={}",
                    event.userId(), event.scopeType(), event.scopeId(), ex);
        }
    }

    /**
     * 抜けたスコープを含む上位の組織 ID（抜けたスコープ自身は含めない）。組織なら祖先、チームなら ACTIVE で所属する
     * 組織とその祖先。
     */
    private Set<Long> findEnclosingOrganizationIds(ScopeType scopeType, Long scopeId) {
        List<Long> starts = scopeType == ScopeType.TEAM
                ? organizationHierarchyService.getAnchorOrgIdsByTeamIds(List.of(scopeId))
                : List.of(scopeId);
        Set<Long> enclosing = new HashSet<>();
        if (scopeType == ScopeType.TEAM) {
            enclosing.addAll(starts);
        }
        enclosing.addAll(organizationHierarchyService.getAncestorOrgIdsWithDepth(starts).keySet());
        if (scopeType == ScopeType.ORGANIZATION) {
            // 抜けた組織そのものの確認通知は、従来どおり handleMembershipEnded がスコープ一致で扱う（サイクル時の保険）。
            enclosing.remove(scopeId);
        }
        return enclosing;
    }

    /**
     * 退出の後、この後始末より前に同じスコープへ再加入しているか（CMP-261124-0159）。後始末の直前に
     * 今の在籍を確かめ、再加入していれば再加入後の状態を消さないよう何もしない（非公開化の一括退出は後始末がコミット後に
     * 遅れて届くため、その間の再加入を取り違えない。通常の退会でも同じ）。判定は共通の門（読み取り専用の認可境界）に委ねる。
     */
    private boolean rejoinedSinceEnded(MembershipEndedEvent event) {
        boolean rejoined = scopeContentAccessGate.canAccessScopeContent(
                event.userId(), event.scopeId(), event.scopeType().name());
        if (rejoined) {
            log.info("ConfirmableMembershipEndedListener: 退出後に再加入済みのため後始末を見送る: userId={}, scopeType={}, scopeId={}",
                    event.userId(), event.scopeType(), event.scopeId());
        }
        return rejoined;
    }
}
