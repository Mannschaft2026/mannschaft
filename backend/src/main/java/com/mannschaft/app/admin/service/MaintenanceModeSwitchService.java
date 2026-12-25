package com.mannschaft.app.admin.service;

import com.mannschaft.app.admin.SystemOperationMode;
import com.mannschaft.app.admin.dto.MaintenanceModeResponse;
import com.mannschaft.app.admin.repository.MaintenanceModeStateRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 稼働モードの切替（F10.1）。開始・完了ボタン、即時切替 API、自動遷移のすべてがここを通る。
 *
 * <p>状態の行をロックして切り替え、監査ログ {@code MAINTENANCE_MODE_CHANGED} を残し、コミット後に Valkey の写しを更新する。</p>
 *
 * <p>TODO: 骨格のみ（CMP-261224-2207 第1陣で実装する）。</p>
 */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class MaintenanceModeSwitchService {

    private final MaintenanceModeStateRepository stateRepository;

    /** 現在の状態を DB から返す。 */
    public MaintenanceModeResponse getState() {
        throw new UnsupportedOperationException("未実装: 稼働モードの取得");
    }

    /**
     * 運営者が即時に切り替える。現在と同じモードなら何もしない（監査ログも増やさない）。
     *
     * @param mode    切替先
     * @param message 任意のメッセージ
     * @param actorId 実行した運営者
     */
    @Transactional
    public MaintenanceModeResponse switchMode(SystemOperationMode mode, String message, Long actorId) {
        throw new UnsupportedOperationException("未実装: 稼働モードの即時切替");
    }

    /** 予定の開始に合わせて、その予定のモードへ切り替える。{@code actorId} は自動遷移では null。 */
    @Transactional
    public void startSchedule(Long scheduleId, SystemOperationMode mode, Long actorId) {
        throw new UnsupportedOperationException("未実装: 予定の開始による切替");
    }

    /** 予定の完了に合わせて、通常稼働へ戻す。{@code actorId} は自動遷移では null。 */
    @Transactional
    public void finishSchedule(Long scheduleId, Long actorId) {
        throw new UnsupportedOperationException("未実装: 予定の完了による切替");
    }
}
