package com.mannschaft.app.shift;

/**
 * 重なり割当の一回きり削除（CMP-261125-2115）で、記録表の 1 行（slot, user）をどう扱ったか。
 *
 * <p>マスター裁定 R3: 削除するのは「未来日（slot_date &gt;= 実行日 JST）かつ ARCHIVED 以外のシフト表」だけ。
 * 過去日・ARCHIVED は勤務の実績と予算消化を守るため削除せず、記録だけ残す。</p>
 */
public enum ShiftOverlapPurgeAction {

    /** 割当を外し、関連する後始末まで行った。 */
    PURGED,

    /** 重なりを検出したが削除せず、記録だけ残した（過去日・ARCHIVED）。 */
    RECORDED_ONLY
}
