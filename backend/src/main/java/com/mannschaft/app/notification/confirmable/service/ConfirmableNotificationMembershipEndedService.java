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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeSet;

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
 * なれるなら何もしない。候補は全履歴ではなく、「親 ACTIVE・未除外の受信者行」と「本人のベルの行が残っている」ものの
 * 和集合に絞る（{@code findUpperOrganizationLeaveCandidates}）。</p>
 *
 * <p><b>処理の順序</b>（検分 中-1）: (1) ロックを取らずに、除外の要る親・ベルの行を消す親をすべて判定する。
 * (2) 除外の要る親だけを、同じスコープと上位の組織を通して ID の昇順で 1 件ずつ「親 → 受信者」とロックし、
 * ロックを取った後に状態・除外を再判定して除外する（親のロックを持ったまま宛先の展開をしない。ロック順が全体で昇順）。
 * (3) ベルの行をまとめて消す。</p>
 *
 * <p>再加入しても、除外した受信者行と消した通知の行は戻さない（最も素直な実装。再加入後に送られた
 * 確認通知は、配信時の所属判定で通常どおり届く）。読むときの扱いは {@code MyConfirmableNotificationReader}
 * と F04.9「脱退した人の扱い」を参照。</p>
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
        handleMembershipEnded(userId, scopeType, scopeId, enclosingOrganizationIds, null);
    }

    /**
     * {@link #handleMembershipEnded(Long, ScopeType, Long, Collection)} の、脱退した瞬間で絞る版（CMP-261124-0159）。
     *
     * <p>抜けたスコープそのものの確認通知は、受信者行が届いた時刻（{@code created_at}）が {@code endedAt} 以前のものだけを
     * 除外し、そのベルの行だけを消す。後始末が遅れて届く間に再加入して届いた通知は残す（読むときの守り
     * {@code MyConfirmableNotificationReader} の「届いた時刻が最後の脱退時刻以前なら隠す」と同じ向き）。{@code endedAt} が
     * null なら従来どおり絞らない。</p>
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void handleMembershipEnded(Long userId, ScopeType scopeType, Long scopeId,
            Collection<Long> enclosingOrganizationIds, java.time.Instant endedAt) {
        java.time.LocalDateTime deliveredUpTo = endedAt == null ? null
                : java.time.LocalDateTime.ofInstant(endedAt,
                        com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser.SERVER_ZONE);
        // 1. 判定（ロックを取らない）。除外の要る親とベルの行を消す親を、先にすべて決める（検分 中-1）。
        //    同じスコープ: 親 ACTIVE・未除外の受信者行は除外、状態を問わずベルの行を消す。
        SortedSet<Long> toExclude = new TreeSet<>(deliveredUpTo == null
                ? recipientRepository.findActiveNotificationIdsNotExcludedForUserInScope(scopeType, scopeId, userId)
                : recipientRepository.findActiveNotificationIdsNotExcludedForUserInScopeDeliveredUpTo(
                        scopeType, scopeId, userId, deliveredUpTo));
        Set<Long> bellIds = new LinkedHashSet<>(deliveredUpTo == null
                ? recipientRepository.findNotificationIdsForUserInScope(scopeType, scopeId, userId)
                : recipientRepository.findNotificationIdsForUserInScopeDeliveredUpTo(
                        scopeType, scopeId, userId, deliveredUpTo));

        // 上位の組織スコープ: 候補は「親 ACTIVE・未除外の受信者行」か「ベルの行が残っている」もの（後始末で何かが
        // 変わり得るものだけ）。そのうち、抜けたスコープが宛先の経路にあり、今は宛先になれないものだけ扱う。
        // 宛先の展開は確認通知ごとに違う（ターゲットが通知ごと）ため、候補 1 件につき SQL 1 本（展開 1 回）で判定する。
        int hiddenUpper = 0;
        if (enclosingOrganizationIds != null && !enclosingOrganizationIds.isEmpty()) {
            List<Long> leftOrganizationIds = scopeType == ScopeType.ORGANIZATION ? List.of(scopeId) : List.of();
            List<Long> leftTeamIds = scopeType == ScopeType.TEAM ? List.of(scopeId) : List.of();
            for (Object[] row : recipientRepository.findUpperOrganizationLeaveCandidates(
                    enclosingOrganizationIds, userId, ConfirmableNotificationLinks.APP_NOTIFICATION_SOURCE_TYPE,
                    ConfirmableNotificationLinks.RECIPIENT_NOTIFICATION_TYPES)) {
                Long notificationId = ((Number) row[0]).longValue();
                if (!reachService.isHiddenByLeaving(notificationId, userId, leftOrganizationIds, leftTeamIds)) {
                    continue;
                }
                hiddenUpper++;
                if (((Number) row[1]).intValue() == 1) {
                    toExclude.add(notificationId);
                }
                bellIds.add(notificationId);
            }
        }

        // 2. 除外が要る親だけを、同じスコープ・上位の組織を通して ID の昇順でロックして処理する
        //    （親 → 受信者の順。ロック中に他の判定をしない）。ロックを取った後に状態・除外を再判定する。
        int excluded = 0;
        for (Long notificationId : toExclude) {
            if (excludeRecipient(notificationId, userId)) {
                excluded++;
            }
        }

        // 3. ベルの通知の行を消す（状態を問わない）。IN 句へ無制限に渡さない（引数の数を一定に保つ）。
        List<Long> allIds = new ArrayList<>(bellIds);
        int deleted = 0;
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
