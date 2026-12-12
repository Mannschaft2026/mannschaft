package com.mannschaft.app.common.security;

import java.util.List;

/**
 * URL パスに埋め込まれた capability（トークン）を伏せる部品（CMP-261212-1303）。
 *
 * <p>試練段階の空実装。入力をそのまま返す。</p>
 */
public final class CapabilityUrlPaths {

    /** トークンのセグメントを置き換える固定値。 */
    public static final String TOKEN_PLACEHOLDER = "{token}";

    /** 表に無いパスで高エントロピーのセグメントを置き換える固定値。 */
    public static final String REDACTED_PLACEHOLDER = "{redacted}";

    private static final List<String> ROUTE_TEMPLATES = List.of();

    private CapabilityUrlPaths() {
    }

    /** FE のトークンページのルート表。 */
    public static List<String> routeTemplates() {
        return ROUTE_TEMPLATES;
    }

    /**
     * パス中のトークンを伏せる。
     *
     * @param rawPath decode していないパス（{@code null} 許容）
     * @return 伏せた後のパス
     */
    public static String redact(String rawPath) {
        return rawPath;
    }
}
