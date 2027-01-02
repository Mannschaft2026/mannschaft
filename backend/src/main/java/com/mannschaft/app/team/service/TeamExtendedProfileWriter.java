package com.mannschaft.app.team.service;

import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleKind;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService;
import com.mannschaft.app.common.PlainTextValidator;
import com.mannschaft.app.common.ProfileUrlValidator;
import com.mannschaft.app.organization.ProfileVisibility;
import com.mannschaft.app.team.TeamErrorCode;
import com.mannschaft.app.team.dto.CreateTeamCustomFieldRequest;
import com.mannschaft.app.team.dto.CreateTeamOfficerRequest;
import com.mannschaft.app.team.dto.TeamCustomFieldResponse;
import com.mannschaft.app.team.dto.TeamOfficerResponse;
import com.mannschaft.app.team.dto.TeamProfileResponse;
import com.mannschaft.app.team.dto.TeamReorderRequest;
import com.mannschaft.app.team.dto.UpdateTeamCustomFieldRequest;
import com.mannschaft.app.team.dto.UpdateTeamOfficerRequest;
import com.mannschaft.app.team.dto.UpdateTeamProfileRequest;
import com.mannschaft.app.team.entity.TeamCustomFieldEntity;
import com.mannschaft.app.team.entity.TeamEntity;
import com.mannschaft.app.team.entity.TeamOfficerEntity;
import com.mannschaft.app.team.repository.TeamCustomFieldRepository;
import com.mannschaft.app.team.repository.TeamOfficerRepository;
import com.mannschaft.app.team.repository.TeamRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static com.mannschaft.app.team.service.TeamExtendedProfileService.toCustomFieldResponse;
import static com.mannschaft.app.team.service.TeamExtendedProfileService.toOfficerResponse;
import static com.mannschaft.app.team.service.TeamExtendedProfileService.toProfileResponse;

/** 拡張プロフィール保存を親スコープの論理削除と直列化する。 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TeamExtendedProfileWriter {

    private static final ScopeLifecycleKind SCOPE = ScopeLifecycleKind.TEAM;

    // 文字数上限
    private static final int MAX_PHILOSOPHY_LENGTH = 2000;
    private static final int MAX_NAME_LENGTH = 100;
    private static final int MAX_LABEL_LENGTH = 100;
    private static final int MAX_VALUE_LENGTH = 1000;

    // 件数上限
    private static final int MAX_OFFICERS = 50;
    private static final int MAX_CUSTOM_FIELDS = 20;

    private final TeamRepository teamRepository;
    private final TeamOfficerRepository officerRepository;
    private final TeamCustomFieldRepository customFieldRepository;
    private final ScopeLifecycleLockService lifecycleLockService;

    @Transactional
    public ApiResponse<TeamProfileResponse> updateProfile(
            Long teamId, long generation, UpdateTeamProfileRequest req) {
        lifecycleLockService.lockAndCheckGeneration(SCOPE, teamId, generation, TeamErrorCode.TEAM_001);
        TeamEntity team = findTeamOrThrow(teamId);

        // URL バリデーション
        if (req.getHomepageUrl() != null && !ProfileUrlValidator.isValid(req.getHomepageUrl())) {
            throw new BusinessException(TeamErrorCode.TEAM_040);
        }

        // established_date ペアチェック
        boolean hasDate = req.getEstablishedDate() != null;
        boolean hasPrecision = req.getEstablishedDatePrecision() != null;
        if (hasDate != hasPrecision) {
            throw new BusinessException(TeamErrorCode.TEAM_045);
        }

        // philosophy の HTML 検出・文字数チェック
        validateTextLength(req.getPhilosophy(), MAX_PHILOSOPHY_LENGTH, TeamErrorCode.TEAM_046);

        // URL の正規化
        String normalizedUrl = req.getHomepageUrl() != null
                ? ProfileUrlValidator.normalize(req.getHomepageUrl().trim())
                : team.getHomepageUrl();

        // philosophy の trim・null 化
        String philosophy = req.getPhilosophy() != null
                ? (req.getPhilosophy().trim().isEmpty() ? null : req.getPhilosophy().trim())
                : team.getPhilosophy();

        // profile_visibility
        ProfileVisibility profileVisibility = req.getProfileVisibility() != null
                ? req.getProfileVisibility()
                : team.getProfileVisibility();

        // 直接ミューテートで UPDATE を発行する（PR #1643 と同型）。
        // toBuilder().build()→save は継承フィールド id を引き継がず INSERT 化するため使わない。
        team.applyProfileUpdate(
                normalizedUrl,
                hasDate ? req.getEstablishedDate() : team.getEstablishedDate(),
                hasPrecision ? req.getEstablishedDatePrecision() : team.getEstablishedDatePrecision(),
                philosophy,
                profileVisibility);
        teamRepository.save(team);

        return ApiResponse.of(toProfileResponse(team));
    }

    @Transactional
    public ApiResponse<TeamOfficerResponse> createOfficer(
            Long teamId, long generation, CreateTeamOfficerRequest req) {
        lifecycleLockService.lockAndCheckGeneration(SCOPE, teamId, generation, TeamErrorCode.TEAM_001);
        findTeamOrThrow(teamId);

        // 上限チェック
        if (officerRepository.countByTeamId(teamId) >= MAX_OFFICERS) {
            throw new BusinessException(TeamErrorCode.TEAM_041);
        }

        // 文字数バリデーション
        validateTextLength(req.getName(), MAX_NAME_LENGTH, TeamErrorCode.TEAM_046);
        validateTextLength(req.getTitle(), MAX_NAME_LENGTH, TeamErrorCode.TEAM_046);

        // 既存最大 displayOrder を取得して +1
        List<TeamOfficerEntity> existing =
                officerRepository.findByTeamIdOrderByDisplayOrderAsc(teamId);
        int nextOrder = existing.isEmpty()
                ? 1
                : existing.get(existing.size() - 1).getDisplayOrder() + 1;

        TeamOfficerEntity officer = TeamOfficerEntity.builder()
                .teamId(teamId)
                .name(req.getName().trim())
                .title(req.getTitle().trim())
                .displayOrder(nextOrder)
                .isVisible(req.getIsVisible() != null ? req.getIsVisible() : true)
                .build();
        officerRepository.save(officer);

        log.info("チーム役員追加完了: teamId={}, officerId={}", teamId, officer.getId());
        return ApiResponse.of(toOfficerResponse(officer, false));
    }

    @Transactional
    public ApiResponse<TeamOfficerResponse> updateOfficer(
            Long teamId, long generation, Long officerId, UpdateTeamOfficerRequest req) {
        lifecycleLockService.lockAndCheckGeneration(SCOPE, teamId, generation, TeamErrorCode.TEAM_001);
        findTeamOrThrow(teamId);
        TeamOfficerEntity officer = findOfficerOrThrow(officerId, teamId);

        // 文字数バリデーション（指定された場合のみ）
        if (req.getName() != null) validateTextLength(req.getName(), MAX_NAME_LENGTH, TeamErrorCode.TEAM_046);
        if (req.getTitle() != null) validateTextLength(req.getTitle(), MAX_NAME_LENGTH, TeamErrorCode.TEAM_046);

        String newName = req.getName() != null ? req.getName().trim() : officer.getName();
        String newTitle = req.getTitle() != null ? req.getTitle().trim() : officer.getTitle();
        boolean newVisible = req.getIsVisible() != null ? req.getIsVisible() : officer.getIsVisible();

        officer.update(newName, newTitle, newVisible);
        officerRepository.save(officer);

        log.info("チーム役員更新完了: teamId={}, officerId={}", teamId, officerId);
        return ApiResponse.of(toOfficerResponse(officer, false));
    }

    @Transactional
    public void deleteOfficer(Long teamId, long generation, Long officerId) {
        lifecycleLockService.lockAndCheckGeneration(SCOPE, teamId, generation, TeamErrorCode.TEAM_001);
        findTeamOrThrow(teamId);
        TeamOfficerEntity officer = findOfficerOrThrow(officerId, teamId);
        officerRepository.delete(officer);

        log.info("チーム役員削除完了: teamId={}, officerId={}", teamId, officerId);
    }

    @Transactional
    public void reorderOfficers(Long teamId, long generation, TeamReorderRequest req) {
        lifecycleLockService.lockAndCheckGeneration(SCOPE, teamId, generation, TeamErrorCode.TEAM_001);
        findTeamOrThrow(teamId);

        List<TeamOfficerEntity> officers =
                officerRepository.findByTeamIdOrderByDisplayOrderAsc(teamId);

        // リクエストが全役員IDを網羅しているか検証
        Set<Long> existingIds = officers.stream()
                .map(o -> o.getId())
                .collect(Collectors.toSet());
        Set<Long> requestIds = req.getOrders().stream()
                .map(TeamReorderRequest.OrderItem::getId)
                .collect(Collectors.toSet());

        if (!existingIds.equals(requestIds)) {
            throw new BusinessException(TeamErrorCode.TEAM_042);
        }

        // 並び替え適用
        officers.forEach(officer -> {
            req.getOrders().stream()
                    .filter(item -> item.getId().equals(officer.getId()))
                    .findFirst()
                    .ifPresent(item -> officer.updateDisplayOrder(item.getDisplayOrder()));
        });
        officerRepository.saveAll(officers);

        log.info("チーム役員並び替え完了: teamId={}", teamId);
    }

    @Transactional
    public ApiResponse<TeamCustomFieldResponse> createCustomField(
            Long teamId, long generation, CreateTeamCustomFieldRequest req) {
        lifecycleLockService.lockAndCheckGeneration(SCOPE, teamId, generation, TeamErrorCode.TEAM_001);
        findTeamOrThrow(teamId);

        // 上限チェック
        if (customFieldRepository.countByTeamId(teamId) >= MAX_CUSTOM_FIELDS) {
            throw new BusinessException(TeamErrorCode.TEAM_043);
        }

        // 文字数バリデーション
        validateTextLength(req.getLabel(), MAX_LABEL_LENGTH, TeamErrorCode.TEAM_046);
        validateTextLength(req.getValue(), MAX_VALUE_LENGTH, TeamErrorCode.TEAM_046);

        // 既存最大 displayOrder を取得して +1
        List<TeamCustomFieldEntity> existing =
                customFieldRepository.findByTeamIdOrderByDisplayOrderAsc(teamId);
        int nextOrder = existing.isEmpty()
                ? 1
                : existing.get(existing.size() - 1).getDisplayOrder() + 1;

        TeamCustomFieldEntity field = TeamCustomFieldEntity.builder()
                .teamId(teamId)
                .label(req.getLabel().trim())
                .value(req.getValue().trim())
                .displayOrder(nextOrder)
                .isVisible(req.getIsVisible() != null ? req.getIsVisible() : true)
                .build();
        customFieldRepository.save(field);

        log.info("チームカスタムフィールド追加完了: teamId={}, fieldId={}", teamId, field.getId());
        return ApiResponse.of(toCustomFieldResponse(field, false));
    }

    @Transactional
    public ApiResponse<TeamCustomFieldResponse> updateCustomField(
            Long teamId, long generation, Long fieldId, UpdateTeamCustomFieldRequest req) {
        lifecycleLockService.lockAndCheckGeneration(SCOPE, teamId, generation, TeamErrorCode.TEAM_001);
        findTeamOrThrow(teamId);
        TeamCustomFieldEntity field = findCustomFieldOrThrow(fieldId, teamId);

        // 文字数バリデーション（指定された場合のみ）
        if (req.getLabel() != null) validateTextLength(req.getLabel(), MAX_LABEL_LENGTH, TeamErrorCode.TEAM_046);
        if (req.getValue() != null) validateTextLength(req.getValue(), MAX_VALUE_LENGTH, TeamErrorCode.TEAM_046);

        String newLabel = req.getLabel() != null ? req.getLabel().trim() : field.getLabel();
        String newValue = req.getValue() != null ? req.getValue().trim() : field.getValue();
        boolean newVisible = req.getIsVisible() != null ? req.getIsVisible() : field.getIsVisible();

        field.update(newLabel, newValue, newVisible);
        customFieldRepository.save(field);

        log.info("チームカスタムフィールド更新完了: teamId={}, fieldId={}", teamId, fieldId);
        return ApiResponse.of(toCustomFieldResponse(field, false));
    }

    @Transactional
    public void deleteCustomField(Long teamId, long generation, Long fieldId) {
        lifecycleLockService.lockAndCheckGeneration(SCOPE, teamId, generation, TeamErrorCode.TEAM_001);
        findTeamOrThrow(teamId);
        TeamCustomFieldEntity field = findCustomFieldOrThrow(fieldId, teamId);
        customFieldRepository.delete(field);

        log.info("チームカスタムフィールド削除完了: teamId={}, fieldId={}", teamId, fieldId);
    }

    @Transactional
    public void reorderCustomFields(Long teamId, long generation, TeamReorderRequest req) {
        lifecycleLockService.lockAndCheckGeneration(SCOPE, teamId, generation, TeamErrorCode.TEAM_001);
        findTeamOrThrow(teamId);

        List<TeamCustomFieldEntity> fields =
                customFieldRepository.findByTeamIdOrderByDisplayOrderAsc(teamId);

        // リクエストが全フィールド ID を網羅しているか検証
        Set<Long> existingIds = fields.stream()
                .map(f -> f.getId())
                .collect(Collectors.toSet());
        Set<Long> requestIds = req.getOrders().stream()
                .map(TeamReorderRequest.OrderItem::getId)
                .collect(Collectors.toSet());

        if (!existingIds.equals(requestIds)) {
            throw new BusinessException(TeamErrorCode.TEAM_044);
        }

        // 並び替え適用
        fields.forEach(field -> {
            req.getOrders().stream()
                    .filter(item -> item.getId().equals(field.getId()))
                    .findFirst()
                    .ifPresent(item -> field.updateDisplayOrder(item.getDisplayOrder()));
        });
        customFieldRepository.saveAll(fields);

        log.info("チームカスタムフィールド並び替え完了: teamId={}", teamId);
    }

    private TeamEntity findTeamOrThrow(Long teamId) {
        return teamRepository.findById(teamId)
                .orElseThrow(() -> new BusinessException(TeamErrorCode.TEAM_001));
    }

    private TeamOfficerEntity findOfficerOrThrow(Long officerId, Long teamId) {
        return officerRepository.findById(officerId)
                .filter(o -> teamId.equals(o.getTeamId()))
                .orElseThrow(() -> new BusinessException(TeamErrorCode.TEAM_050));
    }

    private TeamCustomFieldEntity findCustomFieldOrThrow(Long fieldId, Long teamId) {
        return customFieldRepository.findById(fieldId)
                .filter(f -> teamId.equals(f.getTeamId()))
                .orElseThrow(() -> new BusinessException(TeamErrorCode.TEAM_051));
    }

    private void validateTextLength(String text, int maxLength, TeamErrorCode errorCode) {
        if (text == null) return;
        String trimmed = text.trim();
        if (PlainTextValidator.containsHtml(trimmed)) {
            throw new BusinessException(errorCode);
        }
        if (codePointLength(trimmed) > maxLength) {
            throw new BusinessException(errorCode);
        }
    }

    private int codePointLength(String text) {
        return Character.codePointCount(text, 0, text.length());
    }
}
