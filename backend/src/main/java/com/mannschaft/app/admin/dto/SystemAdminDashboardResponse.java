package com.mannschaft.app.admin.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

/**
 * システム管理者ダッシュボードレスポンスDTO。
 */
@Getter
@RequiredArgsConstructor
public class SystemAdminDashboardResponse {

    private final Long totalOrganizations;
    private final Long totalTeams;
    private final Long totalUsers;
    private final Long activeUsers;
    /** 未対応の通報件数。通報（moderation）は先行リリースの範囲外の機能のため、範囲外が閉じている間は null（JSON から外す）。 */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private final Long pendingReports;
    private final Long openFeedbacks;
    private final Long activeMaintenances;
}
