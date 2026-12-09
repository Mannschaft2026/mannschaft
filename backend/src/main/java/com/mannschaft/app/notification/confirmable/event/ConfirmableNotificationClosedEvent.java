package com.mannschaft.app.notification.confirmable.event;

import com.mannschaft.app.common.event.BaseEvent;
import com.mannschaft.app.notification.confirmable.entity.ConfirmableNotificationStatus;
import lombok.Getter;

/**
 * F04.9 確認通知が取り消し（CANCELLED）・期限切れ（EXPIRED）で閉じたことを表すイベント（CMP-261002-1602 マスター裁定）。
 *
 * <p>取り消し（{@code ConfirmableNotificationConfirmService#cancel}）と期限切れ
 * （{@code ConfirmableNotificationExpiryBatchService#expireOneWithLock}）が、状態を変えたトランザクションの中で発行する。
 * {@link ConfirmableNotificationClosedReadListener} が同期で受け、全受信者のベルの通知の行を既読にする。</p>
 */
@Getter
public class ConfirmableNotificationClosedEvent extends BaseEvent {

    /** 閉じた確認通知ID（親） */
    private final Long confirmableNotificationId;

    /** 閉じた後の状態（CANCELLED / EXPIRED） */
    private final ConfirmableNotificationStatus status;

    public ConfirmableNotificationClosedEvent(Long confirmableNotificationId, ConfirmableNotificationStatus status) {
        super();
        this.confirmableNotificationId = confirmableNotificationId;
        this.status = status;
    }
}
