package com.mannschaft.app.gamification;

import com.mannschaft.app.gamification.dto.BadgeResponse;
import com.mannschaft.app.gamification.dto.MyBadgeResponse;
import com.mannschaft.app.gamification.dto.GamificationConfigResponse;
import com.mannschaft.app.gamification.dto.GamificationUserSettingResponse;
import com.mannschaft.app.gamification.dto.PointRuleResponse;
import com.mannschaft.app.gamification.dto.PointTransactionResponse;
import com.mannschaft.app.gamification.dto.RankingResponse;
import com.mannschaft.app.gamification.entity.BadgeEntity;
import com.mannschaft.app.gamification.entity.GamificationConfigEntity;
import com.mannschaft.app.gamification.entity.GamificationUserSettingEntity;
import com.mannschaft.app.gamification.entity.PointRuleEntity;
import com.mannschaft.app.gamification.entity.PointTransactionEntity;
import com.mannschaft.app.gamification.entity.RankingSnapshotEntity;
import org.springframework.stereotype.Component;

import java.time.LocalDate;

/**
 * ゲーミフィケーション用Mapper。Entity → DTO変換を担う。
 */
@Component
public class GamificationMapper {

    /**
     * GamificationConfigEntity → GamificationConfigResponse 変換。
     */
    public GamificationConfigResponse toConfigResponse(GamificationConfigEntity entity) {
        Integer resetMonth = entity.getPointResetMonth() != null
                ? entity.getPointResetMonth().intValue()
                : null;
        return new GamificationConfigResponse(
                entity.getId(),
                entity.getScopeType(),
                entity.getScopeId(),
                Boolean.TRUE.equals(entity.getIsEnabled()),
                Boolean.TRUE.equals(entity.getIsRankingEnabled()),
                entity.getRankingDisplayCount(),
                resetMonth,
                entity.getVersion()
        );
    }

    /**
     * PointRuleEntity → PointRuleResponse 変換。
     */
    public PointRuleResponse toPointRuleResponse(PointRuleEntity entity) {
        return new PointRuleResponse(
                entity.getId(),
                entity.getActionType(),
                entity.getName(),
                entity.getPoints(),
                entity.getDailyLimit(),
                Boolean.TRUE.equals(entity.getIsSystem()),
                Boolean.TRUE.equals(entity.getIsActive()),
                entity.getVersion()
        );
    }

    /**
     * BadgeEntity → BadgeResponse 変換。
     */
    public BadgeResponse toBadgeResponse(BadgeEntity entity) {
        return new BadgeResponse(
                entity.getId(),
                entity.getName(),
                entity.getBadgeType(),
                entity.getConditionType(),
                entity.getConditionValue(),
                entity.getConditionPeriod(),
                entity.getIconEmoji(),
                entity.getIconKey(),
                Boolean.TRUE.equals(entity.getIsSystem()),
                Boolean.TRUE.equals(entity.getIsRepeatable()),
                Boolean.TRUE.equals(entity.getIsActive()),
                entity.getVersion()
        );
    }

    /**
     * BadgeEntity と獲得日 → MyBadgeResponse 変換。
     */
    public MyBadgeResponse toMyBadgeResponse(BadgeEntity entity, LocalDate earnedOn) {
        BadgeResponse badge = toBadgeResponse(entity);
        return new MyBadgeResponse(badge.id(), badge.name(), badge.badgeType(), badge.conditionType(),
                badge.conditionValue(), badge.conditionPeriod(), badge.iconEmoji(), badge.iconKey(),
                badge.isSystem(), badge.isRepeatable(), badge.isActive(), badge.version(), earnedOn);
    }

    /**
     * PointTransactionEntity → PointTransactionResponse 変換。
     */
    public PointTransactionResponse toTransactionResponse(PointTransactionEntity entity) {
        return new PointTransactionResponse(
                entity.getId(),
                entity.getTransactionType(),
                entity.getPoints(),
                entity.getActionType(),
                entity.getReferenceType(),
                entity.getReferenceId(),
                entity.getEarnedOn(),
                entity.getCreatedAt()
        );
    }

    /**
     * GamificationUserSettingEntity → GamificationUserSettingResponse 変換。
     */
    public GamificationUserSettingResponse toSettingResponse(GamificationUserSettingEntity entity) {
        return new GamificationUserSettingResponse(
                Boolean.TRUE.equals(entity.getShowInRanking()),
                Boolean.TRUE.equals(entity.getShowBadges())
        );
    }

    /**
     * RankingSnapshotEntity → RankingResponse 変換。
     * displayName はスナップショットに含まれないため、呼び出し側が解決した実名を受け取る。
     */
    public RankingResponse toRankingResponse(RankingSnapshotEntity entity, String displayName) {
        return new RankingResponse(
                entity.getUserId(),
                displayName,
                entity.getTotalPoints(),
                entity.getRankPosition()
        );
    }
}
