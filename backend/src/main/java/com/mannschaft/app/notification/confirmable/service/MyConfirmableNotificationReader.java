package com.mannschaft.app.notification.confirmable.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.NameResolverService;
import com.mannschaft.app.membership.ScopeType;
import com.mannschaft.app.membership.service.MembershipService;
import com.mannschaft.app.notification.confirmable.dto.MyConfirmableNotificationResponse;
import com.mannschaft.app.notification.confirmable.error.ConfirmableNotificationErrorCode;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * F04.9 受信者本人が確認通知 1 件を読む（{@code GET /api/v1/me/confirmable-notifications/{id}}・CMP-261002-1602）。
 *
 * <p>本体（受信者の行での認可・確認通知の読み出し）は確認通知ドメインの tx 本体
 * {@link ConfirmableNotificationQueryService#getForRecipient} が行う。本クラスは<b>トランザクションを持たず</b>、
 * その結果にスコープの表示名を足すだけである。表示名の解決はチーム・組織ドメインのリポジトリへ届くため、
 * 確認通知ドメインの {@code @Transactional} の中では行わない（CLAUDE.md アーキテクチャ思想 5・D-3T）。</p>
 *
 * <p><b>脱退した人（CMP-261002-1602 AC1-11）</b>: 親のスコープが TEAM / ORGANIZATION のとき、受信者行が届いた
 * 瞬間が、本人がそのスコープを最後に脱退した時刻（membership ドメインの {@link MembershipService#findLastLeftAt}）
 * 以前なら、通知の状態（ACTIVE・取り消し・期限切れ・完了）を問わず不在 ID と同じ 404 にする
 * （{@link #assertNotDeliveredBeforeLeaving}）。脱退した後に正当に届いた受信者行（配下チーム経由の配信・
 * 再加入後の配信）は読める。再加入しても、そのスコープの脱退前に届いた通知は見えないまま。受信者行・確認の記録は書き換えない。
 * 受信者本人の確認（{@code POST .../confirm}）も同じ判定を通す。所属の確認は他ドメインへ届くため、
 * tx を持たない本クラスで行う（D-3T）。</p>
 *
 * <p><b>上位の組織スコープの確認通知</b>: 親のスコープが ORGANIZATION のときは、上の判定に加えて、受信者行が届いた後に
 * 宛先の経路（配下の組織・チーム）を抜け、今は宛先になれない（{@link ConfirmableRecipientReachService}。配信と同じ展開）
 * なら同じ 404 にする（例: 組織の配下のチームにだけいた人が、そのチームを抜けた）。まだ別の経路で宛先になれるなら読める。
 * この判定は「今」の所属・経路で行うため、取り消し・期限切れ・完了の通知（脱退時に受信者行を除外しないもの）は、
 * 再加入して再び宛先になるか、抜けたチームが後で組織から外れて経路でなくなると、再び読める（F04.9「脱退した人の扱い」）。</p>
 */
@Service
@RequiredArgsConstructor
public class MyConfirmableNotificationReader {

    private final ConfirmableNotificationQueryService queryService;
    private final NameResolverService nameResolverService;
    private final MembershipService membershipService;
    /** CMP-261002-1602: 「今も宛先になれるか」の判定（脱退時の後始末と同じもの）。 */
    private final ConfirmableRecipientReachService reachService;
    /** 先行リリース（戦役 CMP-261201-2347 陣 A3-5b）: 範囲外スコープ（委員会）の確認通知を閉鎖中に読ませない・確認させない。 */
    private final com.mannschaft.app.common.featuregate.ExtendedScopeTypeGuard extendedScopeTypeGuard;
    /**
     * CMP-261124-0159 PR-N（F00 §20.3.1・AC-0159-39）: 送り元が非公開チームで本人が正式メンバー以上でない確認通知は、
     * 受信者でない場合と同じ 404（読む・確認するとも）。
     */
    private final com.mannschaft.app.common.ScopeContentAccessGate scopeContentAccessGate;

    /**
     * 受信者本人向けの確認通知 1 件を返す。受信者でない人・除外・不在 ID は同じ 404。
     *
     * @param notificationId 確認通知ID（親）
     * @param userId         サーバ側で確定したログインユーザーID
     * @return 受信者向けの応答（スコープ表示名つき。解決できなければ NULL）
     */
    public MyConfirmableNotificationResponse read(Long notificationId, Long userId) {
        assertNotDeliveredBeforeLeaving(notificationId, userId);
        MyConfirmableNotificationResponse response = queryService.getForRecipient(notificationId, userId);
        return response.toBuilder()
                .scopeName(resolveScopeName(response.getScopeType(), response.getScopeId()))
                .build();
    }

    /**
     * 受信者本人が、脱退より前に届いた確認通知を読む・確認するのを拒む（CMP-261002-1602 AC1-11）。
     *
     * <p>受信者行が届いた瞬間が、親のスコープ（TEAM / ORGANIZATION）を最後に脱退した時刻以前なら、受信者でない場合と
     * 同じ 404（同じコード・同じメッセージ）を投げる。受信者でない・除外・不在も同じ 404。それ以外のスコープ
     * （PLATFORM・COMMITTEE 等）は判定しない。</p>
     *
     * @param notificationId 確認通知ID（親）
     * @param userId         サーバ側で確定したログインユーザーID
     */
    public void assertNotDeliveredBeforeLeaving(Long notificationId, Long userId) {
        ConfirmableNotificationQueryService.RecipientDelivery delivery = queryService
                .findRecipientDelivery(notificationId, userId)
                .orElseThrow(() -> new BusinessException(ConfirmableNotificationErrorCode.NOT_FOUND));
        // 受信者本人（見える人）にだけ、閉鎖中の範囲外スコープ（委員会）は 403 FEATURE_GATE_001（陣 A3-5b）。
        // 受信者でない・除外・不在は上の 404 のまま（実在を漏らさない）。
        // 送り元が非公開チームで本人が正式メンバー以上でないなら、受信者でない場合と同じ 404（CMP-261124-0159 PR-N）。
        // 読む（GET）は閲覧者本人の読み取り＝区分 (a)、確認する（POST）は書き込みの要求なので SYSTEM_ADMIN も免除しない（門が判定）。
        if (delivery.scopeType() == ScopeType.TEAM && delivery.scopeId() != null
                && scopeContentAccessGate.isBeyondTeamContentCapUnlessSystemAdmin(userId, delivery.scopeId(), "TEAM")) {
            throw new BusinessException(ConfirmableNotificationErrorCode.NOT_FOUND);
        }
        extendedScopeTypeGuard.requireInScope(delivery.scopeType());
        com.mannschaft.app.membership.domain.ScopeType membershipScope = toMembershipScope(delivery.scopeType());
        if (membershipScope == null || delivery.scopeId() == null) {
            return;
        }
        Optional<Instant> lastLeftAt = membershipService.findLastLeftAt(userId, membershipScope, delivery.scopeId());
        if (lastLeftAt.isPresent()
                && (delivery.deliveredAt() == null || !delivery.deliveredAt().isAfter(lastLeftAt.get()))) {
            // 受信者でない場合と同じ 404（同じコード・同じメッセージ）。実在も状態も漏らさない。
            throw new BusinessException(ConfirmableNotificationErrorCode.NOT_FOUND);
        }
        if (delivery.scopeType() == ScopeType.ORGANIZATION && isHiddenByLeavingRoute(notificationId, userId,
                delivery.deliveredAt())) {
            throw new BusinessException(ConfirmableNotificationErrorCode.NOT_FOUND);
        }
    }

    /**
     * 組織スコープの確認通知で、届いた後に宛先の経路（配下の組織・チーム）を抜けて、今は宛先になれないかを返す
     * （CMP-261002-1602 マスター裁定「抜けたら消える」）。
     *
     * <p>受信者行が届いた瞬間以降に脱退したスコープ（membership ドメインの {@link MembershipService#findScopesLeftSince}）
     * のどれかが今もこの確認通知の宛先の経路にあり、かつ今は宛先になれない（{@link ConfirmableRecipientReachService}・
     * 配信と同じ展開）なら true。まだ別の経路で宛先になれるなら false。状態（ACTIVE・取り消し・期限切れ・完了）は問わない。</p>
     */
    private boolean isHiddenByLeavingRoute(Long notificationId, Long userId, Instant deliveredAt) {
        List<MembershipService.LeftScope> left = membershipService.findScopesLeftSince(userId, deliveredAt);
        if (left.isEmpty()) {
            return false;
        }
        List<Long> leftOrganizationIds = left.stream()
                .filter(s -> s.scopeType() == com.mannschaft.app.membership.domain.ScopeType.ORGANIZATION)
                .map(MembershipService.LeftScope::scopeId)
                .toList();
        List<Long> leftTeamIds = left.stream()
                .filter(s -> s.scopeType() == com.mannschaft.app.membership.domain.ScopeType.TEAM)
                .map(MembershipService.LeftScope::scopeId)
                .toList();
        return reachService.isHiddenByLeaving(notificationId, userId, leftOrganizationIds, leftTeamIds);
    }

    /** 所属の概念があるスコープ（TEAM / ORGANIZATION）だけを membership のスコープ種別へ写す。 */
    private static com.mannschaft.app.membership.domain.ScopeType toMembershipScope(ScopeType scopeType) {
        if (scopeType == null) {
            return null;
        }
        return switch (scopeType) {
            case TEAM -> com.mannschaft.app.membership.domain.ScopeType.TEAM;
            case ORGANIZATION -> com.mannschaft.app.membership.domain.ScopeType.ORGANIZATION;
            default -> null;
        };
    }

    /** スコープの表示名（チーム・組織のみ解決。解決できなければ NULL）。 */
    private String resolveScopeName(ScopeType scopeType, Long scopeId) {
        if (scopeType == null || scopeId == null) {
            return null;
        }
        return switch (scopeType) {
            case TEAM -> nameResolverService.resolveTeamNames(List.of(scopeId)).get(scopeId);
            case ORGANIZATION -> nameResolverService.resolveOrganizationNames(List.of(scopeId)).get(scopeId);
            default -> null;
        };
    }
}
