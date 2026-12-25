package com.mannschaft.app.admin.batch;

import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import java.time.Clock;

/**
 * メンテナンス予定の自動開始・自動終了（F10.1・CMP-261224-2207 第2陣）。
 *
 * <p>試練のための骨格で、まだ何も行わず、定期実行もされない。</p>
 */
@Component
@RequiredArgsConstructor
public class MaintenanceModeTransitionBatch {

    /** 予定の日時は JST の壁時計で保持されるため、壁時計で比べる。「いま」はここからだけ得る。 */
    @Qualifier("wallClock")
    private final Clock wallClock;

    /**
     * 時刻に達した予定を開始・終了し、実際に遷移させた件数（取り消した予定を含む）を返す。
     * 見送りと、ほかのサーバーが済ませた分は数えない。
     */
    public Integer runBatch() {
        return 0;
    }
}
