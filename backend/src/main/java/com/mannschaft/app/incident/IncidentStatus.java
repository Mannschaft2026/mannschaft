package com.mannschaft.app.incident;

import java.util.Arrays;
import java.util.Optional;

/**
 * インシデントステータス。
 */
public enum IncidentStatus {

    /** 報告済み */
    REPORTED,

    /** 確認済み */
    ACKNOWLEDGED,

    /** 対応中 */
    IN_PROGRESS,

    /** 解決済み（担当者側クローズ） */
    RESOLVED,

    /** 確認済み（報告者側確認） */
    CONFIRMED,

    /** 再オープン */
    REOPENED,

    /** クローズ */
    CLOSED;

    /** 文字列をステータスへ変換する。null・未知の値は空を返す。 */
    public static Optional<IncidentStatus> parse(String value) {
        return Arrays.stream(values()).filter(status -> status.name().equals(value)).findFirst();
    }
}
