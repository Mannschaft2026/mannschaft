package com.mannschaft.app.common.storage;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

/**
 * 保存名つき署名ダウンロード URL の {@code Content-Disposition} 値を組み立てる唯一の場所（CMP-261225-1536）。
 *
 * <p>{@code filename} は固定の ASCII 名（元の名前に依存しない代替）、元の名前は RFC 5987 の {@code filename*} に入れる。
 * 制御文字と {@code /} {@code \\} は {@code _} に置き換える。名前が {@code null}・空のときは {@code filename*} を付けない。</p>
 */
final class DownloadContentDisposition {

    private static final String FALLBACK = "attachment; filename=\"download\"";

    private DownloadContentDisposition() {
    }

    static String attachment(String fileName) {
        if (fileName == null || fileName.isEmpty()) {
            return FALLBACK;
        }
        StringBuilder safe = new StringBuilder(fileName.length());
        fileName.chars().forEach(c ->
                safe.append(Character.isISOControl(c) || c == '/' || c == '\\' ? '_' : (char) c));
        // URLEncoder はフォーム用なので、空白の + と素通しする * を RFC 5987 の %XX に直す
        String encoded = URLEncoder.encode(safe.toString(), StandardCharsets.UTF_8)
                .replace("+", "%20")
                .replace("*", "%2A");
        return FALLBACK + "; filename*=UTF-8''" + encoded;
    }
}
