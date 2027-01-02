package com.mannschaft.app.organization.service;

import com.mannschaft.app.auth.service.AuditLogService;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleKind;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService.ExpectedGeneration;
import com.mannschaft.app.common.visibility.ContentVisibilityChecker;
import com.mannschaft.app.common.visibility.ReferenceType;
import com.mannschaft.app.organization.OrgErrorCode;
import com.mannschaft.app.organization.ProfileVisibility;
import com.mannschaft.app.organization.dto.CreateCustomFieldRequest;
import com.mannschaft.app.organization.dto.CreateOfficerRequest;
import com.mannschaft.app.organization.dto.CustomFieldResponse;
import com.mannschaft.app.organization.dto.OfficerResponse;
import com.mannschaft.app.organization.dto.OrganizationProfileResponse;
import com.mannschaft.app.organization.dto.ReorderRequest;
import com.mannschaft.app.organization.dto.UpdateCustomFieldRequest;
import com.mannschaft.app.organization.dto.UpdateOfficerRequest;
import com.mannschaft.app.organization.dto.UpdateOrgProfileRequest;
import com.mannschaft.app.organization.entity.OrganizationCustomFieldEntity;
import com.mannschaft.app.organization.entity.OrganizationEntity;
import com.mannschaft.app.organization.entity.OrganizationOfficerEntity;
import com.mannschaft.app.organization.repository.OrganizationCustomFieldRepository;
import com.mannschaft.app.organization.repository.OrganizationOfficerRepository;
import com.mannschaft.app.organization.repository.OrganizationRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/**
 * 組織拡張プロフィールサービス。
 * 拡張プロフィール・役員・カスタムフィールドの CRUD を提供する。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class OrganizationExtendedProfileService {

    private final OrganizationRepository organizationRepository;
    private final OrganizationOfficerRepository officerRepository;
    private final OrganizationCustomFieldRepository customFieldRepository;
    private final AccessControlService accessControlService;
    private final AuditLogService auditLogService;
    private final OrganizationExtendedProfileWriter writer;
    private final ScopeLifecycleLockService lifecycleLockService;
    private final ContentVisibilityChecker contentVisibilityChecker;

    // ========================================
    // 拡張プロフィール
    // ========================================

    /**
     * 組織の拡張プロフィールを取得する。
     * GET /organizations/{id}/profile
     *
     * @param userId リクエストユーザーID（null 可: 非ログイン）
     * @param orgId  組織ID
     * @return 現在のプロフィール
     */
    @Transactional(readOnly = true)
    public ApiResponse<OrganizationProfileResponse> getProfile(Long userId, Long orgId) {
        // ContentVisibilityChecker 経由で可視性チェック（存在しない場合は 404、PRIVATE 非メンバーは 403）
        Long viewerUserId = SecurityUtils.getCurrentUserIdOrNull();
        contentVisibilityChecker.assertCanView(ReferenceType.ORGANIZATION, orgId, viewerUserId);
        OrganizationEntity org = findOrgOrThrow(orgId);
        return ApiResponse.of(toProfileResponse(org));
    }

    /**
     * 組織の拡張プロフィールを一括更新する。
     * PATCH /organizations/{id}/profile
     *
     * @param userId リクエストユーザーID
     * @param orgId  組織ID
     * @param req    更新内容
     * @return 更新後のプロフィールレスポンス
     */
    public ApiResponse<OrganizationProfileResponse> updateProfile(
            Long userId, Long orgId, UpdateOrgProfileRequest req) {
        long generation = authorizeWrite(userId, orgId);
        var response = writer.updateProfile(orgId, generation, req);
        auditLogService.record(
                "ORGANIZATION_PROFILE_UPDATE",
                userId, null, null, orgId, null, null, null,
                "{\"action\":\"profile_update\"}");
        log.info("組織プロフィール更新完了: orgId={}, userId={}", orgId, userId);
        return response;
    }

    // ========================================
    // 役員
    // ========================================

    /**
     * 役員一覧を取得する（可視性ルールを適用）。
     * GET /organizations/{id}/officers
     *
     * @param userId            リクエストユーザーID
     * @param orgId             組織ID
     * @param visibilityPreview true の場合は ADMIN/DEPUTY_ADMIN のみ全件返却
     * @return 役員一覧
     */
    @Transactional(readOnly = true)
    public ApiResponse<List<OfficerResponse>> getOfficers(
            Long userId, Long orgId, boolean visibilityPreview) {

        OrganizationEntity org = findOrgOrThrow(orgId);
        boolean isMember = accessControlService.isMember(userId, orgId, "ORGANIZATION");
        boolean isAdminOrAbove = accessControlService.isAdminOrAbove(userId, orgId, "ORGANIZATION");

        // PRIVATE 組織かつ非メンバー → 403（ContentVisibilityChecker 経由）
        Long viewerUserId = SecurityUtils.getCurrentUserIdOrNull();
        contentVisibilityChecker.assertCanView(ReferenceType.ORGANIZATION, orgId, viewerUserId);

        // profile_visibility.officers == false かつ非メンバー → 空リスト
        ProfileVisibility visibility = org.getProfileVisibility();
        if (visibility != null && !visibility.isOfficersVisible() && !isMember) {
            return ApiResponse.of(List.of());
        }

        List<OrganizationOfficerEntity> officers =
                officerRepository.findByOrganizationIdOrderByDisplayOrderAsc(orgId);

        // visibilityPreview=true の場合は ADMIN/DEPUTY_ADMIN チェック → 全件 + フラグ付き
        if (visibilityPreview) {
            if (!isAdminOrAbove) {
                throw new BusinessException(OrgErrorCode.ORG_048);
            }
            List<OfficerResponse> responses = officers.stream()
                    .map(o -> toOfficerResponse(o, true))
                    .toList();
            return ApiResponse.of(responses);
        }

        // 通常取得: is_visible == false のエントリは非メンバーにはフィルタリング
        List<OfficerResponse> responses = officers.stream()
                .filter(o -> isMember || Boolean.TRUE.equals(o.getIsVisible()))
                .map(o -> toOfficerResponse(o, false))
                .toList();

        return ApiResponse.of(responses);
    }

    /**
     * 役員を追加する（最大50件）。
     * POST /organizations/{id}/officers
     *
     * @param userId リクエストユーザーID
     * @param orgId  組織ID
     * @param req    作成内容
     * @return 作成した役員
     */
    public ApiResponse<OfficerResponse> createOfficer(
            Long userId, Long orgId, CreateOfficerRequest req) {
        long generation = authorizeWrite(userId, orgId);
        var response = writer.createOfficer(orgId, generation, req);
        auditLogService.record(
                "ORGANIZATION_OFFICER_CREATE",
                userId, null, null, orgId, null, null, null,
                "{\"officerId\":" + response.getData().getId() + "}");
        return response;
    }

    /**
     * 役員を更新する。
     * PATCH /organizations/{id}/officers/{officerId}
     *
     * @param userId    リクエストユーザーID
     * @param orgId     組織ID
     * @param officerId 役員ID
     * @param req       更新内容
     * @return 更新後の役員
     */
    public ApiResponse<OfficerResponse> updateOfficer(
            Long userId, Long orgId, Long officerId, UpdateOfficerRequest req) {
        long generation = authorizeWrite(userId, orgId);
        var response = writer.updateOfficer(orgId, generation, officerId, req);
        auditLogService.record(
                "ORGANIZATION_OFFICER_UPDATE",
                userId, null, null, orgId, null, null, null,
                "{\"officerId\":" + officerId + "}");
        return response;
    }

    /**
     * 役員を削除する（物理削除）。
     * DELETE /organizations/{id}/officers/{officerId}
     *
     * @param userId    リクエストユーザーID
     * @param orgId     組織ID
     * @param officerId 役員ID
     */
    public void deleteOfficer(Long userId, Long orgId, Long officerId) {
        long generation = authorizeWrite(userId, orgId);
        writer.deleteOfficer(orgId, generation, officerId);
        auditLogService.record(
                "ORGANIZATION_OFFICER_DELETE",
                userId, null, null, orgId, null, null, null,
                "{\"officerId\":" + officerId + "}");
    }

    /**
     * 役員の表示順を並び替える。
     * PUT /organizations/{id}/officers/reorder
     *
     * @param userId リクエストユーザーID
     * @param orgId  組織ID
     * @param req    並び替えリクエスト
     */
    public void reorderOfficers(Long userId, Long orgId, ReorderRequest req) {
        long generation = authorizeWrite(userId, orgId);
        writer.reorderOfficers(orgId, generation, req);
    }

    // ========================================
    // カスタムフィールド
    // ========================================

    /**
     * カスタムフィールド一覧を取得する（可視性ルールを適用）。
     * GET /organizations/{id}/custom-fields
     *
     * @param userId            リクエストユーザーID
     * @param orgId             組織ID
     * @param visibilityPreview true の場合は ADMIN/DEPUTY_ADMIN のみ全件返却
     * @return カスタムフィールド一覧
     */
    @Transactional(readOnly = true)
    public ApiResponse<List<CustomFieldResponse>> getCustomFields(
            Long userId, Long orgId, boolean visibilityPreview) {

        OrganizationEntity org = findOrgOrThrow(orgId);
        boolean isMember = accessControlService.isMember(userId, orgId, "ORGANIZATION");
        boolean isAdminOrAbove = accessControlService.isAdminOrAbove(userId, orgId, "ORGANIZATION");

        // PRIVATE 組織かつ非メンバー → 403（ContentVisibilityChecker 経由）
        Long viewerUserId = SecurityUtils.getCurrentUserIdOrNull();
        contentVisibilityChecker.assertCanView(ReferenceType.ORGANIZATION, orgId, viewerUserId);

        // profile_visibility.custom_fields == false かつ非メンバー → 空リスト
        ProfileVisibility visibility = org.getProfileVisibility();
        if (visibility != null && !visibility.isCustomFieldsVisible() && !isMember) {
            return ApiResponse.of(List.of());
        }

        List<OrganizationCustomFieldEntity> fields =
                customFieldRepository.findByOrganizationIdOrderByDisplayOrderAsc(orgId);

        // visibilityPreview=true の場合は ADMIN/DEPUTY_ADMIN チェック → 全件 + フラグ付き
        if (visibilityPreview) {
            if (!isAdminOrAbove) {
                throw new BusinessException(OrgErrorCode.ORG_048);
            }
            List<CustomFieldResponse> responses = fields.stream()
                    .map(f -> toCustomFieldResponse(f, true))
                    .toList();
            return ApiResponse.of(responses);
        }

        // 通常取得: is_visible == false のエントリは非メンバーにはフィルタリング
        List<CustomFieldResponse> responses = fields.stream()
                .filter(f -> isMember || Boolean.TRUE.equals(f.getIsVisible()))
                .map(f -> toCustomFieldResponse(f, false))
                .toList();

        return ApiResponse.of(responses);
    }

    /**
     * カスタムフィールドを追加する（最大20件）。
     * POST /organizations/{id}/custom-fields
     *
     * @param userId リクエストユーザーID
     * @param orgId  組織ID
     * @param req    作成内容
     * @return 作成したカスタムフィールド
     */
    public ApiResponse<CustomFieldResponse> createCustomField(
            Long userId, Long orgId, CreateCustomFieldRequest req) {
        long generation = authorizeWrite(userId, orgId);
        var response = writer.createCustomField(orgId, generation, req);
        auditLogService.record(
                "ORGANIZATION_CUSTOM_FIELD_CREATE",
                userId, null, null, orgId, null, null, null,
                "{\"fieldId\":" + response.getData().getId() + "}");
        return response;
    }

    /**
     * カスタムフィールドを更新する。
     * PATCH /organizations/{id}/custom-fields/{fieldId}
     *
     * @param userId  リクエストユーザーID
     * @param orgId   組織ID
     * @param fieldId カスタムフィールドID
     * @param req     更新内容
     * @return 更新後のカスタムフィールド
     */
    public ApiResponse<CustomFieldResponse> updateCustomField(
            Long userId, Long orgId, Long fieldId, UpdateCustomFieldRequest req) {
        long generation = authorizeWrite(userId, orgId);
        var response = writer.updateCustomField(orgId, generation, fieldId, req);
        auditLogService.record(
                "ORGANIZATION_CUSTOM_FIELD_UPDATE",
                userId, null, null, orgId, null, null, null,
                "{\"fieldId\":" + fieldId + "}");
        return response;
    }

    /**
     * カスタムフィールドを削除する（物理削除）。
     * DELETE /organizations/{id}/custom-fields/{fieldId}
     *
     * @param userId  リクエストユーザーID
     * @param orgId   組織ID
     * @param fieldId カスタムフィールドID
     */
    public void deleteCustomField(Long userId, Long orgId, Long fieldId) {
        long generation = authorizeWrite(userId, orgId);
        writer.deleteCustomField(orgId, generation, fieldId);
        auditLogService.record(
                "ORGANIZATION_CUSTOM_FIELD_DELETE",
                userId, null, null, orgId, null, null, null,
                "{\"fieldId\":" + fieldId + "}");
    }

    /**
     * カスタムフィールドの表示順を並び替える。
     * PUT /organizations/{id}/custom-fields/reorder
     *
     * @param userId リクエストユーザーID
     * @param orgId  組織ID
     * @param req    並び替えリクエスト
     */
    public void reorderCustomFields(Long userId, Long orgId, ReorderRequest req) {
        long generation = authorizeWrite(userId, orgId);
        writer.reorderCustomFields(orgId, generation, req);
    }

    // ========================================
    // ヘルパー（private）
    // ========================================

    private long authorizeWrite(Long userId, Long orgId) {
        long generation = lifecycleLockService.readGeneration(ScopeLifecycleKind.ORGANIZATION, orgId);
        if (!accessControlService.isAdminOrAbove(userId, orgId, "ORGANIZATION")) {
            throw new BusinessException(OrgErrorCode.ORG_048);
        }
        return generation;
    }

    private OrganizationEntity findOrgOrThrow(Long orgId) {
        return organizationRepository.findById(orgId)
                .orElseThrow(() -> new BusinessException(OrgErrorCode.ORG_001));
    }

    static OrganizationProfileResponse toProfileResponse(OrganizationEntity org) {
        return OrganizationProfileResponse.builder()
                .id(org.getId())
                .homepageUrl(org.getHomepageUrl())
                .establishedDate(org.getEstablishedDate())
                .establishedDatePrecision(org.getEstablishedDatePrecision())
                .philosophy(org.getPhilosophy())
                .profileVisibility(org.getProfileVisibility())
                .build();
    }

    static OfficerResponse toOfficerResponse(OrganizationOfficerEntity officer, boolean includePublicFlag) {
        return OfficerResponse.builder()
                .id(officer.getId())
                .organizationId(officer.getOrganizationId())
                .name(officer.getName())
                .title(officer.getTitle())
                .displayOrder(officer.getDisplayOrder())
                .isVisible(officer.getIsVisible())
                .isPubliclyVisible(includePublicFlag ? officer.getIsVisible() : null)
                .build();
    }

    static CustomFieldResponse toCustomFieldResponse(OrganizationCustomFieldEntity field, boolean includePublicFlag) {
        return CustomFieldResponse.builder()
                .id(field.getId())
                .organizationId(field.getOrganizationId())
                .label(field.getLabel())
                .value(field.getValue())
                .displayOrder(field.getDisplayOrder())
                .isVisible(field.getIsVisible())
                .isPubliclyVisible(includePublicFlag ? field.getIsVisible() : null)
                .build();
    }
}
