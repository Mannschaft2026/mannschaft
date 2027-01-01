package com.mannschaft.app.receipt;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;

import java.util.Locale;

/**
 * 領収書のスコープ種別。
 */
public enum ReceiptScopeType {
    ORGANIZATION,
    TEAM,

    /**
     * Mannschaft 運営（プラットフォーム事業者）自身が発行者となるスコープ（F08.12）。
     *
     * <p>{@code scope_id} には実テナントが存在しないため
     * {@link ReceiptScopes#PLATFORM_SCOPE_ID}（0）を用いる。</p>
     *
     * <p>DDL 上の {@code scope_type} は {@code VARCHAR(20)}（ENUM ではない）ため、
     * 値の追加にマイグレーションは不要である。</p>
     */
    PLATFORM;

    /** 運営（プラットフォーム）スコープかどうか。 */
    public boolean isPlatform() {
        return this == PLATFORM;
    }

    /**
     * クエリ文字列から安全にスコープ種別を解決する（F08.4 §9.1.1 D-5）。
     *
     * <p>{@code valueOf} を直接呼ぶと未知値が {@link IllegalArgumentException} となり 500 に
     * なるため、業務例外（400 / COMMON_001）へ変換する。大文字化は {@link Locale#ROOT}
     * 固定とし、トルコ語ロケールで {@code i → İ} となる事故を防ぐ。</p>
     *
     * @param value クエリで受け取った文字列（大文字小文字を問わない）
     * @return スコープ種別
     */
    public static ReceiptScopeType from(String value) {
        if (value == null || value.isBlank()) {
            throw new BusinessException(CommonErrorCode.COMMON_001);
        }
        try {
            return valueOf(value.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new BusinessException(CommonErrorCode.COMMON_001, e);
        }
    }

    /**
     * テナントスコープ（{@code ORGANIZATION} / {@code TEAM}）限定でスコープ種別を解決する。
     *
     * <p>{@link #from(String)} との違いは {@code PLATFORM} を受け付けない点である。
     * 運営スコープの領収書 API は {@code PlatformReceiptController}（SYSTEM_ADMIN 限定・
     * {@code checkAdminOrAboveIncludingPlatform} 経由）が担う。テナント向けの管理 API
     * （{@code ReceiptIssuerSettingsController} を含む）はチーム・組織の役割で認可するため、
     * 権限の確認に進む前に本メソッドで {@code PLATFORM} を弾く。</p>
     *
     * <h2>未知値と PLATFORM でステータスを分ける理由</h2>
     * <p>この 2 つは性質が異なるため、同じ 400 に畳んではならない。</p>
     * <ul>
     *   <li><b>未知値</b>（enum に存在しない文字列）は<b>入力が不正</b>である
     *       → 400 / {@code COMMON_001}</li>
     *   <li><b>{@code PLATFORM}</b> は enum として実在するが、テナント API では扱えない
     *       スコープである。すなわち<b>権限が無い</b>
     *       → 403 / {@code COMMON_002}</li>
     * </ul>
     *
     * <p><b>403 に揃える理由</b>: テナント向けの管理 API はすべて本メソッドで種別を解決し、
     * 「PLATFORM はここでは扱えない」と「あなたには権限が無い」を同じ 403 で返す。
     * エンドポイントごとに応答を変えると、応答の差から実装の差が読み取れてしまうため、
     * 余計な情報を返さないよう揃える（F08.12 実機E2E AC-7）。</p>
     *
     * @param value クエリで受け取った文字列（大文字小文字を問わない）
     * @return テナントスコープ種別
     * @throws BusinessException 未知値・null・空文字なら {@code COMMON_001}（400）、
     *                           {@code PLATFORM} なら {@code COMMON_002}（403）
     */
    public static ReceiptScopeType fromTenantScope(String value) {
        ReceiptScopeType scopeType = from(value);
        if (scopeType.isPlatform()) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
        return scopeType;
    }
}
