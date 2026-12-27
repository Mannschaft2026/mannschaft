package com.mannschaft.app.incident;

import com.mannschaft.app.common.EnumInputParser;

/**
 * インシデント・カテゴリ・定期メンテナンスのスコープ種別。
 *
 * <p>API が受け取る {@code scopeType} の検証をここ 1 か所に置く。</p>
 */
public enum IncidentScopeType {

    /** チーム */
    TEAM,

    /** 組織 */
    ORGANIZATION;

    /**
     * リクエスト由来の {@code scopeType} が定義済み（大文字の完全一致）であることを要求する。
     * それ以外（{@code team}・{@code PERSONAL}・空文字・null）は 400（COMMON_001 / fieldErrors）。
     *
     * <p>認可判定は未定義のスコープ種別を扱えない（例外になり 500 になる）ため、必ず認可より前に呼ぶこと。</p>
     */
    public static void requireValid(String scopeType) {
        EnumInputParser.parse(IncidentScopeType.class, scopeType, "scopeType");
    }
}
