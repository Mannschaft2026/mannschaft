package com.mannschaft.app.cms.dto;

/**
 * ブログ投稿の public_visible フラグ切替の応答 DTO。
 *
 * <p>この更新も記事の {@code version} を進めるため、編集画面が次の保存（PUT・自動保存）へ送る version を
 * 取り違えないよう、加算後の値を返す（CMP-261202-1739）。</p>
 *
 * @param publicVisible 更新後のフラグ
 * @param version       更新後の記事の version（楽観ロック用）
 */
public record UpdatePublicVisibleResponse(Boolean publicVisible, Integer version) {
}
