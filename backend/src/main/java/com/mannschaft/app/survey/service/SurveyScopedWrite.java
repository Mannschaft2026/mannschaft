package com.mannschaft.app.survey.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleKind;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService.ExpectedGeneration;
import com.mannschaft.app.organization.service.OrganizationWaiverScopeLifecycleQuery;
import com.mannschaft.app.survey.SurveyErrorCode;
import com.mannschaft.app.team.service.TeamWaiverScopeLifecycleQuery;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.function.Supplier;

/** 利用者のアンケート変更を、スコープの論理削除と同じ共通行で直列化する。 */
@Service
@RequiredArgsConstructor
public class SurveyScopedWrite {

    private final ScopeLifecycleLockService locks;
    private final TeamWaiverScopeLifecycleQuery teams;
    private final OrganizationWaiverScopeLifecycleQuery organizations;
    private final SurveyWriteTransaction transaction;

    public <T> T execute(String scopeType, Long scopeId, Runnable authorize, Supplier<T> write) {
        ScopeLifecycleKind kind = ScopeLifecycleKind.valueOf(scopeType);
        long generation = locks.readGeneration(kind, scopeId);
        authorize.run();
        var parent = switch (kind) {
            case TEAM -> teams.readCommittedState(scopeId);
            case ORGANIZATION -> organizations.readCommittedState(scopeId);
        };
        if (parent.isEmpty() || parent.get().deleted()) {
            throw new BusinessException(SurveyErrorCode.SURVEY_NOT_FOUND);
        }
        return transaction.execute(new ExpectedGeneration(kind, scopeId, generation, SurveyErrorCode.SURVEY_NOT_FOUND),
                write);
    }
}
