package com.mannschaft.app.admin.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

/**
 * 管理者ダッシュボードレスポンスDTO（チーム/組織管理者向け）。
 */
@Getter
@RequiredArgsConstructor
public class AdminDashboardResponse {

    private final Long totalMembers;
    private final Long activeMembers;
    private final Long pendingFeedbacks;
    /** 未対応の通報件数。通報（moderation）は先行リリースの範囲外の機能のため、範囲外が閉じている間は null（JSON から外す）。 */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private final Long openReports;
    private final Long upcomingSchedules;
}
