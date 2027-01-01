package com.mannschaft.app.admin.dto;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

import java.time.Instant;

/**
 * まもなく始まるメンテナンスの予告DTO（公開）。内部 ID と作成者は持たない。
 */
@Getter
@RequiredArgsConstructor
public class PublicMaintenanceNoticeResponse {

    private final String title;
    private final String message;
    private final Instant startsAt;
    private final Instant endsAt;
    private final String mode;
}
