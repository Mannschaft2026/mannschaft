package com.mannschaft.app.admin.service;

import com.mannschaft.app.admin.dto.PublicMaintenanceStatusResponse;
import com.mannschaft.app.admin.repository.AdminMaintenanceScheduleRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Duration;

/**
 * 画面へ公開するメンテナンスの状態と予告（F10.1）。
 *
 * <p>TODO: 骨格のみ（CMP-261224-2207 第1陣で実装する）。</p>
 */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class PublicMaintenanceStatusService {

    /** 予告を載せ始める時期（開始までの残り時間）。ちょうどを含む。 */
    public static final Duration NOTICE_WINDOW = Duration.ofHours(24);

    private final MaintenanceModeStateHolder stateHolder;
    private final AdminMaintenanceScheduleRepository scheduleRepository;

    /** 予定の日時は JST の壁時計で保持されるため、壁時計で比べる。 */
    @Qualifier("wallClock")
    private final Clock wallClock;

    /** 現在のモード・終了予定・{@link #NOTICE_WINDOW} 以内に始まる予定を返す。 */
    public PublicMaintenanceStatusResponse getStatus() {
        throw new UnsupportedOperationException("未実装: 公開メンテナンス状態");
    }
}
