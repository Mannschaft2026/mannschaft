package com.mannschaft.app.admin;

/**
 * サービス全体の稼働モード（F10.1）。{@link MaintenanceMode} は予定が取りうるモードで、通常稼働を含まない。
 */
public enum SystemOperationMode {
    /** 通常稼働 */
    NORMAL,
    /** 閲覧のみ（書き込みを止める） */
    READ_ONLY,
    /** 全面停止 */
    MAINTENANCE
}
