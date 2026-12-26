package com.mannschaft.app.safetycheck.dto;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

import java.time.LocalDateTime;

/**
 * 安否確認レスポンスDTO。
 */
@Getter
@RequiredArgsConstructor
public class SafetyCheckResponse {

    private final Long id;
    private final String scopeType;
    private final Long scopeId;
    private final String title;
    private final String message;
    private final Boolean isDrill;
    private final String status;
    private final Integer reminderIntervalMinutes;
    private final Integer totalTargetCount;
    private final Long createdBy;
    private final LocalDateTime closedAt;
    private final Long closedBy;
    private final LocalDateTime createdAt;

    /** 回答済みの人数。スコープの ADMIN / DEPUTY_ADMIN にだけ返し、それ以外の閲覧者には null（F03.6）。 */
    private final Long respondedCount;

    /** 閲覧者本人の回答。未回答なら null。 */
    private final MySafetyResponse myResponse;

    /** 閲覧者によって変わる項目を入れた応答を返す。 */
    public SafetyCheckResponse withViewerState(Long newRespondedCount, MySafetyResponse newMyResponse) {
        return new SafetyCheckResponse(id, scopeType, scopeId, title, message, isDrill, status,
                reminderIntervalMinutes, totalTargetCount, createdBy, closedAt, closedBy, createdAt,
                newRespondedCount, newMyResponse);
    }
}
