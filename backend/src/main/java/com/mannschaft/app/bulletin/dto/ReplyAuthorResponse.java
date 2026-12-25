package com.mannschaft.app.bulletin.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Getter;

/** 返信投稿者の表示情報。匿名投稿者のIDと未設定アバターはnullを許容する。 */
@Getter
@AllArgsConstructor
public class ReplyAuthorResponse {
    @Schema(types = {"integer", "null"}, format = "int64")
    private final Long id;
    private final String displayName;
    @Schema(types = {"string", "null"})
    private final String avatarUrl;
    /** 名無しの行は true（id・displayName・avatarUrl はすべて null）。 */
    private final boolean anonymous;

    public ReplyAuthorResponse(Long id, String displayName, String avatarUrl) {
        this(id, displayName, avatarUrl, false);
    }
}
