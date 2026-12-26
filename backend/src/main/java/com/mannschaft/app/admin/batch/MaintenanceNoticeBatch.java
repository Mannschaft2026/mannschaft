package com.mannschaft.app.admin.batch;

import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import java.time.Clock;

/**
 * メンテナンスの事前通知を1分周期で拾い、fan-out ジョブに登録する（CMP-261224-2207 第4陣）。
 *
 * <p>骨格のみ（実装前）。実装では {@code @BatchEndpoint(name = "maintenance-notice")}・
 * {@code @BackgroundFeaturePolicy}・{@code @Scheduled}・{@code @SchedulerLock} を付ける。
 * ここで行うのはジョブの登録だけで、配信は fan-out の Worker が担う。予定の登録・変更・自動遷移とは
 * 別の取引で登録し、失敗した回は次の周期でやり直す。</p>
 */
@Component
@RequiredArgsConstructor
public class MaintenanceNoticeBatch {

    /** 通知種別。運営からの通知と同じ扱い（利用者が種別の設定で配信を切れる）。 */
    public static final String NOTIFICATION_TYPE = "SYSTEM_NOTICE";

    /** fan-out ジョブと通知行の {@code source_type}。{@code source_id} は予定の ID。 */
    public static final String SOURCE_TYPE = "MAINTENANCE_SCHEDULE";

    /** 予定の日時は JST の壁時計で保持されるため、壁時計で比べる。「いま」はここからだけ得る。 */
    @Qualifier("wallClock")
    private final Clock wallClock;

    /**
     * 送るべき回を登録し、新しく登録した件数を返す。分散ロックで動かなかった回は null になる。
     *
     * @throws IllegalStateException 新しく失敗し始めた回がある（失敗し続けている間は投げない）
     */
    public Integer runBatch() {
        throw new UnsupportedOperationException("未実装: CMP-261224-2207 第4陣");
    }
}
