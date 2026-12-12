package com.mannschaft.app.team.event;

import java.util.List;
import java.util.Objects;

/**
 * チームの公開範囲を「メンバー限定」へ変え、サポーター・ゲストを外したことを知らせるイベント
 * （CMP-261124-0159・F01.2 03「非公開化フロー」手順 6）。
 *
 * <p>{@code TeamVisibilityTransitionFacade} が遷移のトランザクションの中で 1 件だけ発行する（外した人が 0 人でも発行する。
 * WebSocket の既存購読の再認可など、遷移そのものを契機にする後始末の入口。F00 §20.5.5）。購読側は
 * {@code AFTER_COMMIT} で受ける（ロールバックしたら届かない）。外した利用者へ 1 人 1 通の通知を作る
 * notification ドメインのリスナーが受信者本人のスコープで通知を保存する（F00 §20.3.1 の読み出し時の除外の対象にしない）。</p>
 *
 * @param teamId                  チーム ID
 * @param teamSlug                チームの slug（通知の遷移先 {@code /teams/{slug}}）
 * @param teamName                チーム名（通知の題名）
 * @param actorUserId             公開範囲を変えた管理者の user_id
 * @param removedSupporterUserIds 外したサポーターの user_id
 * @param removedGuestUserIds     外したゲストの user_id
 */
public record TeamMembersOnlyTransitionedEvent(
        Long teamId,
        String teamSlug,
        String teamName,
        Long actorUserId,
        List<Long> removedSupporterUserIds,
        List<Long> removedGuestUserIds
) {

    public TeamMembersOnlyTransitionedEvent {
        Objects.requireNonNull(teamId, "teamId must not be null");
        Objects.requireNonNull(teamSlug, "teamSlug must not be null");
        removedSupporterUserIds = List.copyOf(Objects.requireNonNull(removedSupporterUserIds));
        removedGuestUserIds = List.copyOf(Objects.requireNonNull(removedGuestUserIds));
    }
}
