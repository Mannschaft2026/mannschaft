package com.mannschaft.app.member.dto;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

/**
 * メンバー紹介写真の表示用レスポンスDTO。
 *
 * <p>ストレージの生キーは外部へ出さず、認可済みの短期署名URLだけを返す。</p>
 */
@Getter
@RequiredArgsConstructor
public class MemberProfilePhotoResponse {

    /** 認可済みの短期署名URL。写真未設定または未証明の旧キーでは null。 */
    private final String signedUrl;
}
