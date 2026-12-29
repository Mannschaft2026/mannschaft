package com.mannschaft.app.circulation.dto;

/**
 * F13 Phase 5-a: 回覧板添付ファイル presign-upload レスポンス DTO。
 *
 * <p>クライアントは {@code uploadUrl} を使って R2 に直接 PUT し、
 * 完了後に {@code fileKey} を {@code addAttachment} API に渡す。</p>
 *
 * @param uploadUrl       R2 Presigned PUT URL
 * @param fileKey         アップロード先の一時キー（tmp/circulation/{scopeType}/{scopeId}/{documentId}/{uuid}）。
 *                        登録（{@code addAttachment}）にそのまま渡す。登録後の添付の fileKey は先頭の {@code tmp/} を除いた確定キー
 * @param expiresInSeconds URL 有効期限（秒）
 */
public record CirculationAttachmentPresignResponse(
        String uploadUrl,
        String fileKey,
        Long expiresInSeconds
) {}
