package com.mannschaft.app.shiftbudget;

/**
 * F08.7 シフト予算消化記録のキャンセル理由。
 *
 * <p>設計書 F08.7 (v1.2) §5.3 / §11 / §11.1 に準拠。
 * {@link ShiftBudgetConsumptionStatus#CANCELLED} 遷移時に必須セットする。</p>
 */
public enum ShiftBudgetCancelReason {

    /**
     * シフト全体が論理削除された。
     *
     * <p>{@link #SHIFT_ARCHIVED}・{@link #SHIFT_UNPUBLISHED} との区別を導入する前（CMP-261021-0654）の行は、
     * アーカイブ・公開取消による取消もこの値を持つ（過去の行は書き換えない）。</p>
     */
    SHIFT_DELETED,

    /** シフトがアーカイブされた（取消処理が親を読んだ時点の状態。CMP-261021-0654） */
    SHIFT_ARCHIVED,

    /** シフトが公開中でなくなった（調整中・希望収集中・下書き。取消処理が親を読んだ時点の状態。CMP-261021-0654） */
    SHIFT_UNPUBLISHED,

    /** 個別スロットが削除された */
    SLOT_REMOVED,

    /** スロットの assigned_user_ids からユーザーが外された */
    USER_UNASSIGNED,

    /** 管理者による手動キャンセル（経理判断。会計未計上の確定済み消化の解除にも使う。CMP-260910-1558） */
    MANUAL_REVERSE,

    /** シフトの取消→再公開で旧 PLANNED が CANCELLED 化された */
    RE_PUBLISHED,

    /** 月次締め後の遅延キャンセル（取消仕訳パターン） */
    POST_CLOSE_REVERSE,

    /** 勤務枠の日付が締め済み期間へ移動した（CMP-260909-2152。未計上候補として見える） */
    SLOT_MOVED_TO_CLOSED_PERIOD,

    /** 勤務枠の日付が割当範囲外へ移動した（CMP-260909-2152。失敗イベントを残す） */
    SLOT_MOVED_OUT_OF_ALLOCATION
}
