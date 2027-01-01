package com.mannschaft.app.equipment.service;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.equipment.EquipmentErrorCode;
import com.mannschaft.app.equipment.EquipmentMapper;
import com.mannschaft.app.equipment.EquipmentScopeType;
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
import com.mannschaft.app.equipment.repository.EquipmentAssignmentRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;

/**
 * 備品貸出・返却サービス。貸出・返却・消費・一括操作・履歴取得・遅延一覧を担当する。
 */
@Service
@RequiredArgsConstructor
public class EquipmentAssignmentService {

    private final EquipmentAssignmentRepository assignmentRepository;
    private final EquipmentItemService itemService;
    private final EquipmentAssignmentWriter writer;
    private final EquipmentMapper equipmentMapper;
    private final AccessControlService accessControlService;
    /** 中身を返す読み取りの在籍確認は共通の門を通す（チーム公開範囲を閲覧上限にする。CMP-261124-0159 PR-W2）。 */
    private final ScopeContentAccessGate scopeContentAccessGate;
    private final EquipmentWriteLifecycle lifecycle;

    // ===================== 貸出 =====================

    /**
     * チーム備品を貸出する。
     */
    public AssignmentResponse assignForTeam(Long teamId, Long itemId, Long currentUserId,
                                            AssignEquipmentRequest request) {
        var snapshot = lifecycle.capture(EquipmentScopeType.TEAM, teamId);
        itemService.findTeamItemOrThrow(teamId, itemId);
        accessControlService.checkAdminOrAbove(currentUserId, teamId, "TEAM");
        checkAssignee(request.getAssignedToUserId(), teamId, EquipmentScopeType.TEAM);
        lifecycle.requireLiveParent(snapshot);
        return lifecycle.execute(snapshot, () -> writer.assign(EquipmentScopeType.TEAM, teamId, itemId, currentUserId, request));
    }

    /**
     * 組織備品を貸出する。
     */
    public AssignmentResponse assignForOrganization(Long orgId, Long itemId, Long currentUserId,
                                                     AssignEquipmentRequest request) {
        var snapshot = lifecycle.capture(EquipmentScopeType.ORGANIZATION, orgId);
        itemService.findOrgItemOrThrow(orgId, itemId);
        accessControlService.checkAdminOrAbove(currentUserId, orgId, "ORGANIZATION");
        checkAssignee(request.getAssignedToUserId(), orgId, EquipmentScopeType.ORGANIZATION);
        lifecycle.requireLiveParent(snapshot);
        return lifecycle.execute(snapshot, () -> writer.assign(EquipmentScopeType.ORGANIZATION, orgId, itemId, currentUserId, request));
    }

    // ===================== 返却 =====================

    /**
     * チーム備品を返却する。
     */
    public ReturnResponse returnForTeam(Long teamId, Long itemId, Long currentUserId,
                                         ReturnEquipmentRequest request) {
        var snapshot = lifecycle.capture(EquipmentScopeType.TEAM, teamId);
        itemService.findTeamItemOrThrow(teamId, itemId);
        boolean canReturnForOthers = checkReturnAccess(currentUserId, teamId, EquipmentScopeType.TEAM);
        lifecycle.requireLiveParent(snapshot);
        return lifecycle.execute(snapshot, () -> writer.returnAssignment(EquipmentScopeType.TEAM, teamId, itemId, currentUserId,
                canReturnForOthers, request));
    }

    /**
     * 組織備品を返却する。
     */
    public ReturnResponse returnForOrganization(Long orgId, Long itemId, Long currentUserId,
                                                 ReturnEquipmentRequest request) {
        var snapshot = lifecycle.capture(EquipmentScopeType.ORGANIZATION, orgId);
        itemService.findOrgItemOrThrow(orgId, itemId);
        boolean canReturnForOthers = checkReturnAccess(currentUserId, orgId, EquipmentScopeType.ORGANIZATION);
        lifecycle.requireLiveParent(snapshot);
        return lifecycle.execute(snapshot, () -> writer.returnAssignment(EquipmentScopeType.ORGANIZATION, orgId, itemId, currentUserId,
                canReturnForOthers, request));
    }

    // ===================== 履歴 =====================

    /**
     * チーム備品の貸出・返却履歴を取得する。
     */
    public Page<AssignmentResponse> getHistoryForTeam(Long teamId, Long itemId, Long actorUserId, Pageable pageable) {
        itemService.findTeamItemOrThrow(teamId, itemId);
        return getHistory(itemId, actorUserId, teamId, EquipmentScopeType.TEAM, pageable);
    }

    /**
     * 組織備品の貸出・返却履歴を取得する。
     */
    public Page<AssignmentResponse> getHistoryForOrganization(Long orgId, Long itemId, Long actorUserId, Pageable pageable) {
        itemService.findOrgItemOrThrow(orgId, itemId);
        return getHistory(itemId, actorUserId, orgId, EquipmentScopeType.ORGANIZATION, pageable);
    }

    // ===================== 遅延一覧 =====================

    /**
     * チーム備品の返却遅延一覧を取得する。
     */
    @Transactional(readOnly = true)
    public Page<AssignmentResponse> getOverdueForTeam(Long teamId, Long actorUserId, Pageable pageable) {
        scopeContentAccessGate.checkScopeContentAccess(actorUserId, teamId, "TEAM");
        Page<EquipmentAssignmentEntity> page =
                assignmentRepository.findOverdueByTeamId(teamId, LocalDate.now(), pageable);
        return page.map(equipmentMapper::toAssignmentResponse);
    }

    /**
     * 組織備品の返却遅延一覧を取得する。
     */
    @Transactional(readOnly = true)
    public Page<AssignmentResponse> getOverdueForOrganization(Long orgId, Long actorUserId, Pageable pageable) {
        scopeContentAccessGate.checkScopeContentAccess(actorUserId, orgId, "ORGANIZATION");
        Page<EquipmentAssignmentEntity> page =
                assignmentRepository.findOverdueByOrganizationId(orgId, LocalDate.now(), pageable);
        return page.map(equipmentMapper::toAssignmentResponse);
    }

    // ===================== 自分の貸出一覧 =====================

    /**
     * 自分が借りている備品一覧を取得する（全スコープ横断）。
     */
    @Transactional(readOnly = true)
    public Page<AssignmentResponse> getMyAssignments(Long userId, Pageable pageable) {
        Page<EquipmentAssignmentEntity> page =
                assignmentRepository.findByAssignedToUserIdAndReturnedAtIsNullOrderByAssignedAtDesc(userId, pageable);
        return page.map(equipmentMapper::toAssignmentResponse);
    }

    // ===================== 消耗品消費 =====================

    /**
     * チーム備品の消耗品を消費する。
     */
    public ConsumeResponse consumeForTeam(Long teamId, Long itemId, Long currentUserId,
                                           ConsumeEquipmentRequest request) {
        var snapshot = lifecycle.capture(EquipmentScopeType.TEAM, teamId);
        itemService.findTeamItemOrThrow(teamId, itemId);
        accessControlService.checkAdminOrAbove(currentUserId, teamId, "TEAM");
        lifecycle.requireLiveParent(snapshot);
        return lifecycle.execute(snapshot, () -> writer.consume(EquipmentScopeType.TEAM, teamId, itemId, currentUserId, request));
    }

    /**
     * 組織備品の消耗品を消費する。
     */
    public ConsumeResponse consumeForOrganization(Long orgId, Long itemId, Long currentUserId,
                                                   ConsumeEquipmentRequest request) {
        var snapshot = lifecycle.capture(EquipmentScopeType.ORGANIZATION, orgId);
        itemService.findOrgItemOrThrow(orgId, itemId);
        accessControlService.checkAdminOrAbove(currentUserId, orgId, "ORGANIZATION");
        lifecycle.requireLiveParent(snapshot);
        return lifecycle.execute(snapshot, () -> writer.consume(EquipmentScopeType.ORGANIZATION, orgId, itemId, currentUserId, request));
    }

    // ===================== 一括貸出 =====================

    /**
     * チーム備品を一括貸出する。
     */
    public BulkAssignResponse bulkAssignForTeam(Long teamId, Long itemId, Long currentUserId,
                                                 BulkAssignRequest request) {
        var snapshot = lifecycle.capture(EquipmentScopeType.TEAM, teamId);
        itemService.findTeamItemOrThrow(teamId, itemId);
        accessControlService.checkAdminOrAbove(currentUserId, teamId, "TEAM");
        lifecycle.requireLiveParent(snapshot);
        return lifecycle.execute(snapshot, () -> writer.bulkAssign(EquipmentScopeType.TEAM, teamId, itemId, currentUserId, request));
    }

    /**
     * 組織備品を一括貸出する。
     */
    public BulkAssignResponse bulkAssignForOrganization(Long orgId, Long itemId, Long currentUserId,
                                                         BulkAssignRequest request) {
        var snapshot = lifecycle.capture(EquipmentScopeType.ORGANIZATION, orgId);
        itemService.findOrgItemOrThrow(orgId, itemId);
        accessControlService.checkAdminOrAbove(currentUserId, orgId, "ORGANIZATION");
        lifecycle.requireLiveParent(snapshot);
        return lifecycle.execute(snapshot, () -> writer.bulkAssign(EquipmentScopeType.ORGANIZATION, orgId, itemId, currentUserId, request));
    }

    // ===================== 一括返却 =====================

    /**
     * チーム備品を一括返却する。
     */
    public BulkReturnResponse bulkReturnForTeam(Long teamId, Long itemId, Long currentUserId,
                                                 BulkReturnRequest request) {
        var snapshot = lifecycle.capture(EquipmentScopeType.TEAM, teamId);
        itemService.findTeamItemOrThrow(teamId, itemId);
        accessControlService.checkAdminOrAbove(currentUserId, teamId, "TEAM");
        lifecycle.requireLiveParent(snapshot);
        return lifecycle.execute(snapshot, () -> writer.bulkReturn(EquipmentScopeType.TEAM, teamId, itemId, currentUserId, request));
    }

    /**
     * 組織備品を一括返却する。
     */
    public BulkReturnResponse bulkReturnForOrganization(Long orgId, Long itemId, Long currentUserId,
                                                         BulkReturnRequest request) {
        var snapshot = lifecycle.capture(EquipmentScopeType.ORGANIZATION, orgId);
        itemService.findOrgItemOrThrow(orgId, itemId);
        accessControlService.checkAdminOrAbove(currentUserId, orgId, "ORGANIZATION");
        lifecycle.requireLiveParent(snapshot);
        return lifecycle.execute(snapshot, () -> writer.bulkReturn(EquipmentScopeType.ORGANIZATION, orgId, itemId, currentUserId, request));
    }

    // ===================== 内部ヘルパー =====================

    private void checkAssignee(Long userId, Long scopeId, EquipmentScopeType scopeType) {
        if (!accessControlService.isActiveUser(userId)) {
            throw new BusinessException(CommonErrorCode.COMMON_005);
        }
        if (!accessControlService.isRegularMemberOrAbove(userId, scopeId, scopeType.name())) {
            throw new BusinessException(EquipmentErrorCode.USER_NOT_IN_SCOPE);
        }
    }

    /** 返却資格を確認し、他者の貸出も返せる管理者かを返す。 */
    private boolean checkReturnAccess(Long userId, Long scopeId, EquipmentScopeType scopeType) {
        if (accessControlService.isAdminOrAbove(userId, scopeId, scopeType.name())) {
            return true;
        }
        if (!accessControlService.isActiveUser(userId)) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
        accessControlService.checkRegularMemberOrAbove(userId, scopeId, scopeType.name());
        return false;
    }

    private Page<AssignmentResponse> getHistory(Long itemId, Long actorUserId, Long scopeId,
                                                EquipmentScopeType scopeType, Pageable pageable) {
        scopeContentAccessGate.checkScopeContentAccess(actorUserId, scopeId, scopeType.name());
        if (accessControlService.isAdminOrAbove(actorUserId, scopeId, scopeType.name())) {
            return assignmentRepository.findByEquipmentItemIdOrderByAssignedAtDescIdDesc(itemId, pageable)
                    .map(equipmentMapper::toAssignmentResponse);
        }
        if (!accessControlService.isRegularMemberOrAbove(actorUserId, scopeId, scopeType.name())) {
            // 閲覧上限が許すサポーターには、履歴データを公開せずページ取得の契約を維持する。
            return Page.empty(pageable);
        }
        return assignmentRepository.findByEquipmentItemIdAndAssignedToUserIdOrderByAssignedAtDescIdDesc(
                        itemId, actorUserId, pageable)
                .map(equipmentMapper::toAssignmentResponse);
    }
}
