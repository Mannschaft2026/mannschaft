package com.mannschaft.app.knowledgebase.service;

import java.util.Locale;
import java.util.Set;
import java.util.UUID;

/** 題名からの slug の自動採番（F06.5 §3）。 */
final class KbSlugGenerator {

    /** 連番を足しても列の上限（200 字）に収まる長さ。 */
    private static final int MAX_BASE_LENGTH = 180;

    private KbSlugGenerator() {
    }

    /** 題名の英数字をハイフンでつないだ slug。英数字が無い題（日本語だけなど）は乱数にする。 */
    static String baseOf(String title) {
        String base = title.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-");
        base = base.substring(0, Math.min(base.length(), MAX_BASE_LENGTH)).replaceAll("^-+|-+$", "");
        return base.isEmpty() ? UUID.randomUUID().toString().replace("-", "").substring(0, 12) : base;
    }

    /** 使用済みなら {@code -2}, {@code -3} … を付けて空いている slug を返す。 */
    static String unique(String base, Set<String> used) {
        String candidate = base;
        for (int n = 2; used.contains(candidate); n++) {
            candidate = base + "-" + n;
        }
        return candidate;
    }
}
