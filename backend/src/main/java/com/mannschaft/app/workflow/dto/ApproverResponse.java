package com.mannschaft.app.workflow.dto;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

import java.time.LocalDateTime;

/**
 * 承認者レスポンスDTO。
 */
@Getter
@RequiredArgsConstructor
public class ApproverResponse {

    private final Long id;
    private final Long requestStepId;
    private final Long approverUserId;
    /** 承認者の実名（姓 名）。退会などで解決できないときは null。 */
    private final String approverDisplayName;
    private final String decision;
    private final LocalDateTime decisionAt;
    private final String decisionComment;
    private final Long sealId;
    private final LocalDateTime createdAt;
}
