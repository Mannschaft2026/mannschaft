package com.mannschaft.app.cms.dto;

/**
 * ブログ記事のプレビュートークン無効化の応答 DTO。
 *
 * <p>無効化も記事の {@code version} を進めるため、編集画面が次の保存（PUT・自動保存）へ送る version を
 * 取り違えないよう、加算後の値を返す（CMP-261230-1201）。</p>
 *
 * @param postId  対象記事 ID
 * @param version 無効化後の記事の version（楽観ロック用）
 */
public record BlogPreviewTokenRevokeResponse(Long postId, Integer version) {
}
