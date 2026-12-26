package com.mannschaft.app.safetycheck.dto;

import lombok.Getter;

/** 結果集計の回答 1 件（回答の内容＋回答者の表示名・アバター）。 */
@Getter
public class SafetyCheckResultItemResponse extends SafetyResponseResponse {

    /** 回答者の表示名。利用者が既に存在しないときは空文字。 */
    private final String displayName;

    /** 回答者のアバターの表示用 URL。未設定なら null。 */
    private final String avatarUrl;

    public SafetyCheckResultItemResponse(SafetyResponseResponse response, String displayName, String avatarUrl) {
        super(response.getId(), response.getSafetyCheckId(), response.getUserId(), response.getStatus(),
                response.getMessage(), response.getMessageSource(), response.getGpsShared(),
                response.getGpsLatitude(), response.getGpsLongitude(), response.getRespondedAt());
        this.displayName = displayName;
        this.avatarUrl = avatarUrl;
    }

    public SafetyCheckResultItemResponse withProfile(String displayName, String avatarUrl) {
        return new SafetyCheckResultItemResponse(this, displayName, avatarUrl);
    }
}
