package com.mannschaft.app.publicview.service;

import java.time.OffsetDateTime;

/**
 * 公開コメント一覧の内部行（サービス → 応答組み立て）。
 *
 * <p>作者 ID（{@code authorId}）は応答組み立て（{@link PublicPostCommentResponseAssembler}）で表示名の照会と
 * {@code mine} の算出にだけ使い、公開応答 {@link com.mannschaft.app.publicview.dto.PublicPostCommentResponse}
 * には載せない（CMP-261218-1621、F19.1 §6.3）。外部へ直列化しないこと。</p>
 *
 * @param commentId コメント UUID（文字列形式）
 * @param authorId  投稿者ユーザー ID（退会者は孤児 ID のまま。DB の作者列は NULL 化しない）
 * @param content   コメント本文
 * @param createdAt 作成日時
 */
public record PublicPostCommentRow(
        String commentId,
        Long authorId,
        String content,
        OffsetDateTime createdAt
) {
}
