package com.mannschaft.app.service.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleKind;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService.ExpectedGeneration;
import com.mannschaft.app.service.dto.BulkCreateResponse;
import com.mannschaft.app.service.dto.BulkCreateServiceRecordRequest;
import com.mannschaft.app.service.dto.ConfirmResponse;
import com.mannschaft.app.service.dto.CreateServiceRecordRequest;
import com.mannschaft.app.service.dto.DuplicateServiceRecordRequest;
import com.mannschaft.app.service.dto.ServiceRecordResponse;
import com.mannschaft.app.service.dto.UpdateServiceRecordRequest;
import com.mannschaft.app.team.service.TeamWaiverScopeLifecycleQuery;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.function.Supplier;

/** 既存のサービス記録管理認可を、書込時に照合するチーム削除世代に結び付ける。 */
@Service
@RequiredArgsConstructor
public class ServiceRecordWriteAccessGuard {

    private final ServiceRecordService records;
    private final ScopeLifecycleLockService locks;
    private final TeamWaiverScopeLifecycleQuery teams;

    public ServiceRecordResponse createRecord(Long teamId, Long actorId, CreateServiceRecordRequest request) {
        return write(teamId, actorId, () -> records.createRecord(teamId, actorId, request));
    }

    public BulkCreateResponse bulkCreate(Long teamId, Long actorId, BulkCreateServiceRecordRequest request) {
        // 共通ロックの拒否は一括処理より外で返し、BEST_EFFORT の行単位FAILEDに変換させない。
        return write(teamId, actorId, () -> records.bulkCreate(teamId, actorId, request));
    }

    public ServiceRecordResponse updateRecord(Long teamId, Long id, Long actorId, UpdateServiceRecordRequest request) {
        return writeExisting(teamId, id, actorId, () -> records.updateRecord(teamId, id, actorId, request));
    }

    public ConfirmResponse confirmRecord(Long teamId, Long id, Long actorId) {
        return writeExisting(teamId, id, actorId, () -> records.confirmRecord(teamId, id, actorId));
    }

    public void deleteRecord(Long teamId, Long id, Long actorId) {
        writeExisting(teamId, id, actorId, () -> {
            records.deleteRecord(teamId, id, actorId);
            return null;
        });
    }

    public ServiceRecordResponse duplicateRecord(Long teamId, Long id, Long actorId, DuplicateServiceRecordRequest request) {
        return writeExisting(teamId, id, actorId, () -> records.duplicateRecord(teamId, id, actorId, request));
    }

    private <T> T writeExisting(Long teamId, Long recordId, Long actorId, Supplier<T> operation) {
        // 記録と入口のチームが一致しない場合は、親の状態や認可を返す前に従来の404を返す。
        Long recordTeamId = records.findRecordOrThrow(teamId, recordId).getTeamId();
        return write(recordTeamId, actorId, operation);
    }

    private <T> T write(Long teamId, Long actorId, Supplier<T> operation) {
        long generation = locks.readGeneration(ScopeLifecycleKind.TEAM, teamId);
        records.requireAdminWithinCap(actorId, teamId, ScopeLifecycleKind.TEAM.name());
        if (teams.readCommittedState(teamId).filter(scope -> !scope.deleted()).isEmpty()) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
        return locks.withLockedGeneration(
                new ExpectedGeneration(ScopeLifecycleKind.TEAM, teamId, generation, CommonErrorCode.COMMON_002),
                operation);
    }
}
