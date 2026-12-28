package com.mannschaft.app.admin.event;

import com.mannschaft.app.admin.SystemOperationMode;

/**
 * 稼働モードが変わった（F10.1）。コミット後に監査ログへ記録するために発行する。
 *
 * @param from        旧モード
 * @param to          新モード
 * @param actorUserId 切り替えた運営者（自動切替では null）
 */
public record MaintenanceModeChangedEvent(SystemOperationMode from, SystemOperationMode to, Long actorUserId) {
}
