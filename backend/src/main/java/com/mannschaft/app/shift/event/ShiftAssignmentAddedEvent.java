package com.mannschaft.app.shift.event;

import com.mannschaft.app.common.event.BaseEvent;
import lombok.Getter;

import java.util.List;

/**
 * 公開済みのシフト表で、シフト枠に割当が追加されたことを表すイベント（CMP-261203-1214）。
 *
 * <p>{@link ShiftAssignmentRemovedEvent} の対。<b>シフト表が PUBLISHED のときだけ</b>発行する
 * （下書き・調整中の割当は公開時の {@code ShiftPublishedEvent} が ToDo を作るので、ここでは作らない・通知しない）。
 * 発行元は割当を増やす全経路（差分割当・枠間移動の移動先・枠更新の置換・交代承認の受諾者・自動割当の確定）。
 * 割当を増やす TX の中で発行し、{@code AFTER_COMMIT} で購読して、個人 ToDo の作成（または取消の開き直し）と
 * 本人への通知を行う。</p>
 */
@Getter
public class ShiftAssignmentAddedEvent extends BaseEvent {

    private final Long scheduleId;
    private final Long teamId;
    private final Long slotId;
    /** 割当を追加されたユーザー（重複なし）。 */
    private final List<Long> userIds;
    /** 操作者のユーザーID（自動処理では null）。 */
    private final Long actorUserId;

    public ShiftAssignmentAddedEvent(Long scheduleId, Long teamId, Long slotId, List<Long> userIds,
                                     Long actorUserId) {
        super();
        this.scheduleId = scheduleId;
        this.teamId = teamId;
        this.slotId = slotId;
        this.userIds = List.copyOf(userIds);
        this.actorUserId = actorUserId;
    }
}
