package com.mannschaft.app.safetycheck.dto;

import java.time.OffsetDateTime;

/**
 * 閲覧者本人の回答。
 *
 * @param status      安否（SAFE / NEED_SUPPORT / OTHER）
 * @param message     任意メッセージ。未入力なら null
 * @param respondedAt 回答日時
 */
public record MySafetyResponse(String status, String message, OffsetDateTime respondedAt) {
}
