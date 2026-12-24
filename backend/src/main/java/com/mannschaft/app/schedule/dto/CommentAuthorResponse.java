package com.mannschaft.app.schedule.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Builder;
import lombok.Getter;

/**
 * F03.16 予定コメントの投稿者情報（設計書 §4.2）。
 *
 * <p>予定のチーム・組織に在籍していない投稿者（脱退・退会など）は {@code anonymous=true} で返り、
 * {@code userId} / {@code displayName} / {@code avatarUrl} はすべて {@code null}
 * （名無しさん CMP-261222-2300）。「名無しさん」の文言は FE が持つ。</p>
 */
@Getter
@Builder
public class CommentAuthorResponse {
    @Schema(description = "名無し（予定のチーム・組織に在籍していない投稿者）なら true")
    private final boolean anonymous;

    @Schema(nullable = true, description = "投稿者のユーザーID。名無しは null")
    private final Long userId;

    @Schema(nullable = true, description = "投稿者の表示名。名無しは null")
    private final String displayName;

    @Schema(nullable = true, description = "アバター画像URL。未設定のユーザーと名無しは null")
    private final String avatarUrl;
}
