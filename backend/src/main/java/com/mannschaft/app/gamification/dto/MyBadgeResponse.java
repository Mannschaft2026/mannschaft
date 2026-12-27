package com.mannschaft.app.gamification.dto;

import com.mannschaft.app.gamification.BadgeConditionType;
import com.mannschaft.app.gamification.BadgeType;

import java.time.LocalDate;

/**
 * 自分が獲得したバッジのレスポンスDTO（badges/me 専用）。{@link BadgeResponse} の項目に獲得日を足したもの。
 *
 * @param earnedOn 獲得日。繰り返し獲得したバッジは最新の日
 */
public record MyBadgeResponse(
        Long id,
        String name,
        BadgeType badgeType,
        BadgeConditionType conditionType,
        Integer conditionValue,
        String conditionPeriod,
        String iconEmoji,
        String iconKey,
        boolean isSystem,
        boolean isRepeatable,
        boolean isActive,
        Long version,
        LocalDate earnedOn
) {}
