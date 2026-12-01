package com.mannschaft.app.activity.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

/**
 * 活動統計のスコープ別設定の更新リクエスト（F06.4 §15.3）。新規作成時の {@code version} は null。
 */
@Getter
@RequiredArgsConstructor
public class UpdateActivityStatsSettingsRequest {

    @NotNull
    private final Boolean topParticipantsVisibleToMembers;

    @Schema(types = {"integer", "null"}, format = "int64", description = "読み取った版。設定行が未作成（新規作成）なら null")
    private final Long version;
}
