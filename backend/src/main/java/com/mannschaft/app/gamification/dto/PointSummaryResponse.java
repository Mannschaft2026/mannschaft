package com.mannschaft.app.gamification.dto;

/**
 * ポイントサマリーレスポンスDTO。
 *
 * @param badgeCount そのチームで本人が獲得したバッジの種類数（badges/me の件数と一致）
 */
public record PointSummaryResponse(
        int totalPoints,
        int weeklyPoints,
        int monthlyPoints,
        int yearlyPoints,
        int badgeCount
) {}
