package com.mannschaft.app.team.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.ErrorResponse;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleKind;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService;
import com.mannschaft.app.team.TeamErrorCode;
import com.mannschaft.app.team.dto.DeputyShiftViewToggles;
import com.mannschaft.app.team.dto.TeamShiftSettingsResponse;
import com.mannschaft.app.team.dto.UpdateTeamShiftSettingsRequest;
import com.mannschaft.app.team.entity.TeamShiftSettingsEntity;
import com.mannschaft.app.team.entity.TeamEntity;
import com.mannschaft.app.team.repository.TeamRepository;
import com.mannschaft.app.team.repository.TeamShiftSettingsRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/**
 * チームシフト設定サービス。リマインド間隔カスタマイズの取得・更新・初期化を担う。
 */
@Slf4j
@Service
@RequiredArgsConstructor
@Transactional
public class TeamShiftSettingsService {

    private final TeamShiftSettingsRepository settingsRepository;
    private final TeamRepository teamRepository;
    private final ScopeLifecycleLockService lifecycleLockService;

    /**
     * チームシフト設定を取得する。
     * 設定が存在しない場合は既定値を返し、行は作らない（取得では書き込まない。CMP-261124-0159 PR-W10 で是正:
     * 読み取りで既定行を INSERT すると同時取得で一意制約違反になり得る。行は更新時に {@link #updateSettings} が作る）。
     */
    @Transactional(readOnly = true)
    public TeamShiftSettingsResponse getSettings(Long teamId) {
        TeamShiftSettingsEntity settings = settingsRepository.findByTeamId(teamId)
                .orElseGet(() -> TeamShiftSettingsEntity.createDefault(teamId));
        return TeamShiftSettingsResponse.from(settings);
    }

    /**
     * 副管理者への閲覧許可の切替を取得する（読み取り専用。設定行が無ければ作らずに既定の OFF を返す）。
     *
     * <p>shift ドメインの認可が閲覧可否の判定に使う（CMP-261125-2114）。</p>
     */
    @Transactional(readOnly = true)
    public DeputyShiftViewToggles findDeputyViewToggles(Long teamId) {
        return settingsRepository.findByTeamId(teamId)
                .map(s -> new DeputyShiftViewToggles(s.isDeputyShiftViewEnabled(), s.isDeputyHourlyRateViewEnabled()))
                .orElse(DeputyShiftViewToggles.OFF);
    }

    /**
     * チームシフト設定を更新する（部分更新。リクエストの {@code null} の項目は現在値を維持する）。
     * 設定が存在しない場合は作成してから更新する。
     *
     * <p>「少なくとも 1 つのリマインドが有効」は<b>更新後の状態</b>で検証する。満たさなければ 400
     * {@code COMMON_001}（保存しない）。</p>
     */
    @Transactional
    public TeamShiftSettingsResponse updateSettings(
            Long teamId, long expectedGeneration, UpdateTeamShiftSettingsRequest request) {
        lifecycleLockService.lockAndCheckGeneration(
                ScopeLifecycleKind.TEAM, teamId, expectedGeneration, TeamErrorCode.TEAM_001);
        // 世代取得前に削除が済んだ場合も、PRIMARYの書き込みTXで未削除・ACTIVEを確認する。
        teamRepository.findById(teamId)
                .filter(team -> team.getLifecycleStatus() == TeamEntity.LifecycleStatus.ACTIVE)
                .orElseThrow(() -> new BusinessException(TeamErrorCode.TEAM_001));

        TeamShiftSettingsEntity settings = settingsRepository.findByTeamId(teamId)
                .orElseGet(() -> TeamShiftSettingsEntity.createDefault(teamId));
        settings.update(
                request.getReminder48hEnabled(),
                request.getReminder24hEnabled(),
                request.getReminder12hEnabled());
        if (!settings.isAnyReminderEnabled()) {
            throw new BusinessException(CommonErrorCode.COMMON_001, List.of(new ErrorResponse.FieldError(
                    "reminder48hEnabled", "少なくとも1つのリマインドを有効にする必要があります")));
        }
        settings.updateDeputyViewToggles(request.getDeputyShiftViewEnabled(), request.getDeputyHourlyRateViewEnabled());
        return TeamShiftSettingsResponse.from(settingsRepository.save(settings));
    }

    /**
     * チーム作成時にデフォルト設定を自動生成する。
     * TeamService のチーム作成フローから呼ばれる。
     */
    @Transactional
    public void initializeDefaultSettings(Long teamId) {
        if (settingsRepository.findByTeamId(teamId).isEmpty()) {
            settingsRepository.save(TeamShiftSettingsEntity.createDefault(teamId));
            log.info("チームシフト設定を初期化: teamId={}", teamId);
        }
    }
}
