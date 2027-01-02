package com.mannschaft.app.organization.service;

import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleKind;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService;
import com.mannschaft.app.common.PlainTextValidator;
import com.mannschaft.app.common.ProfileUrlValidator;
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
import java.util.Set;
import java.util.stream.Collectors;

import static com.mannschaft.app.organization.service.OrganizationExtendedProfileService.toCustomFieldResponse;
import static com.mannschaft.app.organization.service.OrganizationExtendedProfileService.toOfficerResponse;
import static com.mannschaft.app.organization.service.OrganizationExtendedProfileService.toProfileResponse;

/** 拡張プロフィール保存を親スコープの論理削除と直列化する。 */
@Slf4j
@Service
@RequiredArgsConstructor
public class OrganizationExtendedProfileWriter {

    private static final ScopeLifecycleKind SCOPE = ScopeLifecycleKind.ORGANIZATION;

    // 文字数上限
    private static final int MAX_PHILOSOPHY_LENGTH = 2000;
    private static final int MAX_NAME_LENGTH = 100;
    private static final int MAX_LABEL_LENGTH = 100;
    private static final int MAX_VALUE_LENGTH = 1000;

    // 件数上限
    private static final int MAX_OFFICERS = 50;
    private static final int MAX_CUSTOM_FIELDS = 20;

    private final OrganizationRepository organizationRepository;
    private final OrganizationOfficerRepository officerRepository;
    private final OrganizationCustomFieldRepository customFieldRepository;
    private final ScopeLifecycleLockService lifecycleLockService;

    @Transactional
    public ApiResponse<OrganizationProfileResponse> updateProfile(
            Long orgId, long generation, UpdateOrgProfileRequest req) {
        lifecycleLockService.lockAndCheckGeneration(SCOPE, orgId, generation, OrgErrorCode.ORG_001);
        OrganizationEntity org = findOrgOrThrow(orgId);

        // URL バリデーション
        if (req.getHomepageUrl() != null && !ProfileUrlValidator.isValid(req.getHomepageUrl())) {
            throw new BusinessException(OrgErrorCode.ORG_040);
        }

        // established_date ペアチェック
        boolean hasDate = req.getEstablishedDate() != null;
        boolean hasPrecision = req.getEstablishedDatePrecision() != null;
        if (hasDate != hasPrecision) {
            throw new BusinessException(OrgErrorCode.ORG_045);
        }

        // philosophy の HTML 検出・文字数チェック
        validateTextLength(req.getPhilosophy(), MAX_PHILOSOPHY_LENGTH);

        // URL の正規化
        String normalizedUrl = req.getHomepageUrl() != null
                ? ProfileUrlValidator.normalize(req.getHomepageUrl().trim())
                : org.getHomepageUrl();

        // philosophy の trim・null 化
        String philosophy = req.getPhilosophy() != null
                ? (req.getPhilosophy().trim().isEmpty() ? null : req.getPhilosophy().trim())
                : org.getPhilosophy();

        // profile_visibility
        ProfileVisibility profileVisibility = req.getProfileVisibility() != null
                ? req.getProfileVisibility()
                : org.getProfileVisibility();

        // 直接ミューテートで UPDATE を発行する（PR #1643 と同型）。
        // toBuilder().build()→save は継承フィールド id を引き継がず INSERT 化するため使わない。
        org.applyProfileUpdate(
                normalizedUrl,
                hasDate ? req.getEstablishedDate() : org.getEstablishedDate(),
                hasPrecision ? req.getEstablishedDatePrecision() : org.getEstablishedDatePrecision(),
                philosophy,
                profileVisibility);
        organizationRepository.save(org);

        return ApiResponse.of(toProfileResponse(org));
    }

    @Transactional
    public ApiResponse<OfficerResponse> createOfficer(
            Long orgId, long generation, CreateOfficerRequest req) {
        lifecycleLockService.lockAndCheckGeneration(SCOPE, orgId, generation, OrgErrorCode.ORG_001);
        findOrgOrThrow(orgId);

        // 上限チェック
        if (officerRepository.countByOrganizationId(orgId) >= MAX_OFFICERS) {
            throw new BusinessException(OrgErrorCode.ORG_041);
        }

        // 文字数バリデーション
        validateTextLength(req.getName(), MAX_NAME_LENGTH);
        validateTextLength(req.getTitle(), MAX_NAME_LENGTH);

        // 既存最大 displayOrder を取得して +1
        List<OrganizationOfficerEntity> existing =
                officerRepository.findByOrganizationIdOrderByDisplayOrderAsc(orgId);
        int nextOrder = existing.isEmpty()
                ? 1
                : existing.get(existing.size() - 1).getDisplayOrder() + 1;

        OrganizationOfficerEntity officer = OrganizationOfficerEntity.builder()
                .organizationId(orgId)
                .name(req.getName().trim())
                .title(req.getTitle().trim())
                .displayOrder(nextOrder)
                .isVisible(req.getIsVisible() != null ? req.getIsVisible() : true)
                .build();
        officerRepository.save(officer);

        log.info("組織役員追加完了: orgId={}, officerId={}", orgId, officer.getId());
        return ApiResponse.of(toOfficerResponse(officer, false));
    }

    @Transactional
    public ApiResponse<OfficerResponse> updateOfficer(
            Long orgId, long generation, Long officerId, UpdateOfficerRequest req) {
        lifecycleLockService.lockAndCheckGeneration(SCOPE, orgId, generation, OrgErrorCode.ORG_001);
        findOrgOrThrow(orgId);
        OrganizationOfficerEntity officer = findOfficerOrThrow(officerId, orgId);

        // 文字数バリデーション（指定された場合のみ）
        if (req.getName() != null) validateTextLength(req.getName(), MAX_NAME_LENGTH);
        if (req.getTitle() != null) validateTextLength(req.getTitle(), MAX_NAME_LENGTH);

        String newName = req.getName() != null ? req.getName().trim() : officer.getName();
        String newTitle = req.getTitle() != null ? req.getTitle().trim() : officer.getTitle();
        boolean newVisible = req.getIsVisible() != null ? req.getIsVisible() : officer.getIsVisible();

        officer.update(newName, newTitle, newVisible);
        officerRepository.save(officer);

        log.info("組織役員更新完了: orgId={}, officerId={}", orgId, officerId);
        return ApiResponse.of(toOfficerResponse(officer, false));
    }

    @Transactional
    public void deleteOfficer(Long orgId, long generation, Long officerId) {
        lifecycleLockService.lockAndCheckGeneration(SCOPE, orgId, generation, OrgErrorCode.ORG_001);
        findOrgOrThrow(orgId);
        OrganizationOfficerEntity officer = findOfficerOrThrow(officerId, orgId);
        officerRepository.delete(officer);

        log.info("組織役員削除完了: orgId={}, officerId={}", orgId, officerId);
    }

    @Transactional
    public void reorderOfficers(Long orgId, long generation, ReorderRequest req) {
        lifecycleLockService.lockAndCheckGeneration(SCOPE, orgId, generation, OrgErrorCode.ORG_001);
        findOrgOrThrow(orgId);

        List<OrganizationOfficerEntity> officers =
                officerRepository.findByOrganizationIdOrderByDisplayOrderAsc(orgId);

        // リクエストが全役員IDを網羅しているか検証
        Set<Long> existingIds = officers.stream()
                .map(o -> o.getId())
                .collect(Collectors.toSet());
        Set<Long> requestIds = req.getOrders().stream()
                .map(ReorderRequest.OrderItem::getId)
                .collect(Collectors.toSet());

        if (!existingIds.equals(requestIds)) {
            throw new BusinessException(OrgErrorCode.ORG_042);
        }

        // 並び替え適用
        officers.forEach(officer -> {
            req.getOrders().stream()
                    .filter(item -> item.getId().equals(officer.getId()))
                    .findFirst()
                    .ifPresent(item -> officer.updateDisplayOrder(item.getDisplayOrder()));
        });
        officerRepository.saveAll(officers);

        log.info("組織役員並び替え完了: orgId={}", orgId);
    }

    @Transactional
    public ApiResponse<CustomFieldResponse> createCustomField(
            Long orgId, long generation, CreateCustomFieldRequest req) {
        lifecycleLockService.lockAndCheckGeneration(SCOPE, orgId, generation, OrgErrorCode.ORG_001);
        findOrgOrThrow(orgId);

        // 上限チェック
        if (customFieldRepository.countByOrganizationId(orgId) >= MAX_CUSTOM_FIELDS) {
            throw new BusinessException(OrgErrorCode.ORG_043);
        }

        // 文字数バリデーション
        validateTextLength(req.getLabel(), MAX_LABEL_LENGTH);
        validateTextLength(req.getValue(), MAX_VALUE_LENGTH);

        // 既存最大 displayOrder を取得して +1
        List<OrganizationCustomFieldEntity> existing =
                customFieldRepository.findByOrganizationIdOrderByDisplayOrderAsc(orgId);
        int nextOrder = existing.isEmpty()
                ? 1
                : existing.get(existing.size() - 1).getDisplayOrder() + 1;

        OrganizationCustomFieldEntity field = OrganizationCustomFieldEntity.builder()
                .organizationId(orgId)
                .label(req.getLabel().trim())
                .value(req.getValue().trim())
                .displayOrder(nextOrder)
                .isVisible(req.getIsVisible() != null ? req.getIsVisible() : true)
                .build();
        customFieldRepository.save(field);

        log.info("組織カスタムフィールド追加完了: orgId={}, fieldId={}", orgId, field.getId());
        return ApiResponse.of(toCustomFieldResponse(field, false));
    }

    @Transactional
    public ApiResponse<CustomFieldResponse> updateCustomField(
            Long orgId, long generation, Long fieldId, UpdateCustomFieldRequest req) {
        lifecycleLockService.lockAndCheckGeneration(SCOPE, orgId, generation, OrgErrorCode.ORG_001);
        findOrgOrThrow(orgId);
        OrganizationCustomFieldEntity field = findCustomFieldOrThrow(fieldId, orgId);

        // 文字数バリデーション（指定された場合のみ）
        if (req.getLabel() != null) validateTextLength(req.getLabel(), MAX_LABEL_LENGTH);
        if (req.getValue() != null) validateTextLength(req.getValue(), MAX_VALUE_LENGTH);

        String newLabel = req.getLabel() != null ? req.getLabel().trim() : field.getLabel();
        String newValue = req.getValue() != null ? req.getValue().trim() : field.getValue();
        boolean newVisible = req.getIsVisible() != null ? req.getIsVisible() : field.getIsVisible();

        field.update(newLabel, newValue, newVisible);
        customFieldRepository.save(field);

        log.info("組織カスタムフィールド更新完了: orgId={}, fieldId={}", orgId, fieldId);
        return ApiResponse.of(toCustomFieldResponse(field, false));
    }

    @Transactional
    public void deleteCustomField(Long orgId, long generation, Long fieldId) {
        lifecycleLockService.lockAndCheckGeneration(SCOPE, orgId, generation, OrgErrorCode.ORG_001);
        findOrgOrThrow(orgId);
        OrganizationCustomFieldEntity field = findCustomFieldOrThrow(fieldId, orgId);
        customFieldRepository.delete(field);

        log.info("組織カスタムフィールド削除完了: orgId={}, fieldId={}", orgId, fieldId);
    }

    @Transactional
    public void reorderCustomFields(Long orgId, long generation, ReorderRequest req) {
        lifecycleLockService.lockAndCheckGeneration(SCOPE, orgId, generation, OrgErrorCode.ORG_001);
        findOrgOrThrow(orgId);

        List<OrganizationCustomFieldEntity> fields =
                customFieldRepository.findByOrganizationIdOrderByDisplayOrderAsc(orgId);

        // リクエストが全フィールド ID を網羅しているか検証
        Set<Long> existingIds = fields.stream()
                .map(f -> f.getId())
                .collect(Collectors.toSet());
        Set<Long> requestIds = req.getOrders().stream()
                .map(ReorderRequest.OrderItem::getId)
                .collect(Collectors.toSet());

        if (!existingIds.equals(requestIds)) {
            throw new BusinessException(OrgErrorCode.ORG_044);
        }

        // 並び替え適用
        fields.forEach(field -> {
            req.getOrders().stream()
                    .filter(item -> item.getId().equals(field.getId()))
                    .findFirst()
                    .ifPresent(item -> field.updateDisplayOrder(item.getDisplayOrder()));
        });
        customFieldRepository.saveAll(fields);

        log.info("組織カスタムフィールド並び替え完了: orgId={}", orgId);
    }

    private OrganizationEntity findOrgOrThrow(Long orgId) {
        return organizationRepository.findById(orgId)
                .orElseThrow(() -> new BusinessException(OrgErrorCode.ORG_001));
    }

    private OrganizationOfficerEntity findOfficerOrThrow(Long officerId, Long orgId) {
        return officerRepository.findById(officerId)
                .filter(o -> orgId.equals(o.getOrganizationId()))
                .orElseThrow(() -> new BusinessException(OrgErrorCode.ORG_050));
    }

    private OrganizationCustomFieldEntity findCustomFieldOrThrow(Long fieldId, Long orgId) {
        return customFieldRepository.findById(fieldId)
                .filter(f -> orgId.equals(f.getOrganizationId()))
                .orElseThrow(() -> new BusinessException(OrgErrorCode.ORG_051));
    }

    private void validateTextLength(String text, int maxLength) {
        if (text == null) return;
        String trimmed = text.trim();
        if (PlainTextValidator.containsHtml(trimmed)) {
            throw new BusinessException(OrgErrorCode.ORG_046);
        }
        if (codePointLength(trimmed) > maxLength) {
            throw new BusinessException(OrgErrorCode.ORG_046);
        }
    }

    private int codePointLength(String text) {
        return Character.codePointCount(text, 0, text.length());
    }
}
