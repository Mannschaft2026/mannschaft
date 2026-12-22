package com.mannschaft.app.shift;

/**
 * シフト表の状態変更の影響件数を照会する操作（{@code GET .../status-impact?action=}・CMP-261203-1211 PR-2）。
 */
public enum ShiftStatusImpactAction {

    /** アーカイブ（PUBLISHED → ARCHIVED）。 */
    ARCHIVE,

    /** アーカイブ解除（ARCHIVED → PUBLISHED）。 */
    UNARCHIVE
}
