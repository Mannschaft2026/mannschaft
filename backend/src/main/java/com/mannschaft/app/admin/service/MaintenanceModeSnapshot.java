package com.mannschaft.app.admin.service;

import com.mannschaft.app.admin.SystemOperationMode;

import java.time.Instant;

/**
 * ある時点の稼働モード。
 *
 * @param mode       稼働モード
 * @param scheduleId 元になった予定（無ければ null）
 * @param endsAt     終了予定の瞬間（予定によらない切替・NORMAL では null）
 */
public record MaintenanceModeSnapshot(SystemOperationMode mode, Long scheduleId, Instant endsAt) {

    /** 通常稼働。 */
    public static final MaintenanceModeSnapshot NORMAL =
            new MaintenanceModeSnapshot(SystemOperationMode.NORMAL, null, null);
}
