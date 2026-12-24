package com.mannschaft.app.gamification.dto;

/**
 * ポイントサマリーレスポンスDTO。
 */
public record PointSummaryResponse(
        int totalPoints,
        int weeklyPoints,
        int monthlyPoints,
        int yearlyPoints,
        /** このチームで獲得したバッジの種類数（自分のバッジ一覧の件数と同じ）。 */
        int badgeCount
) {}
