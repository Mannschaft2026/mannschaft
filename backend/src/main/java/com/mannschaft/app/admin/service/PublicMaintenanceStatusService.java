package com.mannschaft.app.admin.service;

import com.mannschaft.app.admin.MaintenanceStatus;
import com.mannschaft.app.admin.dto.PublicMaintenanceNoticeResponse;
import com.mannschaft.app.admin.dto.PublicMaintenanceStatusResponse;
import com.mannschaft.app.admin.entity.MaintenanceScheduleEntity;
import com.mannschaft.app.admin.repository.AdminMaintenanceScheduleRepository;
import com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 画面へ公開するメンテナンスの状態と予告（F10.1）。運営向けの切替メッセージ・予定の内部 ID・作成者は返さない。
 *
 * <p>クラスに {@code @Transactional} を付けない。{@link MaintenanceModeStateHolder} の DB 読み取りが失敗しても
 * 直前の状態で続けるが、外側のトランザクションがあると、その失敗で全体が巻き戻し扱いになり 500 になるため。</p>
 */
@Service
@RequiredArgsConstructor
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
        MaintenanceModeSnapshot current = stateHolder.current();
        LocalDateTime now = LocalDateTime.now(wallClock);
        List<PublicMaintenanceNoticeResponse> upcoming = scheduleRepository
                .findByStatusAndStartsAtBetweenOrderByStartsAtAsc(MaintenanceStatus.SCHEDULED, now, now.plus(NOTICE_WINDOW))
                .stream().map(PublicMaintenanceStatusService::toNotice).toList();
        return new PublicMaintenanceStatusResponse(current.mode().name(), current.endsAt(), upcoming);
    }

    private static PublicMaintenanceNoticeResponse toNotice(MaintenanceScheduleEntity schedule) {
        return new PublicMaintenanceNoticeResponse(schedule.getTitle(), schedule.getMessage(),
                toInstant(schedule.getStartsAt()), toInstant(schedule.getEndsAt()), schedule.getMode().name());
    }

    private static Instant toInstant(LocalDateTime wallTime) {
        return wallTime.atZone(UserZoneLocalDateTimeParser.SERVER_ZONE).toInstant();
    }
}
