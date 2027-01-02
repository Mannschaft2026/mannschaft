package com.mannschaft.app.team.service;

import com.mannschaft.app.auth.service.AuditLogService;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleKind;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService.ExpectedGeneration;
import com.mannschaft.app.common.visibility.ContentVisibilityChecker;
import com.mannschaft.app.common.visibility.ReferenceType;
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

/**
 * チーム拡張プロフィールサービス。
 * 拡張プロフィール・役員・カスタムフィールドの CRUD を提供する。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TeamExtendedProfileService {

    private final TeamRepository teamRepository;
    private final TeamOfficerRepository officerRepository;
    private final TeamCustomFieldRepository customFieldRepository;
    private final AccessControlService accessControlService;
    private final AuditLogService auditLogService;
    private final TeamExtendedProfileWriter writer;
    private final ScopeLifecycleLockService lifecycleLockService;
    private final ContentVisibilityChecker contentVisibilityChecker;
    private final ScopeContentAccessGate scopeContentAccessGate;

    // ========================================
    // 拡張プロフィール
    // ========================================

    /**
     * チームの拡張プロフィールを取得する。
     * GET /teams/{id}/profile
     *
     * @param userId リクエストユーザーID（null 可: 非ログイン）
     * @param teamId チームID
     * @return 現在のプロフィール
     */
    @Transactional(readOnly = true)
    public ApiResponse<TeamProfileResponse> getProfile(Long userId, Long teamId) {
        // ContentVisibilityChecker 経由で可視性チェック（存在しない場合は 404、PRIVATE 非メンバーは 403）
        Long viewerUserId = SecurityUtils.getCurrentUserIdOrNull();
        contentVisibilityChecker.assertCanView(ReferenceType.TEAM, teamId, viewerUserId);
        TeamEntity team = findTeamOrThrow(teamId);
        return ApiResponse.of(toProfileResponse(team));
    }

    /**
     * チームの拡張プロフィールを一括更新する。
     * PATCH /teams/{id}/profile
     *
     * @param userId  リクエストユーザーID
     * @param teamId  チームID
     * @param req     更新内容
     * @return 更新後のプロフィールレスポンス
     */
    public ApiResponse<TeamProfileResponse> updateProfile(
            Long userId, Long teamId, UpdateTeamProfileRequest req) {
        long generation = authorizeWrite(userId, teamId);
        var response = writer.updateProfile(teamId, generation, req);
        auditLogService.record(
                "TEAM_PROFILE_UPDATE",
                userId, null, teamId, null, null, null, null,
                "{\"action\":\"profile_update\"}");
        log.info("チームプロフィール更新完了: teamId={}, userId={}", teamId, userId);
        return response;
    }

    // ========================================
    // 役員
    // ========================================

    /**
     * 役員一覧を取得する（可視性ルールを適用）。
     * GET /teams/{id}/officers
     *
     * @param userId            リクエストユーザーID
     * @param teamId            チームID
     * @param visibilityPreview true の場合は ADMIN/DEPUTY_ADMIN のみ全件返却
     * @return 役員一覧
     */
    @Transactional(readOnly = true)
    public ApiResponse<List<TeamOfficerResponse>> getOfficers(
            Long userId, Long teamId, boolean visibilityPreview) {

        TeamEntity team = findTeamOrThrow(teamId);
        // CMP-261124-0159: 非公開項目を見せる「メンバー」の判定は共通の門（非公開チームは正式メンバー以上。公開側は従来の在籍と同一）
        boolean isMember = scopeContentAccessGate.canAccessScopeContent(userId, teamId, "TEAM");
        boolean isAdminOrAbove = accessControlService.isAdminOrAbove(userId, teamId, "TEAM");

        // PRIVATE チームかつ非メンバー → 403（ContentVisibilityChecker 経由）
        Long viewerUserId = SecurityUtils.getCurrentUserIdOrNull();
        contentVisibilityChecker.assertCanView(ReferenceType.TEAM, teamId, viewerUserId);

        // profile_visibility.officers == false かつ非メンバー → 空リスト
        ProfileVisibility visibility = team.getProfileVisibility();
        if (visibility != null && !visibility.isOfficersVisible() && !isMember) {
            return ApiResponse.of(List.of());
        }

        List<TeamOfficerEntity> officers =
                officerRepository.findByTeamIdOrderByDisplayOrderAsc(teamId);

        // visibilityPreview=true の場合は ADMIN/DEPUTY_ADMIN チェック → 全件 + フラグ付き
        if (visibilityPreview) {
            if (!isAdminOrAbove) {
                throw new BusinessException(TeamErrorCode.TEAM_048);
            }
            List<TeamOfficerResponse> responses = officers.stream()
                    .map(o -> toOfficerResponse(o, true))
                    .toList();
            return ApiResponse.of(responses);
        }

        // 通常取得: is_visible == false のエントリは非メンバーにはフィルタリング
        List<TeamOfficerResponse> responses = officers.stream()
                .filter(o -> isMember || Boolean.TRUE.equals(o.getIsVisible()))
                .map(o -> toOfficerResponse(o, false))
                .toList();

        return ApiResponse.of(responses);
    }

    /**
     * 役員を追加する（最大50件）。
     * POST /teams/{id}/officers
     *
     * @param userId リクエストユーザーID
     * @param teamId チームID
     * @param req    作成内容
     * @return 作成した役員
     */
    public ApiResponse<TeamOfficerResponse> createOfficer(
            Long userId, Long teamId, CreateTeamOfficerRequest req) {
        long generation = authorizeWrite(userId, teamId);
        var response = writer.createOfficer(teamId, generation, req);
        auditLogService.record(
                "TEAM_OFFICER_CREATE",
                userId, null, teamId, null, null, null, null,
                "{\"officerId\":" + response.getData().getId() + "}");
        return response;
    }

    /**
     * 役員を更新する。
     * PATCH /teams/{id}/officers/{officerId}
     *
     * @param userId    リクエストユーザーID
     * @param teamId    チームID
     * @param officerId 役員ID
     * @param req       更新内容
     * @return 更新後の役員
     */
    public ApiResponse<TeamOfficerResponse> updateOfficer(
            Long userId, Long teamId, Long officerId, UpdateTeamOfficerRequest req) {
        long generation = authorizeWrite(userId, teamId);
        var response = writer.updateOfficer(teamId, generation, officerId, req);
        auditLogService.record(
                "TEAM_OFFICER_UPDATE",
                userId, null, teamId, null, null, null, null,
                "{\"officerId\":" + officerId + "}");
        return response;
    }

    /**
     * 役員を削除する（物理削除）。
     * DELETE /teams/{id}/officers/{officerId}
     *
     * @param userId    リクエストユーザーID
     * @param teamId    チームID
     * @param officerId 役員ID
     */
    public void deleteOfficer(Long userId, Long teamId, Long officerId) {
        long generation = authorizeWrite(userId, teamId);
        writer.deleteOfficer(teamId, generation, officerId);
        auditLogService.record(
                "TEAM_OFFICER_DELETE",
                userId, null, teamId, null, null, null, null,
                "{\"officerId\":" + officerId + "}");
    }

    /**
     * 役員の表示順を並び替える。
     * PUT /teams/{id}/officers/reorder
     *
     * @param userId リクエストユーザーID
     * @param teamId チームID
     * @param req    並び替えリクエスト
     */
    public void reorderOfficers(Long userId, Long teamId, TeamReorderRequest req) {
        long generation = authorizeWrite(userId, teamId);
        writer.reorderOfficers(teamId, generation, req);
    }

    // ========================================
    // カスタムフィールド
    // ========================================

    /**
     * カスタムフィールド一覧を取得する（可視性ルールを適用）。
     * GET /teams/{id}/custom-fields
     *
     * @param userId            リクエストユーザーID
     * @param teamId            チームID
     * @param visibilityPreview true の場合は ADMIN/DEPUTY_ADMIN のみ全件返却
     * @return カスタムフィールド一覧
     */
    @Transactional(readOnly = true)
    public ApiResponse<List<TeamCustomFieldResponse>> getCustomFields(
            Long userId, Long teamId, boolean visibilityPreview) {

        TeamEntity team = findTeamOrThrow(teamId);
        // CMP-261124-0159: 非公開項目を見せる「メンバー」の判定は共通の門（非公開チームは正式メンバー以上。公開側は従来の在籍と同一）
        boolean isMember = scopeContentAccessGate.canAccessScopeContent(userId, teamId, "TEAM");
        boolean isAdminOrAbove = accessControlService.isAdminOrAbove(userId, teamId, "TEAM");

        // PRIVATE チームかつ非メンバー → 403（ContentVisibilityChecker 経由）
        Long viewerUserId = SecurityUtils.getCurrentUserIdOrNull();
        contentVisibilityChecker.assertCanView(ReferenceType.TEAM, teamId, viewerUserId);

        // profile_visibility.custom_fields == false かつ非メンバー → 空リスト
        ProfileVisibility visibility = team.getProfileVisibility();
        if (visibility != null && !visibility.isCustomFieldsVisible() && !isMember) {
            return ApiResponse.of(List.of());
        }

        List<TeamCustomFieldEntity> fields =
                customFieldRepository.findByTeamIdOrderByDisplayOrderAsc(teamId);

        // visibilityPreview=true の場合は ADMIN/DEPUTY_ADMIN チェック → 全件 + フラグ付き
        if (visibilityPreview) {
            if (!isAdminOrAbove) {
                throw new BusinessException(TeamErrorCode.TEAM_048);
            }
            List<TeamCustomFieldResponse> responses = fields.stream()
                    .map(f -> toCustomFieldResponse(f, true))
                    .toList();
            return ApiResponse.of(responses);
        }

        // 通常取得: is_visible == false のエントリは非メンバーにはフィルタリング
        List<TeamCustomFieldResponse> responses = fields.stream()
                .filter(f -> isMember || Boolean.TRUE.equals(f.getIsVisible()))
                .map(f -> toCustomFieldResponse(f, false))
                .toList();

        return ApiResponse.of(responses);
    }

    /**
     * カスタムフィールドを追加する（最大20件）。
     * POST /teams/{id}/custom-fields
     *
     * @param userId リクエストユーザーID
     * @param teamId チームID
     * @param req    作成内容
     * @return 作成したカスタムフィールド
     */
    public ApiResponse<TeamCustomFieldResponse> createCustomField(
            Long userId, Long teamId, CreateTeamCustomFieldRequest req) {
        long generation = authorizeWrite(userId, teamId);
        var response = writer.createCustomField(teamId, generation, req);
        auditLogService.record(
                "TEAM_CUSTOM_FIELD_CREATE",
                userId, null, teamId, null, null, null, null,
                "{\"fieldId\":" + response.getData().getId() + "}");
        return response;
    }

    /**
     * カスタムフィールドを更新する。
     * PATCH /teams/{id}/custom-fields/{fieldId}
     *
     * @param userId  リクエストユーザーID
     * @param teamId  チームID
     * @param fieldId カスタムフィールドID
     * @param req     更新内容
     * @return 更新後のカスタムフィールド
     */
    public ApiResponse<TeamCustomFieldResponse> updateCustomField(
            Long userId, Long teamId, Long fieldId, UpdateTeamCustomFieldRequest req) {
        long generation = authorizeWrite(userId, teamId);
        var response = writer.updateCustomField(teamId, generation, fieldId, req);
        auditLogService.record(
                "TEAM_CUSTOM_FIELD_UPDATE",
                userId, null, teamId, null, null, null, null,
                "{\"fieldId\":" + fieldId + "}");
        return response;
    }

    /**
     * カスタムフィールドを削除する（物理削除）。
     * DELETE /teams/{id}/custom-fields/{fieldId}
     *
     * @param userId  リクエストユーザーID
     * @param teamId  チームID
     * @param fieldId カスタムフィールドID
     */
    public void deleteCustomField(Long userId, Long teamId, Long fieldId) {
        long generation = authorizeWrite(userId, teamId);
        writer.deleteCustomField(teamId, generation, fieldId);
        auditLogService.record(
                "TEAM_CUSTOM_FIELD_DELETE",
                userId, null, teamId, null, null, null, null,
                "{\"fieldId\":" + fieldId + "}");
    }

    /**
     * カスタムフィールドの表示順を並び替える。
     * PUT /teams/{id}/custom-fields/reorder
     *
     * @param userId リクエストユーザーID
     * @param teamId チームID
     * @param req    並び替えリクエスト
     */
    public void reorderCustomFields(Long userId, Long teamId, TeamReorderRequest req) {
        long generation = authorizeWrite(userId, teamId);
        writer.reorderCustomFields(teamId, generation, req);
    }

    // ========================================
    // ヘルパー（private）
    // ========================================

    private long authorizeWrite(Long userId, Long teamId) {
        long generation = lifecycleLockService.readGeneration(ScopeLifecycleKind.TEAM, teamId);
        if (!accessControlService.isAdminOrAbove(userId, teamId, "TEAM")) {
            throw new BusinessException(TeamErrorCode.TEAM_048);
        }
        return generation;
    }

    private TeamEntity findTeamOrThrow(Long teamId) {
        return teamRepository.findById(teamId)
                .orElseThrow(() -> new BusinessException(TeamErrorCode.TEAM_001));
    }

    static TeamProfileResponse toProfileResponse(TeamEntity team) {
        return TeamProfileResponse.builder()
                .id(team.getId())
                .homepageUrl(team.getHomepageUrl())
                .establishedDate(team.getEstablishedDate())
                .establishedDatePrecision(team.getEstablishedDatePrecision())
                .philosophy(team.getPhilosophy())
                .profileVisibility(team.getProfileVisibility())
                .build();
    }

    static TeamOfficerResponse toOfficerResponse(TeamOfficerEntity officer, boolean includePublicFlag) {
        return TeamOfficerResponse.builder()
                .id(officer.getId())
                .teamId(officer.getTeamId())
                .name(officer.getName())
                .title(officer.getTitle())
                .displayOrder(officer.getDisplayOrder())
                .isVisible(officer.getIsVisible())
                .isPubliclyVisible(includePublicFlag ? officer.getIsVisible() : null)
                .build();
    }

    static TeamCustomFieldResponse toCustomFieldResponse(TeamCustomFieldEntity field, boolean includePublicFlag) {
        return TeamCustomFieldResponse.builder()
                .id(field.getId())
                .teamId(field.getTeamId())
                .label(field.getLabel())
                .value(field.getValue())
                .displayOrder(field.getDisplayOrder())
                .isVisible(field.getIsVisible())
                .isPubliclyVisible(includePublicFlag ? field.getIsVisible() : null)
                .build();
    }
}
