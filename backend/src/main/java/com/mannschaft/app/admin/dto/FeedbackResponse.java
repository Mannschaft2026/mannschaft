package com.mannschaft.app.admin.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

import java.time.LocalDateTime;

/**
 * フィードバックレスポンスDTO。
 */
@Getter
@RequiredArgsConstructor
public class FeedbackResponse {

    private final Long id;
    private final String scopeType;
    private final Long scopeId;
    private final String category;
    private final String title;
    private final String body;
    private final Boolean isAnonymous;
    /** 投稿者 ID。匿名投稿では投稿者本人への応答も含めて常に null。 */
    @Schema(types = {"integer", "null"}, format = "int64", description = "匿名投稿では常に null")
    private final Long submittedBy;
    private final String status;
    private final String adminResponse;
    private final Long respondedBy;
    private final LocalDateTime respondedAt;
    private final Boolean isPublicResponse;
    private final Long voteCount;
    private final LocalDateTime createdAt;
    private final LocalDateTime updatedAt;
}
