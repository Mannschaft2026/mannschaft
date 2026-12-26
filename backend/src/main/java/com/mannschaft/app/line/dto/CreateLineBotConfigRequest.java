package com.mannschaft.app.line.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

/**
 * LINE BOT設定作成リクエスト。Webhook のシークレットは BE が生成するため受け取らない。
 */
@Getter
@RequiredArgsConstructor
public class CreateLineBotConfigRequest {

    @NotBlank
    @Size(max = 100)
    private final String channelId;

    @NotBlank
    private final String channelSecret;

    @NotBlank
    private final String channelAccessToken;

    @Size(max = 50)
    private final String botUserId;

    private final Boolean notificationEnabled;
}
