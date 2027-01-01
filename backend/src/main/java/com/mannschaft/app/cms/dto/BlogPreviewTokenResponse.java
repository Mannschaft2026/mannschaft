package com.mannschaft.app.cms.dto;

import java.time.OffsetDateTime;

/**
 * ブログ記事のプレビュートークン発行レスポンス（CMP-261202-1736）。
 *
 * <p>平文トークンを返せるのはこの応答の1回だけ。DB にはハッシュしか残らないため、
 * 画面を閉じた後に同じリンクを再表示することはできない（必要なら再発行する。再発行で旧トークンは失効する）。</p>
 *
 * @param postId       対象記事 ID
 * @param previewToken 平文トークン（base64url・43 文字）。ログに出さないこと
 * @param previewUrl   レビュワーに渡す閲覧 URL（ログイン不要）
 * @param expiresAt    有効期限（発行から 24 時間）
 * @param version      発行後の記事の version（楽観ロック用。編集画面が次の保存・自動保存へ送る。CMP-261230-1201）
 */
public record BlogPreviewTokenResponse(
        Long postId,
        String previewToken,
        String previewUrl,
        OffsetDateTime expiresAt,
        Integer version
) {

    /** 平文を含むためログ・例外メッセージに載らないよう、toString では伏せる。 */
    @Override
    public String toString() {
        return "BlogPreviewTokenResponse[postId=" + postId + ", previewToken=****, expiresAt=" + expiresAt
                + ", version=" + version + "]";
    }
}
