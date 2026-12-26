package com.mannschaft.app.line.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

/**
 * LINE BOT設定更新リクエスト。Webhook のシークレットは更新できない（LINE に登録済みの URL を保つ）。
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

    /** 省略（null）なら保存済みの値を保つ。 */
    @Size(max = 50)
    private final String botUserId;

    private final Boolean notificationEnabled;
}
