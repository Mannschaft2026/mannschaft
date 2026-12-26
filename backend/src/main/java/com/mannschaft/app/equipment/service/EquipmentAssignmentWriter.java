package com.mannschaft.app.equipment.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.equipment.EquipmentErrorCode;
import com.mannschaft.app.equipment.EquipmentScopeType;
import com.mannschaft.app.equipment.EquipmentStatus;
import com.mannschaft.app.equipment.dto.AssignEquipmentRequest;
import com.mannschaft.app.equipment.dto.AssignmentResponse;
import com.mannschaft.app.equipment.dto.BulkAssignRequest;
import com.mannschaft.app.equipment.dto.BulkAssignResponse;
import com.mannschaft.app.equipment.dto.BulkReturnRequest;
import com.mannschaft.app.equipment.dto.BulkReturnResponse;
import com.mannschaft.app.equipment.dto.ConsumeEquipmentRequest;
import com.mannschaft.app.equipment.dto.ConsumeResponse;
import com.mannschaft.app.equipment.dto.ReturnEquipmentRequest;
import com.mannschaft.app.equipment.dto.ReturnResponse;
import com.mannschaft.app.equipment.entity.EquipmentAssignmentEntity;
import com.mannschaft.app.equipment.entity.EquipmentItemEntity;
import com.mannschaft.app.equipment.repository.EquipmentAssignmentRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * スコープの認可後に、備品と貸出記録の更新だけを同一取引で実行する。
 * 同じ備品の書き込みは備品行を最初にロックし、待機前のスナップショットで貸出状態を判定しない。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class EquipmentAssignmentWriter {

    private final EquipmentItemService itemService;
    private final EquipmentAssignmentRepository assignmentRepository;
    @Qualifier("wallClock")
    private final Clock clock;

    /** 対象備品をロックし、貸出記録と在庫を同じ取引で更新する。 */
    @Transactional
    AssignmentResponse assign(EquipmentScopeType scopeType, Long scopeId, Long itemId,
                              Long currentUserId, AssignEquipmentRequest request) {
        EquipmentItemEntity item = lockItem(scopeType, scopeId, itemId);
        validateItemAvailable(item);
        if (item.getAvailableQuantity() < request.getQuantity()) {
            throw new BusinessException(EquipmentErrorCode.INSUFFICIENT_STOCK);
        }

        EquipmentAssignmentEntity assignment = EquipmentAssignmentEntity.builder()
                .equipmentItemId(item.getId())
                .assignedToUserId(request.getAssignedToUserId())
                .assignedByUserId(currentUserId)
                .quantity(request.getQuantity())
                .assignedAt(LocalDateTime.now(clock))
                .expectedReturnAt(request.getExpectedReturnAt())
                .note(request.getNote())
                .build();

        EquipmentAssignmentEntity saved = assignmentRepository.save(assignment);
        item.addAssignedQuantity(request.getQuantity());

        log.info("備品貸出: itemId={}, userId={}, quantity={}", item.getId(), request.getAssignedToUserId(), request.getQuantity());

        return new AssignmentResponse(
                saved.getId(),
                item.getId(),
                item.getName(),
                request.getAssignedToUserId(),
                null, // ユーザー表示名は NameResolverService 連携時に解決予定
                saved.getQuantity(),
                saved.getAssignedAt(),
                saved.getExpectedReturnAt(),
                null,
                saved.getNote()
        );
    }

    /** 備品行を先にロックし、紐付け・返却資格・返却状態の順で確認する。 */
    @Transactional
    ReturnResponse returnAssignment(EquipmentScopeType scopeType, Long scopeId, Long itemId,
                                    Long currentUserId, boolean canReturnForOthers,
                                    ReturnEquipmentRequest request) {
        EquipmentItemEntity item = lockItem(scopeType, scopeId, itemId);
        EquipmentAssignmentEntity assignment = assignmentRepository.findById(request.getAssignmentId())
                .orElseThrow(() -> new BusinessException(EquipmentErrorCode.ASSIGNMENT_NOT_FOUND));

        if (!assignment.getEquipmentItemId().equals(item.getId())) {
            // 他備品の貸出記録の存在を明かさない（不在IDと同一応答。CMP-260821-1027）。
            throw new BusinessException(EquipmentErrorCode.ASSIGNMENT_NOT_FOUND);
        }
        if (!canReturnForOthers && !currentUserId.equals(assignment.getAssignedToUserId())) {
            throw new BusinessException(EquipmentErrorCode.NOT_OWN_ASSIGNMENT);
        }
        if (assignment.isReturned()) {
            throw new BusinessException(EquipmentErrorCode.ALREADY_RETURNED);
        }

        assignment.markReturned(currentUserId, request.getNote());

        item.subtractAssignedQuantity(assignment.getQuantity());

        log.info("備品返却: itemId={}, assignmentId={}", item.getId(), assignment.getId());

        return new ReturnResponse(
                assignment.getId(),
                assignment.getReturnedAt(),
                item.getStatus().name(),
                item.getAvailableQuantity()
        );
    }

    /** 対象備品の在庫をロックし、消費記録と在庫を同じ取引で更新する。 */
    @Transactional
    ConsumeResponse consume(EquipmentScopeType scopeType, Long scopeId, Long itemId,
                            Long currentUserId, ConsumeEquipmentRequest request) {
        EquipmentItemEntity item = lockItem(scopeType, scopeId, itemId);
        if (!item.getIsConsumable()) {
            throw new BusinessException(EquipmentErrorCode.NOT_CONSUMABLE);
        }
        int remaining = item.getQuantity() - item.getAssignedQuantity();
        if (remaining < request.getQuantity()) {
            throw new BusinessException(EquipmentErrorCode.INSUFFICIENT_STOCK);
        }

        LocalDateTime now = LocalDateTime.now(clock);
        EquipmentAssignmentEntity assignment = EquipmentAssignmentEntity.builder()
                .equipmentItemId(item.getId())
                .assignedToUserId(request.getConsumedByUserId())
                .assignedByUserId(currentUserId)
                .quantity(request.getQuantity())
                .assignedAt(now)
                .returnedAt(now) // 消耗品は即時消費扱い
                .returnedByUserId(currentUserId)
                .note(request.getNote())
                .build();

        assignmentRepository.save(assignment);
        item.consumeQuantity(request.getQuantity());

        log.info("消耗品消費: itemId={}, quantity={}, remaining={}", item.getId(), request.getQuantity(), item.getQuantity());

        return new ConsumeResponse(
                item.getId(),
                item.getName(),
                request.getQuantity(),
                item.getQuantity(),
                now
        );
    }

    /** 一括貸出も単件貸出と同じ備品ロックを先に取る。 */
    @Transactional
    BulkAssignResponse bulkAssign(EquipmentScopeType scopeType, Long scopeId, Long itemId,
                                  Long currentUserId, BulkAssignRequest request) {
        EquipmentItemEntity item = lockItem(scopeType, scopeId, itemId);
        validateItemAvailable(item);
        long requestedQuantity = request.getAssignments().stream()
                .mapToLong(BulkAssignRequest.BulkAssignEntry::getQuantity)
                .sum();

        if (item.getAvailableQuantity() < requestedQuantity) {
            throw new BusinessException(EquipmentErrorCode.INSUFFICIENT_STOCK);
        }

        int totalQty = Math.toIntExact(requestedQuantity);
        LocalDateTime now = LocalDateTime.now(clock);
        List<EquipmentAssignmentEntity> assignments = request.getAssignments().stream()
                .<EquipmentAssignmentEntity>map(entry -> EquipmentAssignmentEntity.builder()
                        .equipmentItemId(item.getId())
                        .assignedToUserId(entry.getAssignedToUserId())
                        .assignedByUserId(currentUserId)
                        .quantity(entry.getQuantity())
                        .assignedAt(now)
                        .expectedReturnAt(request.getExpectedReturnAt())
                        .note(request.getNote())
                        .build())
                .toList();
        List<BulkAssignResponse.BulkAssignEntry> entries = assignmentRepository.saveAll(assignments).stream()
                .map(saved -> new BulkAssignResponse.BulkAssignEntry(
                        saved.getId(), saved.getAssignedToUserId(), saved.getQuantity()))
                .toList();

        item.addAssignedQuantity(totalQty);

        log.info("一括貸出: itemId={}, count={}, totalQty={}", item.getId(), entries.size(), totalQty);

        return new BulkAssignResponse(
                entries.size(),
                totalQty,
                item.getStatus().name(),
                item.getAvailableQuantity(),
                entries
        );
    }

    /** 一括返却も単件返却と同じ備品ロックを先に取る。 */
    @Transactional
    BulkReturnResponse bulkReturn(EquipmentScopeType scopeType, Long scopeId, Long itemId,
                                  Long currentUserId, BulkReturnRequest request) {
        EquipmentItemEntity item = lockItem(scopeType, scopeId, itemId);
        var assignmentIds = new LinkedHashSet<>(request.getAssignmentIds());
        if (assignmentIds.contains(null)) {
            throw new BusinessException(EquipmentErrorCode.ASSIGNMENT_NOT_FOUND);
        }
        List<EquipmentAssignmentEntity> assignments = assignmentRepository.findAllById(assignmentIds);
        // 返却済みの診断より先に全件の所属を確認し、他備品と不在で同じ応答を返す。
        if (assignments.size() != assignmentIds.size()
                || assignments.stream().anyMatch(a -> !item.getId().equals(a.getEquipmentItemId()))) {
            throw new BusinessException(EquipmentErrorCode.ASSIGNMENT_NOT_FOUND);
        }
        for (EquipmentAssignmentEntity a : assignments) {
            if (a.isReturned()) {
                throw new BusinessException(EquipmentErrorCode.ALREADY_RETURNED);
            }
        }

        LocalDateTime now = LocalDateTime.now(clock);
        int totalReturnedQty = 0;

        for (EquipmentAssignmentEntity a : assignments) {
            a.markReturned(currentUserId, request.getNote());
            totalReturnedQty += a.getQuantity();
        }

        item.subtractAssignedQuantity(totalReturnedQty);

        log.info("一括返却: itemId={}, count={}, totalQty={}", item.getId(), assignments.size(), totalReturnedQty);

        return new BulkReturnResponse(
                assignments.size(),
                now,
                item.getStatus().name(),
                item.getAvailableQuantity()
        );
    }

    private EquipmentItemEntity lockItem(EquipmentScopeType scopeType, Long scopeId, Long itemId) {
        return switch (scopeType) {
            case TEAM -> itemService.lockTeamItemOrThrow(scopeId, itemId);
            case ORGANIZATION -> itemService.lockOrgItemOrThrow(scopeId, itemId);
        };
    }

    private void validateItemAvailable(EquipmentItemEntity item) {
        if (item.getStatus() == EquipmentStatus.MAINTENANCE || item.getStatus() == EquipmentStatus.RETIRED) {
            throw new BusinessException(EquipmentErrorCode.ITEM_NOT_AVAILABLE);
        }
    }
}
