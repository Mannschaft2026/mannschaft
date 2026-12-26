package com.mannschaft.app.reservation.event;

import java.util.List;
import java.util.UUID;

/**
 * 予約枠テンプレの担当者が担当スタッフになれないことを、チームの管理者へ知らせるイベント（CMP-261216-1048 PR-3）。
 *
 * <p>枠の生成の入口で検知し、通知済みの列（{@code staff_warning_notified_at}）を確保できたテンプレが 1 件以上あるときだけ、
 * 確保と同じトランザクションで発行する。宛先は発行側（生成のスレッド）で解決済みで、リスナーは解決し直さない。</p>
 *
 * @param teamId             チーム ID
 * @param recipientIds       宛先（在籍中の ADMIN と、MANAGE_RESERVATIONS を持つ在籍中の DEPUTY_ADMIN）
 * @param claimedTemplateIds 今回確保できたテンプレの ID（本文の件数はこの件数）
 */
public record ReservationTemplateStaffUnassignableEvent(Long teamId, List<Long> recipientIds,
                                                        List<UUID> claimedTemplateIds) {

    public ReservationTemplateStaffUnassignableEvent {
        recipientIds = List.copyOf(recipientIds);
        claimedTemplateIds = List.copyOf(claimedTemplateIds);
    }
}
