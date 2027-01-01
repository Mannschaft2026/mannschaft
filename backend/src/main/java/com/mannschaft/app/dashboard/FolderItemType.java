package com.mannschaft.app.dashboard;

import java.util.Locale;
import java.util.Optional;

/**
 * チャット・連絡先フォルダのアイテム種別。
 */
public enum FolderItemType {
    DM_CHANNEL,
    CONTACT;

    /**
     * リクエストのアイテム種別文字列を解釈する（大文字・小文字は区別しない）。
     * 種別を見て認可を分ける箇所は文字列比較せず、必ずこれを通す。
     *
     * @return 解釈できなければ空（{@code null} も空）
     */
    public static Optional<FolderItemType> parse(String value) {
        if (value == null) {
            return Optional.empty();
        }
        String normalized = value.toUpperCase(Locale.ROOT);
        for (FolderItemType type : values()) {
            if (type.name().equals(normalized)) {
                return Optional.of(type);
            }
        }
        return Optional.empty();
    }
}
