package com.mannschaft.app.bulletin.service;

import com.mannschaft.app.bulletin.BulletinErrorCode;
import com.mannschaft.app.bulletin.ScopeType;
import com.mannschaft.app.bulletin.dto.CategoryResponse;
import com.mannschaft.app.bulletin.dto.CreateCategoryRequest;
import com.mannschaft.app.bulletin.dto.DeleteCategoryResponse;
import com.mannschaft.app.bulletin.dto.UpdateCategoryRequest;
import com.mannschaft.app.bulletin.entity.BulletinCategoryEntity;
import com.mannschaft.app.bulletin.repository.BulletinCategoryRepository;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleKind;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService.ExpectedGeneration;
import com.mannschaft.app.organization.service.OrganizationWaiverScopeLifecycleQuery;
import com.mannschaft.app.team.service.TeamWaiverScopeLifecycleQuery;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.UUID;
import java.util.function.Supplier;

/** 掲示板カテゴリの認可を業務取引の外で行い、チーム・組織の論理削除と書き込みを直列化する。 */
@Service
@RequiredArgsConstructor
public class BulletinCategoryWriteFacade {

    private final BulletinCategoryService categories;
    private final BulletinCategoryRepository categoryRepository;
    private final BulletinAccessGuard accessGuard;
    private final ScopeLifecycleLockService locks;
    private final TeamWaiverScopeLifecycleQuery teams;
    private final OrganizationWaiverScopeLifecycleQuery organizations;
    private final BulletinCategoryWriteTransaction transaction;

    public CategoryResponse createCategory(ScopeType type, Long scopeId, Long userId, CreateCategoryRequest request) {
        if (!usesLifecycleLock(type)) {
            return categories.createCategory(type, scopeId, userId, request);
        }
        ExpectedGeneration expected = capture(type, scopeId);
        accessGuard.checkMembershipForWrite(userId, type, scopeId);
        accessGuard.requireManageContent(userId, type, scopeId);
        return write(expected, () -> categories.createCategoryAfterAuthorization(type, scopeId, userId, request));
    }

    public CategoryResponse updateCategory(ScopeType type, Long scopeId, Long categoryId, Long userId,
            UpdateCategoryRequest request) {
        if (!usesLifecycleLock(type)) {
            return categories.updateCategory(type, scopeId, categoryId, userId, request);
        }
        ExpectedGeneration expected = capture(type, scopeId);
        accessGuard.checkScopeContentAccess(userId, type, scopeId);
        accessGuard.requireManageContent(userId, type, scopeId);
        return write(expected, () -> categories.updateCategoryAfterAuthorization(type, scopeId, categoryId, request));
    }

    public DeleteCategoryResponse deleteCategory(ScopeType type, Long scopeId, Long categoryId, Long userId) {
        if (!usesLifecycleLock(type)) {
            return categories.deleteCategory(type, scopeId, categoryId, userId);
        }
        ExpectedGeneration expected = capture(type, scopeId);
        accessGuard.checkMembershipForWrite(userId, type, scopeId);
        accessGuard.requireManageContent(userId, type, scopeId);
        return write(expected, () -> categories.deleteCategoryAfterAuthorization(type, scopeId, categoryId));
    }

    public CategoryResponse createCategoryGlobal(ScopeType type, Long scopeId, UUID villageId, Long userId,
            CreateCategoryRequest request) {
        if (usesLifecycleLock(type)) {
            return createCategory(type, scopeId, userId, request);
        }
        return categories.createCategoryGlobal(type, scopeId, villageId, userId, request);
    }

    public CategoryResponse updateCategoryGlobal(Long categoryId, Long userId, UpdateCategoryRequest request) {
        BulletinCategoryEntity category = findCategory(categoryId);
        if (usesLifecycleLock(category.getScopeType())) {
            return updateCategory(category.getScopeType(), category.getScopeId(), categoryId, userId, request);
        }
        return categories.updateCategoryGlobal(categoryId, userId, request);
    }

    public DeleteCategoryResponse deleteCategoryGlobal(Long categoryId, Long userId) {
        BulletinCategoryEntity category = findCategory(categoryId);
        if (usesLifecycleLock(category.getScopeType())) {
            return deleteCategory(category.getScopeType(), category.getScopeId(), categoryId, userId);
        }
        return categories.deleteCategoryGlobal(categoryId, userId);
    }

    private BulletinCategoryEntity findCategory(Long categoryId) {
        return categoryRepository.findById(categoryId)
                .orElseThrow(() -> new BusinessException(BulletinErrorCode.CATEGORY_NOT_FOUND));
    }

    private static boolean usesLifecycleLock(ScopeType type) {
        return type == ScopeType.TEAM || type == ScopeType.ORGANIZATION;
    }

    private ExpectedGeneration capture(ScopeType type, Long scopeId) {
        ScopeLifecycleKind kind = ScopeLifecycleKind.valueOf(type.name());
        return new ExpectedGeneration(kind, scopeId, locks.readGeneration(kind, scopeId), CommonErrorCode.COMMON_002);
    }

    private <T> T write(ExpectedGeneration expected, Supplier<T> save) {
        var parent = switch (expected.kind()) {
            case TEAM -> teams.readCommittedState(expected.id());
            case ORGANIZATION -> organizations.readCommittedState(expected.id());
        };
        if (parent.isEmpty() || parent.get().deleted()) {
            throw new BusinessException(expected.rejectionCode());
        }
        return transaction.execute(expected, save);
    }
}
