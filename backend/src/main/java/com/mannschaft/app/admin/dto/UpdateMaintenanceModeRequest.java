package com.mannschaft.app.admin.dto;

import jakarta.validation.constraints.Size;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

/**
 * 稼働モードの即時切替リクエストDTO。
 */
@Getter
@RequiredArgsConstructor
public class UpdateMaintenanceModeRequest {

    /** 切替先（NORMAL / READ_ONLY / MAINTENANCE）。null・空・未知の値は 400（Controller が変換時に検査する）。 */
    private final String mode;

    /** 運営向けの覚え書き（任意）。公開 API には出さない。 */
    @Size(max = 1000)
    private final String message;
}
