package com.mannschaft.app.budget.dto;

import java.util.List;

/**
 * CMP-260909-2152 締め期間ひとつぶんの「締め後追加で計上済みの勤務」と現在の訂正番号。
 * 未計上の勤務の候補から、生存する ADD のある勤務枠×人を除き、ADD の expected_revision を画面へ渡すための値。
 *
 * @param revision  締め記録の現在の訂正番号（締め記録がまだ無ければ 0）
 * @param slotUsers 生存する ADD（最新の訂正行が CONFIRMED）の勤務枠×人
 */
public record ShiftBudgetAddedSlotUsers(long revision, List<SlotUser> slotUsers) {

    public static final ShiftBudgetAddedSlotUsers EMPTY = new ShiftBudgetAddedSlotUsers(0L, List.of());

    public ShiftBudgetAddedSlotUsers {
        slotUsers = slotUsers == null ? List.of() : List.copyOf(slotUsers);
    }

    /** 勤務枠×人。 */
    public record SlotUser(Long slotId, Long userId) {
    }
}
