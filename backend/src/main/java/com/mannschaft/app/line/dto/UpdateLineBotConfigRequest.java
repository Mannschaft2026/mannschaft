package com.mannschaft.app.line.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

/**
 * LINE BOT設定更新リクエスト。
 */
@Getter
@RequiredArgsConstructor
public class UpdateLineBotConfigRequest {

    @NotBlank
    @Size(max = 100)
    private final String channelId;

    /** 省略・空欄なら保存済みの値を保つ。 */
    private final String channelSecret;

    /** 省略・空欄なら保存済みの値を保つ。 */
    private final String channelAccessToken;

    /** 省略・空欄なら保存済みの値を保つ。 */
    @Size(max = 64)
    private final String webhookSecret;

    /** 省略（null）なら保存済みの値を保つ。 */
    @Size(max = 50)
    private final String botUserId;

    private final Boolean notificationEnabled;
}
