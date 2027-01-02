package com.mannschaft.app.membership.service;

import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService.ExpectedGeneration;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.membership.dto.MemberCalendarColorResponse;
import com.mannschaft.app.membership.entity.ScopeMemberCalendarSettingEntity;
import com.mannschaft.app.membership.repository.ScopeMemberCalendarSettingRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 対象メンバー確認後の色設定を、親スコープの論理削除と同じ共通ロックで直列化する。 */
@Service
@RequiredArgsConstructor
class ScopeMemberCalendarSettingWriter {

    private final ScopeMemberCalendarSettingRepository repository;
    private final ScopeLifecycleLockService lifecycleLockService;

    @Transactional
    public MemberCalendarColorResponse override(ExpectedGeneration scope, ScopeType scopeType, Long userId,
                                                 String normalizedColor) {
        lifecycleLockService.lockAndCheckGeneration(scope.kind(), scope.id(), scope.generation(), scope.rejectionCode());
        var setting = repository.findByScopeTypeAndScopeIdAndUserId(scopeType, scope.id(), userId)
                .orElseGet(() -> ScopeMemberCalendarSettingEntity.builder()
                        .scopeType(scopeType).scopeId(scope.id()).userId(userId).calendarColor(normalizedColor).build());
        setting.updateCalendarColor(normalizedColor);
        repository.save(setting);
        return new MemberCalendarColorResponse(userId, normalizedColor, true);
    }

    @Transactional
    public MemberCalendarColorResponse reset(ExpectedGeneration scope, ScopeType scopeType, Long userId) {
        lifecycleLockService.lockAndCheckGeneration(scope.kind(), scope.id(), scope.generation(), scope.rejectionCode());
        repository.deleteByScopeTypeAndScopeIdAndUserId(scopeType, scope.id(), userId);
        return new MemberCalendarColorResponse(userId,
                ScopeMemberCalendarSettingService.fallback(scopeType, scope.id(), userId), false);
    }
}
