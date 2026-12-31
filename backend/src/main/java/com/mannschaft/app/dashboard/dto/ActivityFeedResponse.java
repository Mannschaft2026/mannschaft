package com.mannschaft.app.dashboard.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

import java.time.LocalDateTime;

/**
 * アクティビティフィードレスポンス。
 */
@Getter
@RequiredArgsConstructor
public class ActivityFeedResponse {

    private final Long id;
    private final String type;
    private final ActorSummary actor;
    private final String scopeType;
    private final Long scopeId;
    private final String scopeName;
    private final String targetType;
    private final Long targetId;
    private final String summary;

    /**
     * F03.18: 変更差分（構造化データ）。SCHEDULE系活動のみ非null、既存種別は常にnull。
     * 発行元（ScheduleService）が未結線のため現時点では常にnull。
     * 構造化 DTO（ScheduleFeedDetail）への参照なので型は参照から決まる。null は nullable で示し、
     * OAS 3.1 では ReferenceNullTypeOpenApiCustomizer が anyOf [参照, null] へそろえる（CMP-261225-2113）。
     */
    @Schema(nullable = true, description = "変更差分（SCHEDULE系のみ非null）")
    private final ScheduleFeedDetail detail;

    private final LocalDateTime createdAt;

    /**
     * アクター（行動者）のサマリー情報。
     */
    @Getter
    @RequiredArgsConstructor
    public static class ActorSummary {
        private final Long id;
        private final String displayName;
        private final String avatarUrl;
    }
}
