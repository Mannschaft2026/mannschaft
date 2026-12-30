package com.mannschaft.app.admin.service;

import com.mannschaft.app.admin.AdminErrorCode;
import com.mannschaft.app.admin.MaintenanceStatus;
import com.mannschaft.app.admin.SystemOperationMode;
import com.mannschaft.app.admin.dto.MaintenanceModeResponse;
import com.mannschaft.app.admin.entity.MaintenanceModeStateEntity;
import com.mannschaft.app.admin.event.MaintenanceModeChangedEvent;
import com.mannschaft.app.admin.repository.AdminMaintenanceScheduleRepository;
import com.mannschaft.app.admin.repository.MaintenanceModeStateRepository;
import com.mannschaft.app.common.BusinessException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Clock;
import java.time.temporal.ChronoUnit;

/**
 * 稼働モードの切替（F10.1）。開始・完了ボタン、即時切替 API、自動遷移のすべてがここを通る。
 *
 * <p>状態の行をロックして切り替える。Valkey の写しの更新と監査ログ {@code MAINTENANCE_MODE_CHANGED} の記録
 * （{@link MaintenanceModeChangedEvent} を auth の監査リスナーが受ける）はコミット後に行い、切替が失敗したときに
 * 何も残さない。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class MaintenanceModeSwitchService {

    private final MaintenanceModeStateRepository stateRepository;
    private final AdminMaintenanceScheduleRepository scheduleRepository;
    private final MaintenanceModeStateHolder stateHolder;
    private final ApplicationEventPublisher eventPublisher;
    private final Clock clock;

    /** 現在の状態を DB から返す。 */
    public MaintenanceModeResponse getState() {
        return stateRepository.findSingleton().map(MaintenanceModeSwitchService::toResponse)
                .orElseThrow(MaintenanceModeSwitchService::stateRowMissing);
    }

    /**
     * 状態の行をロックし、現在の稼働モードを返す。予定を読み書きする取引は、予定を読む前に必ずこれを呼ぶ。
     *
     * <p>予定の操作・切替・自動遷移をここで直列化する。先に予定を読むと、REPEATABLE READ の読み取り時点と
     * 永続化コンテキストのために、ロックを得た後も古い内容で判断してしまう。</p>
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public SystemOperationMode lockMode() {
        return lockState().getMode();
    }

    /**
     * 運営者が即時に切り替える。現在と同じモードなら何もしない（監査ログも増やさない）。
     *
     * <p>予定の実施中に別のモードへ変えるときは、モードだけを変えて由来の予定を残す（予定の完了で通常へ戻す）。
     * 通常へ戻すときは、由来の予定も完了にする（期間内に自動で再び始まらないように）。</p>
     *
     * @param mode    切替先
     * @param message 任意のメッセージ（運営向け。公開 API には出さない）
     * @param actorId 実行した運営者
     */
    @Transactional
    @CacheEvict(value = "maintenanceSchedules", allEntries = true)
    public MaintenanceModeResponse switchMode(SystemOperationMode mode, String message, Long actorId) {
        MaintenanceModeStateEntity state = lockState();
        if (state.getMode() != mode) {
            Long scheduleId = state.getScheduleId();
            if (mode == SystemOperationMode.NORMAL && scheduleId != null) {
                completeOrigin(scheduleId);
                scheduleId = null;
            }
            change(state, mode, scheduleId, message, actorId);
        }
        return toResponse(state);
    }

    /**
     * 予定の開始に合わせて、その予定のモードへ切り替える。{@code actorId} は自動遷移では null。
     *
     * <p>通常稼働でないとき（別の予定の実施中・即時切替中）は、その停止を上書きしないよう拒否する。</p>
     */
    @Transactional
    public void startSchedule(Long scheduleId, SystemOperationMode mode, Long actorId) {
        MaintenanceModeStateEntity state = lockState();
        if (state.getMode() != SystemOperationMode.NORMAL) {
            throw new BusinessException(AdminErrorCode.MAINTENANCE_ALREADY_IN_EFFECT);
        }
        change(state, mode, scheduleId, null, actorId);
    }

    /**
     * 予定の完了に合わせて、通常稼働へ戻す。{@code actorId} は自動遷移では null。
     *
     * <p>現在の状態がその予定に由来しないとき（別の切替に置き換わっているとき）は変えない。</p>
     */
    @Transactional
    public void finishSchedule(Long scheduleId, Long actorId) {
        MaintenanceModeStateEntity state = lockState();
        if (scheduleId.equals(state.getScheduleId())) {
            change(state, SystemOperationMode.NORMAL, null, null, actorId);
        }
    }

    private void completeOrigin(Long scheduleId) {
        scheduleRepository.findById(scheduleId)
                .filter(schedule -> schedule.getStatus() == MaintenanceStatus.ACTIVE)
                .ifPresent(schedule -> {
                    schedule.changeStatus(MaintenanceStatus.COMPLETED);
                    log.info("通常稼働へ戻したため、実施中の予定を完了: id={}", scheduleId);
                });
    }

    private void change(MaintenanceModeStateEntity state, SystemOperationMode mode, Long scheduleId, String message,
                        Long actorId) {
        SystemOperationMode previous = state.getMode();
        // 列の精度（マイクロ秒）に揃え、応答と後で読む値を一致させる。
        state.change(mode, scheduleId, message, actorId, clock.instant().truncatedTo(ChronoUnit.MICROS));
        MaintenanceModeSnapshot snapshot = stateHolder.snapshotOf(mode, scheduleId);
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                stateHolder.publish(snapshot);
                log.info("稼働モード切替: {} → {}, scheduleId={}, actorId={}", previous, mode, scheduleId, actorId);
            }
        });
        if (previous != mode) {
            eventPublisher.publishEvent(new MaintenanceModeChangedEvent(previous, mode, actorId));
        }
    }

    private MaintenanceModeStateEntity lockState() {
        return stateRepository.lockSingleton().orElseThrow(MaintenanceModeSwitchService::stateRowMissing);
    }

    private static IllegalStateException stateRowMissing() {
        return new IllegalStateException("maintenance_mode_state の行がありません（migration が置く1行が必要です）");
    }

    private static MaintenanceModeResponse toResponse(MaintenanceModeStateEntity state) {
        return new MaintenanceModeResponse(state.getMode().name(), state.getScheduleId(), state.getMessage(),
                state.getChangedBy(), state.getChangedAt());
    }
}
