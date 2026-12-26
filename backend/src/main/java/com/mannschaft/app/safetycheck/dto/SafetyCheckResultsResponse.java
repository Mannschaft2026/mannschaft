package com.mannschaft.app.safetycheck.dto;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

import java.util.List;

/**
 * 安否確認結果集計レスポンスDTO。
 */
@Getter
@RequiredArgsConstructor
public class SafetyCheckResultsResponse {

    private final Long safetyCheckId;
    private final Integer totalTargetCount;
    private final Long respondedCount;
    private final Long safeCount;
    private final Long needSupportCount;
    private final Long otherCount;
    private final Long unrespondedCount;
    private final List<SafetyCheckResultItemResponse> responses;

    /** 回答一覧だけを差し替えた応答を返す。 */
    public SafetyCheckResultsResponse withResponses(List<SafetyCheckResultItemResponse> newResponses) {
        return new SafetyCheckResultsResponse(safetyCheckId, totalTargetCount, respondedCount, safeCount,
                needSupportCount, otherCount, unrespondedCount, newResponses);
    }
}
