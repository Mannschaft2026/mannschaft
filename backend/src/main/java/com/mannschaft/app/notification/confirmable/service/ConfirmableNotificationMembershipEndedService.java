package com.mannschaft.app.notification.confirmable.service;

import com.mannschaft.app.membership.ScopeType;
import com.mannschaft.app.notification.confirmable.entity.ConfirmableNotificationEntity;
import com.mannschaft.app.notification.confirmable.entity.ConfirmableNotificationRecipientEntity;
import com.mannschaft.app.notification.confirmable.repository.ConfirmableNotificationRecipientRepository;
import com.mannschaft.app.notification.confirmable.repository.ConfirmableNotificationRepository;
import com.mannschaft.app.notification.repository.NotificationRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/**
 * F04.9 確認通知: チーム・組織を脱退した人に、そのスコープの確認通知を見せなくする（CMP-261002-1602 AC1-11）。
 *
 * <p>脱退（{@code MembershipEndedEvent}）のコミット後に {@code ConfirmableMembershipEndedListener} から呼ばれ、
 * 新しいトランザクションで次の 2 つを行う。どちらも notification ドメインの表だけを触る（越境しない）。</p>
 * <ol>
 *   <li><b>受信者の行を除外扱いにする</b>: そのスコープの親 ACTIVE の確認通知で、本人の未除外の受信者行に
 *       {@code excluded_at} を入れる。除外済みの行は、受信者の 1 件取得 API・confirm（どちらも不在と同じ 404）、
 *       インボックスの確認必須、要対応のすべてで既存の条件（{@code excluded_at IS NULL}）により弾かれる。
 *       未確認だった場合は親の {@code unconfirmed_count} を 1 減らし、全員確認の条件が揃えば完了にする
 *       （確認と同じ判定。除外した人を待ち続けて完了しない事故を防ぐ）。ロック順序は確認と同じ「親 → 受信者」。
 *       取り消し・期限切れ・完了の親は、記録（誰が確認したか）を書き換えないため触らない。</li>
 *   <li><b>ベルの通知の行を消す</b>: そのスコープの確認通知（状態を問わない）について、本人に届いた通知テーブルの行
 *       （{@code source_type=CONFIRMABLE_NOTIFICATION}・受信者向けの種別）を物理削除する。通知テーブルは
 *       論理削除の仕組みを持たないため、利用者から消す手段は削除（退会時の {@code deleteByUserId} と同じ扱い）。</li>
 * </ol>
 *
 * <p><b>上位の組織スコープの確認通知</b>（CMP-261002-1602 マスター裁定「抜けたら消える」）: 抜けたスコープを含む
 * 上位の組織（呼び出し元のリスナーが organization・team ドメインの Service から ID で求めて渡す）をスコープとする
 * 確認通知も見直す。抜けたスコープがその確認通知の宛先の経路にあり、本人が今は宛先になれない
 * （{@link ConfirmableRecipientReachService#isHiddenByLeaving}。配信と同じ展開）ものだけ、上と同じく受信者の行を
 * 除外し（ACTIVE の親だけ）、ベルの通知の行を消す（状態を問わない）。まだ別の経路（配下の別のチーム等）で宛先に
 * なれるなら何もしない。</p>
 *
 * <p>再加入しても、除外した受信者行と消した通知の行は戻さない（最も素直な実装。再加入後に送られた
 * 確認通知は、配信時の所属判定で通常どおり届く）。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ConfirmableNotificationMembershipEndedService {

    /** ベルの通知の行を消すときに、IN 句へ一度に渡す親 ID の上限（通知基盤の他のチャンクと同じ 500）。 */
    static final int DELETE_ID_CHUNK_SIZE = 500;

    private final ConfirmableNotificationRepository notificationRepository;
    private final ConfirmableNotificationRecipientRepository recipientRepository;
    private final NotificationRepository appNotificationRepository;
    private final ConfirmableRecipientReachService reachService;

    /**
     * 脱退した本人について、指定スコープ（と、それを含む上位の組織スコープ）の確認通知の受信者行を除外し、
     * ベルの通知の行を消す。
     *
     * @param userId                 脱退したユーザー ID
     * @param scopeType              スコープ種別（TEAM / ORGANIZATION）
     * @param scopeId                スコープ ID
     * @param enclosingOrganizationIds 抜けたスコープを含む上位の組織 ID（組織なら祖先、チームなら所属組織とその祖先。
     *                               抜けたスコープ自身は含めない。空でも可）
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void handleMembershipEnded(Long userId, ScopeType scopeType, Long scopeId,
            Collection<Long> enclosingOrganizationIds) {
        int excluded = 0;
        for (Long notificationId
                : recipientRepository.findActiveNotificationIdsNotExcludedForUserInScope(scopeType, scopeId, userId)) {
            if (excludeRecipient(notificationId, userId)) {
                excluded++;
            }
        }

        List<Long> allIds = new ArrayList<>(
                recipientRepository.findNotificationIdsForUserInScope(scopeType, scopeId, userId));

        // 上位の組織スコープの確認通知: 抜けたスコープが宛先の経路にあり、今は宛先になれないものだけ。
        // 宛先の展開は確認通知ごとに違う（ターゲットが通知ごと）ため、1 件ずつ判定する。候補は本人が受信者の、
        // 上位の組織（祖先の数で頭打ち）の確認通知に限る。
        int hiddenUpper = 0;
        if (enclosingOrganizationIds != null && !enclosingOrganizationIds.isEmpty()) {
            List<Long> leftOrganizationIds = scopeType == ScopeType.ORGANIZATION ? List.of(scopeId) : List.of();
            List<Long> leftTeamIds = scopeType == ScopeType.TEAM ? List.of(scopeId) : List.of();
            for (Long notificationId : recipientRepository.findNotificationIdsForUserInScopes(
                    ScopeType.ORGANIZATION, enclosingOrganizationIds, userId)) {
                if (!reachService.isHiddenByLeaving(notificationId, userId, leftOrganizationIds, leftTeamIds)) {
                    continue;
                }
                hiddenUpper++;
                if (excludeRecipient(notificationId, userId)) {
                    excluded++;
                }
                allIds.add(notificationId);
            }
        }

        int deleted = 0;
        // IN 句へ無制限に渡さない（同じスコープの確認通知が多い人でも、引数の数を一定に保つ）。
        for (int from = 0; from < allIds.size(); from += DELETE_ID_CHUNK_SIZE) {
            List<Long> chunk = allIds.subList(from, Math.min(from + DELETE_ID_CHUNK_SIZE, allIds.size()));
            deleted += appNotificationRepository.deleteByUserIdAndSource(
                    userId, ConfirmableNotificationLinks.APP_NOTIFICATION_SOURCE_TYPE, chunk,
                    ConfirmableNotificationLinks.RECIPIENT_NOTIFICATION_TYPES);
        }

        log.info("脱退に伴う確認通知の後始末: userId={}, scopeType={}, scopeId={}, excluded={}, hiddenUpperOrg={}, "
                        + "deletedBellRows={}",
                userId, scopeType, scopeId, excluded, hiddenUpper, deleted);
    }

    /** 親 → 受信者の順にロックし、ACTIVE かつ未除外なら除外する。除外したら true。 */
    private boolean excludeRecipient(Long notificationId, Long userId) {
        ConfirmableNotificationEntity notification = notificationRepository.findByIdForUpdate(notificationId)
                .orElse(null);
        if (notification == null || !notification.isActive()) {
            return false;
        }
        ConfirmableNotificationRecipientEntity recipient =
                recipientRepository.findByNotificationIdAndUserIdForUpdate(notificationId, userId).orElse(null);
        if (recipient == null || recipient.isExcluded()) {
            return false;
        }
        boolean wasUnconfirmed = !Boolean.TRUE.equals(recipient.getIsConfirmed());
        recipient.markExcluded(null);
        recipientRepository.save(recipient);
        if (wasUnconfirmed) {
            notification.decrementUnconfirmedCount();
            if (notification.isReadyToComplete()) {
                notification.complete();
                log.info("確認通知完了（脱退者の除外で全員確認）: notificationId={}", notificationId);
            }
            notificationRepository.save(notification);
        }
        return true;
    }
}
