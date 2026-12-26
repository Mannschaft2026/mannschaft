package com.mannschaft.app.publicview.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.time.OffsetDateTime;

/**
 * F19.1 Phase 6-B: 公開投稿コメントレスポンス DTO。
 *
 * <p>設計書: docs/features/F19.1_public_pages_identity_disclosure.md §6.7 Phase 6-B</p>
 *
 * <p><strong>PII 抑制</strong>: メールアドレス・本名（DISPLAY_NAME モード時）などの
 * 個人情報は含まない。表示名（{@code authorDisplayName}）のみ公開する。</p>
 *
 * <p><strong>作者の生 ID を返さない</strong>（CMP-261218-1621、F19.1 §6.3）: 退会者を含む全作者について
 * ユーザー ID を載せない（退会前後の投稿の相関を断つ）。閲覧者が投稿者本人かどうかはサーバで計算した
 * {@code mine} で返す。</p>
 *
 * @param commentId         コメント UUID（文字列形式）
 * @param authorDisplayName 投稿者の表示名（退会者は閲覧言語に応じた匿名表示）
 * @param content           コメント本文
 * @param createdAt         作成日時
 * @param mine              閲覧者が有効な投稿者本人なら true（未ログイン・他人・退会者の投稿は false）
 */
@Schema(description = "公開投稿コメント。作者のユーザー ID は含まない（本人判定は mine）。")
public record PublicPostCommentResponse(
        @Schema(description = "コメント UUID", requiredMode = Schema.RequiredMode.REQUIRED)
        String commentId,
        @Schema(description = "投稿者の表示名（退会者は閲覧言語に応じた匿名表示）", requiredMode = Schema.RequiredMode.REQUIRED)
        String authorDisplayName,
        @Schema(description = "コメント本文", requiredMode = Schema.RequiredMode.REQUIRED)
        String content,
        @Schema(description = "作成日時", requiredMode = Schema.RequiredMode.REQUIRED)
        OffsetDateTime createdAt,
        @Schema(description = "閲覧者が有効な（退会していない）投稿者本人なら true。未ログイン・他人・退会者の投稿は false",
                requiredMode = Schema.RequiredMode.REQUIRED)
        boolean mine
) {
}
