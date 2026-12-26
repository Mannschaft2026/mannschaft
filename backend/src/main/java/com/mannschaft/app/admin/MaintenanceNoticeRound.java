package com.mannschaft.app.admin;

import com.mannschaft.app.notification.fanout.FanoutMessageKind;

/**
 * メンテナンスの事前通知を送る回（CMP-261224-2207 第4陣）。
 *
 * <p>文言は回とモードの組ごとに {@link FanoutMessageKind} へ置く。引数は予定の題名だけで、
 * 日時と運営の本文は渡さない。骨格のみ（実装前）。</p>
 */
public enum MaintenanceNoticeRound {
    /** 登録時（予定ごとに1回）。 */
    REGISTERED,
    /** 開始の24時間前。 */
    DAY_BEFORE,
    /** 開始の1時間前。 */
    HOUR_BEFORE;

    /** この回を、そのモードの予定について知らせる文言の種別。 */
    public FanoutMessageKind messageKind(MaintenanceMode mode) {
        throw new UnsupportedOperationException("未実装: CMP-261224-2207 第4陣");
    }
}
