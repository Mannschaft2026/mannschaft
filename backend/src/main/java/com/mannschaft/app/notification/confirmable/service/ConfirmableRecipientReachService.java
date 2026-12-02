package com.mannschaft.app.notification.confirmable.service;

import com.mannschaft.app.notification.confirmable.repository.ConfirmableNotificationTargetRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.List;
import java.util.Objects;

/**
 * F04.9 確認通知: 「その人は今も、この確認通知の宛先になれるか」を判定する唯一の場所（CMP-261002-1602）。
 *
 * <p>判定は配信と同じ宛先の展開（{@link ConfirmableNotificationTargetRepository#TARGET_EXPANSION_CTES}）で行う。
 * 宛先ターゲット（{@code confirmable_notification_targets}）を今の所属関係で展開し、本人がそこに入るかを見る。
 * 配信（{@link ConfirmableTargetsFanoutRecipientSource}）と同じ定義・同じ深さ上限・同じ応援者の扱いなので、
 * 「配信なら届くか」と「脱退した後も見せてよいか」がずれない。</p>
 *
 * <p>使うのは次の 2 か所。</p>
 * <ul>
 *   <li>脱退時（{@code ConfirmableNotificationMembershipEndedService}）: 抜けたスコープを含む上位の組織スコープの
 *       確認通知について、宛先になれなくなった人の受信者行を除外し、ベルの通知の行を消す。</li>
 *   <li>読むとき（{@code MyConfirmableNotificationReader}）: 組織スコープの確認通知の詳細 API・confirm で、
 *       届いた後に宛先の経路を抜けて今は宛先になれない人を、不在と同じ 404 にする。</li>
 * </ul>
 *
 * <p>どちらも「脱退したスコープが、その確認通知の宛先の経路だった」ことを条件にする（{@link #isHiddenByLeaving}）。
 * 脱退と関係のない理由（チームが組織から外れた等）で宛先から外れた人は、マスター裁定（抜けたら消える）の範囲外なので
 * 巻き込まない。宛先ターゲットの行を持たない確認通知（受信者を明示した同期送信: 支払い依頼・委員会配布等）は、
 * 展開が空なので経路も空になり、ここでは隠さない（従来どおり、通知のスコープそのものを抜けたときだけ隠れる）。</p>
 *
 * <p>notification ドメインの表と、宛先の展開の SQL（notification ドメインのリポジトリにある配信と同じもの）だけを使う。
 * 他ドメインのリポジトリ・Service は呼ばない（D-3T）。</p>
 */
@Service
@Transactional(readOnly = true)
@RequiredArgsConstructor
public class ConfirmableRecipientReachService {

    /** 配信（{@link ConfirmableTargetsFanoutRecipientSource#MAX_ORG_DESCENDANT_DEPTH}）と同じ組織ツリーの深さ上限。 */
    static final int MAX_ORG_DESCENDANT_DEPTH = ConfirmableTargetsFanoutRecipientSource.MAX_ORG_DESCENDANT_DEPTH;

    /**
     * 純 SUPPORTER を含めるか。確認通知の配信ジョブは常に false（{@code NotificationFanoutJobService
     * #enqueueInCurrentTransaction}・軍議第8版確定稿 §3.2・AC-2）なので、判定も同じ値にする。
     */
    static final boolean INCLUDE_SUPPORTERS = false;

    /** IN 句を空にしないための、実在しない ID（組織・チームの ID は 1 以上）。 */
    private static final List<Long> NO_IDS = List.of(0L);

    private final ConfirmableNotificationTargetRepository targetRepository;

    /**
     * 本人が今も、この確認通知の宛先になれるか（配信と同じ展開で判定する）。
     *
     * @param notificationId 確認通知ID（親）
     * @param userId         判定するユーザーID
     * @return 宛先になれるなら true
     */
    public boolean isCurrentTarget(Long notificationId, Long userId) {
        return targetRepository.countCurrentTargetRecipient(
                notificationId, userId, INCLUDE_SUPPORTERS, MAX_ORG_DESCENDANT_DEPTH) > 0;
    }

    /**
     * 脱退によって、本人にこの確認通知を見せなくするべきかを返す。
     *
     * <p>脱退したスコープ（組織・チーム）のどれかが今もこの確認通知の宛先の経路にあり、かつ本人が今は宛先に
     * なれないなら true。まだ別の経路（配下の別のチーム・組織への直接所属など）で宛先になれるなら false。</p>
     *
     * @param notificationId      確認通知ID（親）
     * @param userId              本人
     * @param leftOrganizationIds 脱退した組織ID（空でも可）
     * @param leftTeamIds         脱退したチームID（空でも可）
     * @return 見せなくするべきなら true
     */
    public boolean isHiddenByLeaving(Long notificationId, Long userId,
            Collection<Long> leftOrganizationIds, Collection<Long> leftTeamIds) {
        List<Long> orgIds = normalize(leftOrganizationIds);
        List<Long> teamIds = normalize(leftTeamIds);
        if (orgIds.isEmpty() && teamIds.isEmpty()) {
            return false;
        }
        long withinReach = targetRepository.countScopesWithinTargetReach(
                notificationId, orgIds.isEmpty() ? NO_IDS : orgIds, teamIds.isEmpty() ? NO_IDS : teamIds,
                MAX_ORG_DESCENDANT_DEPTH);
        if (withinReach == 0) {
            return false;
        }
        return !isCurrentTarget(notificationId, userId);
    }

    private static List<Long> normalize(Collection<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }
        return ids.stream().filter(Objects::nonNull).distinct().toList();
    }
}
