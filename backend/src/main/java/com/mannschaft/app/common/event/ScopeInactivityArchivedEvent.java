package com.mannschaft.app.common.event;

/** 非活動による休止の監査を、状態変更と同じ取引で確定させる同期イベント。 */
public record ScopeInactivityArchivedEvent(String scopeType, long scopeId) {
}
