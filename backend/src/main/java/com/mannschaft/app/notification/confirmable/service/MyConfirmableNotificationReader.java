package com.mannschaft.app.notification.confirmable.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.NameResolverService;
import com.mannschaft.app.membership.ScopeType;
import com.mannschaft.app.membership.service.MembershipService;
import com.mannschaft.app.notification.confirmable.dto.MyConfirmableNotificationResponse;
import com.mannschaft.app.notification.confirmable.error.ConfirmableNotificationErrorCode;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * F04.9 受信者本人が確認通知 1 件を読む（{@code GET /api/v1/me/confirmable-notifications/{id}}・CMP-261002-1602）。
 *
 * <p>本体（受信者の行での認可・確認通知の読み出し）は確認通知ドメインの tx 本体
 * {@link ConfirmableNotificationQueryService#getForRecipient} が行う。本クラスは<b>トランザクションを持たず</b>、
 * その結果にスコープの表示名を足すだけである。表示名の解決はチーム・組織ドメインのリポジトリへ届くため、
 * 確認通知ドメインの {@code @Transactional} の中では行わない（CLAUDE.md アーキテクチャ思想 5・D-3T）。</p>
 *
 * <p><b>脱退した人（CMP-261002-1602 AC1-11）</b>: スコープが TEAM / ORGANIZATION の通知で、本人がそのスコープを
 * 脱退して今は所属していない（membership ドメインの {@link MembershipService#hasLeftScope}）なら、通知の状態
 * （ACTIVE・取り消し・期限切れ・完了）を問わず、不在 ID と同じ 404 にする。受信者行・確認の記録は書き換えない。
 * ACTIVE の通知は脱退時のリスナーが受信者行を除外するが、その取りこぼしに対する二重の守りも兼ねる。
 * 所属の確認も他ドメインへ届くため、tx を持たない本クラスで行う。</p>
 */
@Service
@RequiredArgsConstructor
public class MyConfirmableNotificationReader {

    private final ConfirmableNotificationQueryService queryService;
    private final NameResolverService nameResolverService;
    private final MembershipService membershipService;

    /**
     * 受信者本人向けの確認通知 1 件を返す。受信者でない人・除外・不在 ID は同じ 404。
     *
     * @param notificationId 確認通知ID（親）
     * @param userId         サーバ側で確定したログインユーザーID
     * @return 受信者向けの応答（スコープ表示名つき。解決できなければ NULL）
     */
    public MyConfirmableNotificationResponse read(Long notificationId, Long userId) {
        MyConfirmableNotificationResponse response = queryService.getForRecipient(notificationId, userId);
        if (hasLeftScope(userId, response.getScopeType(), response.getScopeId())) {
            // 受信者でない場合と同じ 404（同じコード・同じメッセージ）。実在も状態も漏らさない。
            throw new BusinessException(ConfirmableNotificationErrorCode.NOT_FOUND);
        }
        return response.toBuilder()
                .scopeName(resolveScopeName(response.getScopeType(), response.getScopeId()))
                .build();
    }

    /** TEAM / ORGANIZATION のスコープを脱退し、今は所属していないか（それ以外のスコープは対象外）。 */
    private boolean hasLeftScope(Long userId, ScopeType scopeType, Long scopeId) {
        if (scopeType == null || scopeId == null) {
            return false;
        }
        return switch (scopeType) {
            case TEAM -> membershipService.hasLeftScope(
                    userId, com.mannschaft.app.membership.domain.ScopeType.TEAM, scopeId);
            case ORGANIZATION -> membershipService.hasLeftScope(
                    userId, com.mannschaft.app.membership.domain.ScopeType.ORGANIZATION, scopeId);
            default -> false;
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
