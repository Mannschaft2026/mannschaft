package com.mannschaft.app.admin.dto;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

/**
 * 稼働モードの即時切替リクエストDTO。
 */
@Getter
@RequiredArgsConstructor
public class UpdateMaintenanceModeRequest {

    /** 切替先（NORMAL / READ_ONLY / MAINTENANCE）。TODO: null・空・未知の値を 400 にする検証は未実装。 */
    private final String mode;

    private final String message;
}
