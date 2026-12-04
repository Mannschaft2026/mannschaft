package com.mannschaft.app.social.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.mannschaft.app.common.ApiResponse;
import io.swagger.v3.oas.annotations.media.Schema;

import java.time.LocalDateTime;

/** ペア競合で確定しなかった操作の再送案内。 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record FollowTeamWaitingResponse(
        @Schema(types = "null", requiredMode = Schema.RequiredMode.REQUIRED) Long followId,
        long followerTeamId,
        long followedTeamId,
        boolean mutual,
        @Schema(types = "null") Long teamFriendId,
        @Schema(types = "null") LocalDateTime establishedAt,
        @Schema(types = "null") Boolean isPublic,
        @Schema(types = "null", requiredMode = Schema.RequiredMode.REQUIRED) LocalDateTime createdAt,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) int retryAfterSeconds) {

    /** HTTP 202 のデータ型。 */
    @Schema(name = "FollowTeamWaitingApiResponse")
    public static final class Waiting extends ApiResponse<FollowTeamWaitingResponse> {
        public Waiting(FollowTeamWaitingResponse data) {
            super(data);
        }
    }

    public static FollowTeamWaitingResponse from(FollowTeamResponse response) {
        return new FollowTeamWaitingResponse(null, response.getFollowerTeamId(), response.getFollowedTeamId(),
                false, null, null, null, null, response.getRetryAfterSeconds());
    }
}
