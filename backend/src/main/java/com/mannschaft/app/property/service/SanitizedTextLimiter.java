package com.mannschaft.app.property.service;

import com.mannschaft.app.common.security.HtmlSanitizer;

import java.nio.charset.StandardCharsets;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;

/**
 * サニタイズ後の文字列を DB の列に収める。
 *
 * <p>{@link HtmlSanitizer} は {@code &} を {@code &amp;} などへ伸ばすため、元の値が上限内でも結果が列を超えることがある。
 * 結果を直接切ると実体参照やタグの途中で壊れるので、元の文字列を短くしてサニタイズし直し、収まる長さを探す。
 * 縮めたときは末尾に {@code …} を付ける。</p>
 */
final class SanitizedTextLimiter {

    /** MySQL の TEXT 型の上限（バイト）。 */
    static final int TEXT_MAX_BYTES = 65_535;

    private static final String ELLIPSIS = "…";

    private SanitizedTextLimiter() {
    }

    /** タグを除去し、結果を {@code maxCodePoints} 文字（MySQL の VARCHAR と同じくコードポイント単位）以内に収める。 */
    static String plainTextWithin(String input, int maxCodePoints) {
        return fit(input, HtmlSanitizer::sanitizePlainText,
                s -> s.codePointCount(0, s.length()) <= maxCodePoints);
    }

    /** 基本タグだけを残し、結果を UTF-8 で {@code maxBytes} バイト以内に収める。 */
    static String basicHtmlWithin(String input, int maxBytes) {
        return fit(input, HtmlSanitizer::sanitizeBasic,
                s -> s.getBytes(StandardCharsets.UTF_8).length <= maxBytes);
    }

    private static String fit(String input, UnaryOperator<String> sanitizer, Predicate<String> fits) {
        String full = sanitizer.apply(input);
        if (full == null || fits.test(full)) {
            return full;
        }
        // 収まることを確かめた候補だけを best にする（二分探索）
        String best = ELLIPSIS;
        int low = 0;
        int high = input.codePointCount(0, input.length()) - 1;
        while (low <= high) {
            int mid = (low + high) >>> 1;
            String candidate = sanitizer.apply(input.substring(0, input.offsetByCodePoints(0, mid))) + ELLIPSIS;
            if (fits.test(candidate)) {
                best = candidate;
                low = mid + 1;
            } else {
                high = mid - 1;
            }
        }
        return best;
    }
}
