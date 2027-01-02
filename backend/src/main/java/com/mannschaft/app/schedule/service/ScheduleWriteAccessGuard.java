package com.mannschaft.app.schedule.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.ScopeClosureState;
import com.mannschaft.app.common.activityschedule.ActivityScheduleFacade;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleKind;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService.ExpectedGeneration;
import com.mannschaft.app.organization.service.OrganizationWaiverScopeLifecycleQuery;
import com.mannschaft.app.schedule.dto.CreateScheduleRequest;
import com.mannschaft.app.schedule.dto.ScheduleResponse;
import com.mannschaft.app.schedule.dto.UpdateScheduleRequest;
import com.mannschaft.app.schedule.entity.ScheduleEntity;
import com.mannschaft.app.team.service.TeamWaiverScopeLifecycleQuery;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** 通常予定の認可を親の論理削除世代に結び、既存の書込全体を共通ロックで保護する。 */
@Service
@RequiredArgsConstructor
public class ScheduleWriteAccessGuard {

    private final ScheduleService schedules;
    private final ActivityScheduleFacade activitySchedules;
    private final ScopeLifecycleLockService locks;
    private final TeamWaiverScopeLifecycleQuery teams;
    private final OrganizationWaiverScopeLifecycleQuery organizations;

    public ScheduleResponse create(CreateScheduleRequest request, ScopeLifecycleKind kind, Long scopeId, Long userId) {
        ExpectedGeneration expected = capture(kind, scopeId);
        schedules.checkManagementScopeAccess(userId, scopeId, kind.name());
        return save(expected, () -> schedules.createSchedule(request, scopeId, kind.name(), userId));
    }

    public ScheduleResponse update(Long id, String routeType, Long routeScopeId, Long userId,
            UpdateScheduleRequest request, String updateScope) {
        // URLのスコープではなく対象予定の実スコープで認可する従来の契約を保つ。
        return writeExisting(id, schedule -> schedules.checkScheduleManagementAccess(schedule, userId),
                () -> activitySchedules.update(id, routeType, routeScopeId, userId, request, updateScope));
    }

    public void delete(Long id, String updateScope, Long userId) {
        writeExisting(id, schedule -> {
            schedules.checkScheduleManagementAccess(schedule, userId);
            schedules.checkMemberScheduleDeleteAccess(schedule, userId);
        }, () -> {
            schedules.deleteSchedule(id, updateScope, userId);
            return null;
        });
    }

    public void cancel(Long id, Long userId) {
        writeExisting(id, schedule -> schedules.checkScopeAdminAccess(schedule, userId), () -> {
            schedules.cancelSchedule(id, userId);
            return null;
        });
    }

    public ScheduleResponse duplicate(Long id, Long userId) {
        return writeExisting(id, schedule -> schedules.checkScheduleManagementAccess(schedule, userId),
                () -> schedules.duplicateSchedule(id, userId));
    }

    private <T> T writeExisting(Long id, Consumer<ScheduleEntity> authorize, Supplier<T> operation) {
        ScheduleEntity schedule = schedules.findScheduleOrThrow(id);
        ExpectedGeneration expected = null;
        if (schedule.isTeamScope()) {
            expected = capture(ScopeLifecycleKind.TEAM, schedule.getTeamId());
        } else if (schedule.isOrganizationScope()) {
            expected = capture(ScopeLifecycleKind.ORGANIZATION, schedule.getOrganizationId());
        }
        authorize.accept(schedule);
        return expected == null ? operation.get() : save(expected, operation);
    }

    private ExpectedGeneration capture(ScopeLifecycleKind kind, Long scopeId) {
        return new ExpectedGeneration(kind, scopeId, locks.readGeneration(kind, scopeId), CommonErrorCode.COMMON_002);
    }

    private <T> T save(ExpectedGeneration expected, Supplier<T> operation) {
        Optional<ScopeClosureState> state = switch (expected.kind()) {
            case TEAM -> teams.readCommittedState(expected.id());
            case ORGANIZATION -> organizations.readCommittedState(expected.id());
        };
        if (state.filter(scope -> !scope.deleted()).isEmpty()) {
            throw new BusinessException(expected.rejectionCode());
        }
        return locks.withLockedGeneration(expected, operation);
    }
}
