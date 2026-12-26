package com.mannschaft.app.common.storage.quota.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * ストレージプランの名前と容量の変更（CMP-261224-1648）。料金などの他の項目は受け取らない（送られても無視する）。
 *
 * @param name          プラン名（空白のみは不可。全角空白も空白とみなす）
 * @param includedBytes 無料枠のバイト数（1 以上 {@link #MAX_INCLUDED_BYTES} 以下）
 * @param expectedName          編集を始めたときのプラン名（今の値と違えば 409）
 * @param expectedIncludedBytes 編集を始めたときの無料枠（今の値と違えば 409）
 */
public record UpdateStoragePlanRequest(
        @NotNull @Size(max = 100) @Pattern(regexp = "(?Us).*\\S.*") String name,
        @NotNull @Min(1) @Max(MAX_INCLUDED_BYTES) Long includedBytes,
        @NotNull String expectedName,
        @NotNull Long expectedIncludedBytes
) {

    /**
     * 無料枠の上限 1 PiB。画面（JavaScript の数値）が誤差なく扱える 2^53 より十分に小さく、
     * 使用量との加算や使用率の計算で long があふれない。1 スコープの容量としてこれを超える指定は入力誤りとみなす。
     */
    public static final long MAX_INCLUDED_BYTES = 1L << 50;
}
