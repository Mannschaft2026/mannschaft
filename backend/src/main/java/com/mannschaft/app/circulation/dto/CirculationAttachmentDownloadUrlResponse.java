package com.mannschaft.app.circulation.dto;

/**
 * CMP-261225-1536: 回覧添付ファイルのダウンロード URL レスポンス DTO。
 *
 * @param downloadUrl      署名付きダウンロード URL（保存名は添付の元の名前）
 * @param expiresInSeconds URL 有効期限（秒）
 */
public record CirculationAttachmentDownloadUrlResponse(
        String downloadUrl,
        Long expiresInSeconds
) {}
