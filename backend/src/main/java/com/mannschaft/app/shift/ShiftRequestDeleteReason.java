package com.mannschaft.app.shift;

/** シフト希望が論理削除された理由。 */
public enum ShiftRequestDeleteReason {
    WITHDRAWN,
    /** シフト管理者がメンバーの希望を削除した（CMP-261204-2259）。本人の取り下げ（{@link #WITHDRAWN}）とは区別する。 */
    ADMIN_DELETED,
    PARENT_DELETED,
    SLOT_DELETED
}
