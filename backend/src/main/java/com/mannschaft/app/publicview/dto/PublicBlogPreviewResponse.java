package com.mannschaft.app.publicview.dto;

import java.time.OffsetDateTime;

/**
 * ブログ記事のプレビュー閲覧（ログイン不要）の応答 DTO（CMP-261202-1736）。
 *
 * <p>リンクを知る外部レビュワー向けに、下書きの内容確認に必要な最小限だけを返す。
 * {@code bodyHtml} は名前に反して生 Markdown であり、本文中の r2Key は署名付き URL へ解決済み
 * （{@link PublicPostDetail} と同じ扱い）。</p>
 *
 * <h2>Defense in Depth - 禁則フィールド（絶対に含めない）</h2>
 * <ul>
 *   <li>{@code authorId} / {@code userId}（作者の内部 ID）</li>
 *   <li>{@code rejectionReason} / {@code previewToken} / {@code previewTokenHash} / {@code status}</li>
 *   <li>リアクション・閲覧数・{@code version} / {@code deletedAt}</li>
 * </ul>
 *
 * @param title     記事タイトル
 * @param bodyHtml  記事本文（ペイウォールでマスクされた場合は null）
 * @param author    段階開示済みの投稿者識別（未認証閲覧者として解決する）
 * @param scope     所属スコープ（チーム / 組織。個人ブログは null）
 * @param expiresAt このリンクの有効期限
 */
public record PublicBlogPreviewResponse(
        String title,
        String bodyHtml,
        PublicAuthorIdentity author,
        PublicScopeRef scope,
        OffsetDateTime expiresAt
) {
}
