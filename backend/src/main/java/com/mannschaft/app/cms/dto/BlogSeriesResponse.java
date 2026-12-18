package com.mannschaft.app.cms.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

import java.time.LocalDateTime;

/**
 * ブログシリーズレスポンスDTO。
 */
@Getter
@RequiredArgsConstructor
public class BlogSeriesResponse {

    private final Long id;
    private final Long teamId;
    private final Long organizationId;
    private final String name;
    private final String description;
    /** 作成者のユーザー ID。作成者が退会者（受付中・パージ済み・ID 0）の場合は null（旧 ID は返さない）。 */
    @Schema(nullable = true, description = "作成者のユーザー ID。退会者の場合は null")
    private final Long createdBy;
    private final long postCount;
    private final LocalDateTime createdAt;
    private final LocalDateTime updatedAt;
}
