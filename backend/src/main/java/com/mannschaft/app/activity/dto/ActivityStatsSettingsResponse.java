package com.mannschaft.app.activity.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

/**
 * 活動統計のスコープ別設定（F06.4 §15.3）。行が無いスコープは既定（OFF）で {@code version} は null。
 */
@Getter
@RequiredArgsConstructor
public class ActivityStatsSettingsResponse {

    private final String scopeType;
    private final Long scopeId;
    private final boolean topParticipantsVisibleToMembers;
    @Schema(types = {"integer", "null"}, format = "int64", description = "楽観ロックの版。設定行が未作成なら null")
    private final Long version;
}
