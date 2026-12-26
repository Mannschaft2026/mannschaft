package com.mannschaft.app.admin.dto;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

import java.time.Instant;
import java.util.List;

/**
 * メンテナンスの状態と予告のレスポンスDTO（公開）。
 */
@Getter
@RequiredArgsConstructor
public class PublicMaintenanceStatusResponse {

    private final String mode;

    /** 実施中のメンテナンスの終了予定（無ければ null）。 */
    private final Instant endsAt;

    /** 24時間以内に始まる予定（無ければ空）。 */
    private final List<PublicMaintenanceNoticeResponse> upcoming;
}
