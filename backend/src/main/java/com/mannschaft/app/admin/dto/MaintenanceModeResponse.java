package com.mannschaft.app.admin.dto;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

import java.time.Instant;

/**
 * 現在の稼働モードのレスポンスDTO（SYSTEM_ADMIN 向け）。
 */
@Getter
@RequiredArgsConstructor
public class MaintenanceModeResponse {

    private final String mode;
    private final Long scheduleId;
    private final String message;
    private final Long changedBy;
    private final Instant changedAt;
}
