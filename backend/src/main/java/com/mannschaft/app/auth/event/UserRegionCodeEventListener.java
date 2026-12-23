package com.mannschaft.app.auth.event;

import com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode;
import com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy;
import com.mannschaft.app.auth.service.UserRegionCodeService;
import com.mannschaft.app.auth.service.UserRegionCodeTxService;
import com.mannschaft.app.weather.event.UserPostalCodeUpdatedEvent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.List;

/**
 * {@link UserPostalCodeUpdatedEvent} を受けて users の地域4列（prefecture_code / city_code とその hash）を
 * 郵便番号から割り出し直すリスナー（CMP-261216-1824）。
 *
 * <p>発行元のコミット後に動き、読み書きは {@link UserRegionCodeTxService} の独立トランザクション
 * （REQUIRES_NEW）で行う。天気の {@code WeatherLocationEventListener} とは独立。失敗してもプロフィール更新・
 * 登録は成功のまま（WARN でログに残し、{@code UserRegionCodeBackfillBatchService} で回復する）。
 * トランザクションを本メソッドに張らないのは、コミット時の失敗まで捕捉してログに残すため。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class UserRegionCodeEventListener {

    private final UserRegionCodeService userRegionCodeService;

    /**
     * 郵便番号・国・locale の変更を受けて地域4列を更新する。
     *
     * @param event 郵便番号更新イベント
     */
    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "対応する gate_key が無く停止条件を宣言できないため常時実行する。郵便番号更新に伴う広告地域コードの再計算。機能単位の閉栓が要るようになった時点で gate_key の発行から検討すること")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void handlePostalCodeUpdated(UserPostalCodeUpdatedEvent event) {
        Long userId = event.getUserId();
        try {
            userRegionCodeService.recompute(List.of(userId));
        } catch (Exception e) {
            log.warn("地域コードの更新に失敗（user-region-code-backfill で回復する）: userId={}, error={}",
                    userId, e.getMessage(), e);
        }
    }
}
