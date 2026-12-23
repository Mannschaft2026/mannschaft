package com.mannschaft.app.bulletin;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;

/**
 * スコープ種別。カテゴリ・スレッドの適用範囲を識別する。
 */
public enum ScopeType {
    ORGANIZATION,
    TEAM,
    PERSONAL,
    /**
     * 村スコープ（F17.1 Phase 3）。{@code scope_village_id} で村の UUIDv7 を保持し、
     * {@code scope_id} は 0 を入れる（NOT NULL 制約のため）。
     */
    VILLAGE,

    /**
     * 大会全体スコープ（F08.7.1 連絡機能）。{@code scope_id} に大会 ID（{@code tournaments.id}）を格納する。
     * 桁: "TOURNAMENT"=10字（VARCHAR(20) に収まる）。
     */
    TOURNAMENT,

    /**
     * 大会ディビジョンスコープ（F08.7.1 連絡機能）。{@code scope_id} にディビジョン ID
     * （{@code tournament_divisions.id}）を格納する。桁: "TOURNAMENT_DIVISION"=19字（VARCHAR(20) に収まる）。
     */
    TOURNAMENT_DIVISION;

    /**
     * スコープ付きパス（{@code /api/v1/{scopeType}/{scopeId}/bulletin/**}）の scopeType を変換する。
     * 未知の値は 500 にせず 400 {@code COMMON_001}（CMP-261216-0926）。受理する形は {@link #fromPathSegment} と同じ。
     *
     * @throws BusinessException 対応する値が存在しない場合
     */
    public static ScopeType fromScopedPath(String pathSegment) {
        try {
            return fromPathSegment(pathSegment);
        } catch (IllegalArgumentException e) {
            throw new BusinessException(CommonErrorCode.COMMON_001, e);
        }
    }

    /**
     * URL パスセグメント（複数形 or 単数形）から ScopeType を取得する。
     *
     * <p>RESTful な URL 設計では {@code /organizations/{id}} のように複数形を使うため、
     * コントローラから受け取ったパスセグメントを enum に変換する際に使用する。</p>
     *
     * <p>対応表:
     * <ul>
     *   <li>{@code "organizations"} / {@code "organization"} → {@link #ORGANIZATION}</li>
     *   <li>{@code "teams"} / {@code "team"} → {@link #TEAM}</li>
     *   <li>{@code "personal"} → {@link #PERSONAL}</li>
     *   <li>{@code "villages"} / {@code "village"} → {@link #VILLAGE}</li>
     *   <li>{@code "tournaments"} / {@code "tournament"} → {@link #TOURNAMENT}（グローバル方式のみで使用）</li>
     *   <li>{@code "tournament_divisions"} / {@code "tournament_division"} → {@link #TOURNAMENT_DIVISION}
     *       （グローバル方式のみで使用）</li>
     * </ul>
     * </p>
     *
     * @param pathSegment URL パスセグメント（大文字小文字・単複問わず）
     * @return 対応する ScopeType
     * @throws IllegalArgumentException 対応する値が存在しない場合
     */
    public static ScopeType fromPathSegment(String pathSegment) {
        if (pathSegment == null) {
            throw new IllegalArgumentException("scopeType must not be null");
        }
        String normalized = pathSegment.toUpperCase();
        return switch (normalized) {
            case "ORGANIZATIONS", "ORGANIZATION" -> ORGANIZATION;
            case "TEAMS", "TEAM" -> TEAM;
            case "PERSONAL" -> PERSONAL;
            case "VILLAGES", "VILLAGE" -> VILLAGE;
            case "TOURNAMENTS", "TOURNAMENT" -> TOURNAMENT;
            case "TOURNAMENT_DIVISIONS", "TOURNAMENT_DIVISION" -> TOURNAMENT_DIVISION;
            default -> throw new IllegalArgumentException("Unknown scopeType: " + pathSegment);
        };
    }
}
