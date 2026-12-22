package com.mannschaft.app.cms.dto;

import java.time.OffsetDateTime;

/**
 * ブログ記事のプレビュー閲覧（ログイン不要）の応答 DTO（CMP-261202-1736）。
 *
 * <p>リンクを知る外部レビュワー向けに、下書きの内容確認に必要な最小限だけを返す公開用 DTO。
 * {@code body} は生 Markdown で、本文中の r2Key は署名付き URL へ解決済み。ペイウォールでマスクされた場合は null。</p>
 *
 * <h2>Defense in Depth - 禁則フィールド（絶対に含めない）</h2>
 * <ul>
 *   <li>{@code authorId} / {@code userId}（作者の内部 ID）・作者名（未認証閲覧者には開示しない）</li>
 *   <li>{@code rejectionReason} / {@code previewToken} / {@code previewTokenHash} / {@code status}</li>
 *   <li>リアクション・閲覧数・{@code version} / {@code deletedAt}・スコープの内部 ID</li>
 * </ul>
 *
 * @param title     記事タイトル
 * @param body      記事本文（Markdown。マスク時は null）
 * @param expiresAt このリンクの有効期限
 */
public record BlogPreviewResponse(
        String title,
        String body,
        OffsetDateTime expiresAt
) {
}
