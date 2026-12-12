package com.mannschaft.app.membership.event;

import java.time.LocalDateTime;
import java.util.Objects;

/**
 * ロール変更に伴う在籍の区分の付け替えで、旧在籍を {@code leave_reason=TRANSFER} で終えたことを表すイベント
 * （CMP-261124-0159 PR-RC・F00.5 EC-10）。
 *
 * <p>membership ドメインの内部イベント。購読側 {@link MembershipRoleKindTransferredPositionListener} が、同じ
 * トランザクションの中で旧在籍に紐づく現役の役職を離任させる（退出 {@code MembershipService#leave} の自動離任と同じ扱い）。
 * 発行元は {@code MembershipService#endForRoleKindChange}。</p>
 *
 * @param membershipId 終えた在籍の ID
 * @param endedAt      在籍を終えた時刻（{@code memberships.left_at} と同じ値。サーバの壁時計）
 */
public record MembershipRoleKindTransferredEvent(Long membershipId, LocalDateTime endedAt) {

    public MembershipRoleKindTransferredEvent {
        Objects.requireNonNull(membershipId, "membershipId must not be null");
        Objects.requireNonNull(endedAt, "endedAt must not be null");
    }
}
