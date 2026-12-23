package com.mannschaft.app.chart.dto;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

/**
 * カルテの担当者候補レスポンスDTO（CMP-261207-0105）。
 *
 * <p>担当者になれる利用者（{@code ScopeContentAccessGate#isActiveTeamStaff} が真の人）の利用者 ID と表示名だけを返す。</p>
 */
@Getter
@RequiredArgsConstructor
public class ChartStaffCandidateResponse {

    private final Long userId;
    private final String displayName;
}
