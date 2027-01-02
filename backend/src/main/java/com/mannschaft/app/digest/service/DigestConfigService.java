package com.mannschaft.app.digest.service;

import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.EnumInputParser;
import com.mannschaft.app.digest.DigestErrorCode;
import com.mannschaft.app.digest.DigestMapper;
import com.mannschaft.app.digest.DigestProperties;
import com.mannschaft.app.digest.DigestScopeType;
import com.mannschaft.app.digest.DigestStyle;
import com.mannschaft.app.digest.ScheduleType;
import com.mannschaft.app.digest.dto.DigestConfigRequest;
import com.mannschaft.app.digest.dto.DigestConfigResponse;
import com.mannschaft.app.digest.entity.TimelineDigestConfigEntity;
import com.mannschaft.app.digest.repository.TimelineDigestConfigRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.ZoneId;
import java.util.Optional;

/**
 * ダイジェスト自動生成設定の CRUD サービス。
 */
@Service
@Slf4j
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class DigestConfigService {

    private final TimelineDigestConfigRepository configRepository;
    private final DigestMapper digestMapper;
    private final DigestProperties digestProperties;
    /** CMP-261124-0159: 設定の読み取りの共通の門（親チーム上限）。 */
    private final ScopeContentAccessGate scopeContentAccessGate;

    /**
     * スコープの自動生成設定を取得する。
     *
     * @throws BusinessException 設定が存在しない場合（DIGEST_014）、非メンバーの場合（COMMON_002）
     */
    public DigestConfigResponse getConfig(String scopeType, Long scopeId, Long actorUserId) {
        DigestScopeType scope = DigestScopeType.valueOf(scopeType);

        // 認可根治戦役 Wave2-2C: 閲覧系はスコープメンバーのみ（非メンバーは403。設定不在の404より先に判定）
        // CMP-261124-0159: 共通の門（非公開チームでは正式メンバー以上。拒否は従来と同一の 403 COMMON_002）
        scopeContentAccessGate.checkScopeContentAccess(actorUserId, scopeId, scope.name());

        TimelineDigestConfigEntity config = configRepository
                .findByScopeTypeAndScopeId(scope, scopeId)
                .orElseThrow(() -> new BusinessException(DigestErrorCode.DIGEST_014));
        return digestMapper.toConfigResponse(config);
    }

    /**
     * 自動生成設定を作成または更新する。
     * 同一スコープに有効な設定が既に存在する場合は更新する。
     *
     * @throws BusinessException バリデーションエラー
     */
    /**
     * 設定が新規作成されたかどうかを含むレスポンス。
     */
    public record ConfigSaveResult(DigestConfigResponse response, boolean created) {}

    @Transactional
    public ConfigSaveResult createOrUpdateConfig(DigestConfigRequest request, Long userId) {
        DigestScopeType scopeType = EnumInputParser.parse(DigestScopeType.class, request.getScopeType(), "scopeType");
        ScheduleType scheduleType = EnumInputParser.parse(ScheduleType.class, request.getScheduleType(), "scheduleType");
        DigestStyle digestStyle = EnumInputParser.parse(DigestStyle.class, request.getDigestStyle(), "digestStyle");

        // 認可根治戦役 Wave2-2C: 変更系はリクエスト先スコープの ADMIN/DEPUTY_ADMIN のみ
        // CMP-261229-0332: 非公開チームの在籍の無いロールだけの元管理者は拒否（F00 §20.2 規則 9。SYSTEM_ADMIN 免除なし）
        if (!scopeContentAccessGate.isScopeAdminOrAboveWithoutExemption(userId, request.getScopeId(), scopeType.name())) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }

        // バリデーション
        validateTimezone(request.getTimezone());
        validateSchedule(scheduleType, request.getScheduleTime(), request.getScheduleDayOfWeek());

        Optional<TimelineDigestConfigEntity> existing = configRepository
                .findByScopeTypeAndScopeId(scopeType, request.getScopeId());

        TimelineDigestConfigEntity config;
        if (existing.isPresent()) {
            // managed エンティティを直接ミューテートして id を保持したまま UPDATE を発行する
            // （toBuilder().build()→save は継承フィールド id を引き継がず INSERT 化するため廃止）
            config = existing.get();
            config.applyUpdate(
                    scheduleType,
                    request.getScheduleTime(),
                    request.getScheduleDayOfWeek(),
                    digestStyle,
                    request.getAutoPublish() != null ? request.getAutoPublish() : false,
                    request.getStylePresets(),
                    request.getIncludeReactions() != null ? request.getIncludeReactions() : true,
                    request.getIncludePolls() != null ? request.getIncludePolls() : true,
                    request.getIncludeDiffFromPrevious() != null ? request.getIncludeDiffFromPrevious() : false,
                    request.getMinPostsThreshold() != null ? request.getMinPostsThreshold() : digestProperties.getDefaults().getMinPostsThreshold(),
                    request.getMaxPostsPerDigest() != null ? request.getMaxPostsPerDigest() : digestProperties.getDefaults().getMaxPostsPerDigest(),
                    request.getTimezone(),
                    request.getContentMaxChars() != null ? request.getContentMaxChars() : digestProperties.getDefaults().getContentMaxChars(),
                    request.getLanguage() != null ? request.getLanguage() : "ja",
                    request.getCustomPromptSuffix(),
                    request.getAutoTagIds() != null ? request.getAutoTagIds().toString() : null
            );
            // 省略・null は現状維持（CMP-261230-2247）
            if (request.getIsEnabled() != null) {
                config.changeEnabled(request.getIsEnabled());
            }
        } else {
            // 新規作成
            config = TimelineDigestConfigEntity.builder()
                    .scopeType(scopeType)
                    .scopeId(request.getScopeId())
                    .scheduleType(scheduleType)
                    .scheduleTime(request.getScheduleTime())
                    .scheduleDayOfWeek(request.getScheduleDayOfWeek())
                    .digestStyle(digestStyle)
                    .autoPublish(request.getAutoPublish() != null ? request.getAutoPublish() : false)
                    .stylePresets(request.getStylePresets())
                    .includeReactions(request.getIncludeReactions() != null ? request.getIncludeReactions() : true)
                    .includePolls(request.getIncludePolls() != null ? request.getIncludePolls() : true)
                    .includeDiffFromPrevious(request.getIncludeDiffFromPrevious() != null ? request.getIncludeDiffFromPrevious() : false)
                    .minPostsThreshold(request.getMinPostsThreshold() != null ? request.getMinPostsThreshold() : digestProperties.getDefaults().getMinPostsThreshold())
                    .maxPostsPerDigest(request.getMaxPostsPerDigest() != null ? request.getMaxPostsPerDigest() : digestProperties.getDefaults().getMaxPostsPerDigest())
                    .timezone(request.getTimezone())
                    .contentMaxChars(request.getContentMaxChars() != null ? request.getContentMaxChars() : digestProperties.getDefaults().getContentMaxChars())
                    .language(request.getLanguage() != null ? request.getLanguage() : "ja")
                    .customPromptSuffix(request.getCustomPromptSuffix())
                    .autoTagIds(request.getAutoTagIds() != null ? request.getAutoTagIds().toString() : null)
                    .isEnabled(request.getIsEnabled() != null ? request.getIsEnabled() : true)
                    .createdBy(userId)
                    .build();
        }

        boolean isNew = existing.isEmpty();
        TimelineDigestConfigEntity saved = configRepository.save(config);
        log.info("ダイジェスト設定を{}しました: scope={}:{}, scheduleType={}",
                isNew ? "作成" : "更新",
                scopeType, request.getScopeId(), scheduleType);
        return new ConfigSaveResult(digestMapper.toConfigResponse(saved), isNew);
    }

    /**
     * 自動生成設定を論理削除する。
     *
     * @throws BusinessException 設定が存在しない場合（DIGEST_014）
     */
    @Transactional
    public void deleteConfig(String scopeType, Long scopeId, Long actorUserId) {
        DigestScopeType scope = DigestScopeType.valueOf(scopeType);

        // 認可根治戦役 Wave2-2C: 変更系は対象スコープの ADMIN/DEPUTY_ADMIN のみ
        // CMP-261229-0332: 非公開チームのロールだけの元管理者は、設定の有無を知る前に拒否する
        if (!scopeContentAccessGate.isScopeAdminOrAboveWithoutExemption(actorUserId, scopeId, scope.name())) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }

        TimelineDigestConfigEntity config = configRepository
                .findByScopeTypeAndScopeId(scope, scopeId)
                .orElseThrow(() -> new BusinessException(DigestErrorCode.DIGEST_014));

        // managed エンティティを直接ミューテートして id を保持したまま UPDATE を発行する
        // （toBuilder().build()→save は継承フィールド id を引き継がず INSERT 化するため廃止）
        config.deactivateAndDelete();
        configRepository.save(config);
        log.info("ダイジェスト設定を無効化しました: scope={}:{}", scopeType, scopeId);
    }

    /**
     * タイムゾーンのバリデーション。
     */
    private void validateTimezone(String timezone) {
        try {
            ZoneId.of(timezone);
        } catch (Exception e) {
            throw new BusinessException(DigestErrorCode.DIGEST_022);
        }
    }

    /**
     * スケジュール設定のバリデーション。
     */
    private void validateSchedule(ScheduleType scheduleType, java.time.LocalTime scheduleTime, Integer dayOfWeek) {
        if (scheduleType != ScheduleType.MANUAL && scheduleTime == null) {
            throw new BusinessException(DigestErrorCode.DIGEST_023);
        }
        if (scheduleType == ScheduleType.WEEKLY) {
            if (dayOfWeek == null || dayOfWeek < 0 || dayOfWeek > 6) {
                throw new BusinessException(DigestErrorCode.DIGEST_016);
            }
        }
    }
}
