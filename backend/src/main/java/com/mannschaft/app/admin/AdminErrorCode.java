package com.mannschaft.app.admin;

import com.mannschaft.app.common.ErrorCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

/**
 * F10.1 管理基盤機能のエラーコード定義。
 */
@Getter
@RequiredArgsConstructor
public enum AdminErrorCode implements ErrorCode {

    /** フィーチャーフラグが見つからない */
    FEATURE_FLAG_NOT_FOUND("ADMIN_001", "フィーチャーフラグが見つかりません", Severity.WARN),

    /** フラグキーが重複 */
    FEATURE_FLAG_KEY_DUPLICATE("ADMIN_002", "同一のフラグキーが既に存在します", Severity.WARN),

    /** メンテナンススケジュールが見つからない */
    MAINTENANCE_NOT_FOUND("ADMIN_003", "メンテナンススケジュールが見つかりません", Severity.WARN),

    /** メンテナンスのステータス遷移不正 */
    INVALID_MAINTENANCE_STATUS("ADMIN_004", "この操作は現在のステータスでは実行できません", Severity.WARN),

    /** メンテナンス期間不正 */
    INVALID_MAINTENANCE_PERIOD("ADMIN_005", "開始日時は終了日時より前に設定してください", Severity.WARN),

    /** バッチジョブログが見つからない */
    BATCH_JOB_LOG_NOT_FOUND("ADMIN_006", "バッチジョブログが見つかりません", Severity.WARN),

    /** 管理者変身ヘッダーをシステム管理者以外が指定した（AdminImpersonationFilter・403） */
    IMPERSONATION_SYSTEM_ADMIN_ONLY("ADMIN_007", "変身機能はシステム管理者のみ使用できます", Severity.WARN),

    /** 管理者変身ヘッダーの値が数値でない（AdminImpersonationFilter・400） */
    IMPERSONATION_TARGET_INVALID("ADMIN_008", "X-Admin-Impersonate-User-Id の形式が不正です", Severity.WARN),

    /** メンテナンスモードが READ_ONLY / MAINTENANCE 以外（作成・更新・400） */
    INVALID_MAINTENANCE_MODE("ADMIN_009", "メンテナンスモードの指定が正しくありません", Severity.WARN),

    /** 閲覧のみのメンテナンス中の書き込み（MaintenanceModeFilter・503） */
    SERVICE_READ_ONLY("ADMIN_010", "現在は閲覧のみ可能です。保存や変更はメンテナンスの終了後にお試しください", Severity.WARN),

    /** 全面停止のメンテナンス中（MaintenanceModeFilter・503） */
    SERVICE_UNDER_MAINTENANCE("ADMIN_011", "ただいまメンテナンス中です。しばらくしてからもう一度お試しください", Severity.WARN),

    /** 期間がほかの予定（SCHEDULED・ACTIVE）と重なる登録・更新（409） */
    MAINTENANCE_PERIOD_OVERLAP("ADMIN_012", "期間がほかのメンテナンス予定と重なっています。日時を変更してください", Severity.WARN),

    /** 別の予定の実施中、または即時切替中の「開始」（409） */
    MAINTENANCE_ALREADY_IN_EFFECT("ADMIN_013", "別のメンテナンスの実施中か、稼働モードの即時切替中のため開始できません。通常稼働に戻してからお試しください", Severity.WARN);

    private final String code;
    private final String message;
    private final Severity severity;

    /** その稼働モードで要求を受け付けないときのエラーコード。通常稼働では使わない。 */
    public static AdminErrorCode unavailableIn(SystemOperationMode mode) {
        return switch (mode) {
            case READ_ONLY -> SERVICE_READ_ONLY;
            case MAINTENANCE -> SERVICE_UNDER_MAINTENANCE;
            case NORMAL -> throw new IllegalArgumentException("通常稼働では要求を止めない");
        };
    }
}
