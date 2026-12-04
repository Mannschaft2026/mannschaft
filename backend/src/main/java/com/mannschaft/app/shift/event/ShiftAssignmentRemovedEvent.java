package com.mannschaft.app.shift.event;

import com.mannschaft.app.common.event.BaseEvent;
import lombok.Getter;

import java.util.List;

/**
 * シフト枠から実行時に割当が外されたことを表すイベント（CMP-261125-2115・マスター裁定 R4）。
 *
 * <p>発行元は割当解除の入口 4 つ（差分割当の remove・枠間移動の移動元・枠更新の置換で外れた人・交代承認の旧担当）。
 * 割当解除の TX の中で発行し、{@code AFTER_COMMIT} で購読して後始末
 * （PLANNED 予算消化の取消・個人 ToDo の取消）を行う。コミット前に後始末すると、
 * 後でロールバックされた解除の取消だけが残るため。</p>
 */
@Getter
public class ShiftAssignmentRemovedEvent extends BaseEvent {

    private final Long scheduleId;
    private final Long teamId;
    private final Long slotId;
    /** 割当を外されたユーザー（重複なし）。 */
    private final List<Long> userIds;
    /** 操作者のユーザーID。 */
    private final Long actorUserId;

    public ShiftAssignmentRemovedEvent(Long scheduleId, Long teamId, Long slotId, List<Long> userIds,
                                       Long actorUserId) {
        super();
        this.scheduleId = scheduleId;
        this.teamId = teamId;
        this.slotId = slotId;
        this.userIds = List.copyOf(userIds);
        this.actorUserId = actorUserId;
    }
}
