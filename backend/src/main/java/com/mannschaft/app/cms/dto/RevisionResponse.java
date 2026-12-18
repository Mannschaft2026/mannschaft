package com.mannschaft.app.cms.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

import java.time.LocalDateTime;

/**
 * ブログ記事リビジョンレスポンスDTO。
 */
@Getter
@RequiredArgsConstructor
public class RevisionResponse {

    private final Long id;
    private final Integer revisionNumber;
    private final String title;
    /** 編集者のユーザー ID。編集者が退会者（受付中・パージ済み・ID 0）の場合は null（旧 ID は返さない）。 */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    @Schema(types = {"integer", "null"}, requiredMode = Schema.RequiredMode.REQUIRED, description = "編集者のユーザー ID。退会者の場合は null")
    private final Long editorId;
    private final String changeSummary;
    private final LocalDateTime createdAt;
}
