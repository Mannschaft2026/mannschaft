package com.mannschaft.app.schedule.service;

import com.mannschaft.app.schedule.dto.ScheduleWebhookView;
import com.mannschaft.app.schedule.entity.ScheduleEntity;
import com.mannschaft.app.schedule.repository.ScheduleRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Optional;

/**
 * 予定を外部（送信 Webhook）へ知らせるための照会窓口（F09.9）。
 *
 * <p>「外部へ送ってよいか」は予定の公開範囲の意味を知るこのドメインが決め、呼び出し側に判定を持たせない。発行から送信までに
 * 公開範囲が絞られることがあるので、呼び出し側は送る直前に呼ぶこと。閲覧者を取らない内部窓口なので、Controller から
 * 利用者への応答に使ってはならない。</p>
 */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class ScheduleWebhookViewService {

    private final ScheduleRepository scheduleRepository;

    /** 現在の状態で照会する。削除済み・存在しない予定は空。 */
    public Optional<ScheduleWebhookView> findView(Long scheduleId) {
        return scheduleRepository.findById(scheduleId).map(ScheduleWebhookViewService::toView);
    }

    private static ScheduleWebhookView toView(ScheduleEntity schedule) {
        boolean deliverable = schedule.isExternallyShareable();
        return new ScheduleWebhookView(schedule.getId(), schedule.getTeamId(), schedule.getOrganizationId(),
                deliverable, deliverable ? schedule.getTitle() : null);
    }
}
