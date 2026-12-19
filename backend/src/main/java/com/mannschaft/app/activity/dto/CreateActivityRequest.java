package com.mannschaft.app.activity.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.Map;

/**
 * 活動記録作成リクエストDTO。
 */
@Getter
@RequiredArgsConstructor
public class CreateActivityRequest {

    @NotNull
    private final Long templateId;

    @NotBlank
    @Size(max = 200)
    private final String title;

    @NotNull
    private final LocalDate activityDate;

    private final LocalTime activityTimeStart;

    private final LocalTime activityTimeEnd;

    @Size(max = 10000)
    private final String description;

    private final Map<String, Object> fieldValues;

    private final String visibility;

    private final List<Long> participantUserIds;

    /**
     * 添付ファイル（F05.5 {@code shared_files.id}）。最大 10 件（F06.4 §attachments）。null 要素・0 以下の ID は 400。
     * 重複・他スコープの検査は Controller 前段の {@code ActivityAttachmentService} が行う（CMP-261201-2347 A4-5）。
     */
    @Size(max = 10)
    private final List<@NotNull @jakarta.validation.constraints.Positive Long> fileIds;

    private final Long scheduleId;

    private final Boolean postToTimeline;
}
