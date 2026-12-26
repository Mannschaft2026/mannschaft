package com.mannschaft.app.workflow.dto;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

import java.time.LocalDateTime;
import java.util.List;

/**
 * ワークフロー申請ステップレスポンスDTO。
 */
@Getter
@RequiredArgsConstructor
public class RequestStepResponse {

    private final Long id;
    private final Long requestId;
    private final Integer stepOrder;
    /** 承認方式（{@code ALL} / {@code ANY}）。提出時の設定で、後からテンプレートを変えても変わらない。 */
    private final String approvalType;
    private final String status;
    private final LocalDateTime completedAt;
    private final LocalDateTime createdAt;
    private final List<ApproverResponse> approvers;
}
