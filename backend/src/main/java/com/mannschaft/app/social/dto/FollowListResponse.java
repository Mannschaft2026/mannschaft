package com.mannschaft.app.social.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import java.time.LocalDateTime;

/** 関係行と、公開可能な相手側表示情報を返す一覧専用DTO。 */
@Getter
@RequiredArgsConstructor
public class FollowListResponse {
    @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
    private final Long id;
    @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
    private final String followerType;
    @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
    private final Long followerId;
    @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
    private final String followedType;
    @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
    private final Long followedId;
    @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
    private final LocalDateTime createdAt;
    @Schema(requiredMode = Schema.RequiredMode.REQUIRED, types = {"string", "null"})
    private final String displayName;
    @Schema(requiredMode = Schema.RequiredMode.REQUIRED, types = {"string", "null"})
    private final String avatarUrl;
    @Schema(requiredMode = Schema.RequiredMode.REQUIRED, types = {"string", "null"})
    private final String handle;
    @Schema(requiredMode = Schema.RequiredMode.REQUIRED, types = {"string", "null"})
    private final String slug;
}
