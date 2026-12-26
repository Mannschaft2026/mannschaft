package com.mannschaft.app.family.dto;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.constraints.NotNull;
import lombok.Getter;

/**
 * コイントス結果のチャット共有リクエストDTO。
 */
@Getter
public class CoinTossShareRequest {

    /** 共有先のチャットチャンネル ID（実行者が参加している、同じチームのチャンネル） */
    @NotNull(message = "共有先のチャンネルを指定してください")
    private final Long channelId;

    @JsonCreator
    public CoinTossShareRequest(@JsonProperty("channelId") Long channelId) {
        this.channelId = channelId;
    }
}
