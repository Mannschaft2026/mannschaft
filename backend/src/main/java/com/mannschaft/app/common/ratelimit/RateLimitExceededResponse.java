package com.mannschaft.app.common.ratelimit;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * レート制限の超過（429）の応答本文。{@link AbstractRateLimitFilter} が Controller より前に書き出す
 * {@code {"error":"Too many requests"}} の形を OpenAPI に示すための型（共通の {@code ErrorResponse} とは形が違う）。
 *
 * <p>本文の文字列そのものは {@link #BODY}（フィルタはこれを書き出す）。形と値を一箇所にまとめる。</p>
 *
 * @param error 固定の文言 {@code Too many requests}
 */
@Schema(description = "レート制限の超過（429）の応答本文。共通のレート制限フィルタが返す")
public record RateLimitExceededResponse(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED, example = MESSAGE) String error) {

    /** 429 の本文の文言。 */
    public static final String MESSAGE = "Too many requests";

    /** 429 の本文（JSON）。旧 PublicApiRateLimitFilter と互換。 */
    public static final String BODY = "{\"error\":\"" + MESSAGE + "\"}";
}
