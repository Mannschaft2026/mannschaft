package com.mannschaft.app.shiftbudget.service;

import com.mannschaft.app.auth.service.AuditLogService;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.shiftbudget.ShiftBudgetConsumptionStatus;
import com.mannschaft.app.shiftbudget.ShiftBudgetErrorCode;
import com.mannschaft.app.shiftbudget.ShiftBudgetFeatureService;
import com.mannschaft.app.shiftbudget.dto.AllocationCreateRequest;
import com.mannschaft.app.shiftbudget.dto.AllocationListResponse;
import com.mannschaft.app.shiftbudget.dto.AllocationResponse;
import com.mannschaft.app.shiftbudget.dto.AllocationUpdateRequest;
import com.mannschaft.app.shiftbudget.entity.ShiftBudgetAllocationEntity;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetAllocationRepository;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetConsumptionRepository;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetConsumptionRepository.ConfirmedAggregateRow;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetRateQueryRepository;
import com.mannschaft.app.todo.repository.ProjectRepository;
import jakarta.persistence.OptimisticLockException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * F08.7 シフト予算割当 CRUD サービス（Phase 9-β）。
 *
 * <p>API #1〜#4 を担う。設計書 F08.7 (v1.2) §5.2 / §6.2.1 / §9.1 / §9.2 / §9.5 / §11 に準拠。</p>
 *
 * <p><strong>重要</strong>: {@code findLiveByScope} の {@code SELECT FOR UPDATE} 重複チェックが
 * 真の防衛線となる。MySQL の UNIQUE は NULL 値を「異なる値」と扱うため、
 * Repository レベルの UNIQUE 制約は {@code team_id}/{@code project_id}/{@code deleted_at} が NULL の場合に
 * 機能しない。足軽1 では STORED 生成カラム ({@code teamIdUq} 等) で COALESCE 番兵値に変換して
 * UNIQUE 制約に組み込んでいるが、アプリ層の重複チェックも併用してダブルチェックする。</p>
 *
 * <p>権限:</p>
 * <ul>
 *   <li>一覧/詳細: {@code BUDGET_VIEW}（変更なし）</li>
 *   <li>作成/更新/削除: {@code BUDGET_ADMIN}（Phase 9-δ クリーンカット完了 — 旧 BUDGET_MANAGE は廃止）</li>
 * </ul>
 *
 * <p>Phase 9-δ クリーンカット完了: 設計書 §8.1 / §8.2 に従い CRUD は {@code BUDGET_ADMIN} 単独判定。
 * 旧 BUDGET_MANAGE 権限は F08.6 では引き続き使用するが、F08.7 では参照しない（マスター御裁可 Q3）。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ShiftBudgetAllocationService {

    private static final String DEFAULT_CURRENCY = "JPY";

    private final ShiftBudgetAllocationRepository allocationRepository;
    private final ShiftBudgetConsumptionRepository consumptionRepository;
    private final ShiftBudgetRateQueryRepository rateQueryRepository;
    private final ProjectRepository projectRepository;
    private final ShiftBudgetFeatureService featureService;
    private final AccessControlService accessControlService;
    private final AuditLogService auditLogService;

    // ====================================================================
    // 一覧 #1
    // ====================================================================

    /**
     * 組織配下の生存割当一覧をページング付きで取得する。
     *
     * <p>並びは {@code period_start} の降順、同じ日は {@code id} の降順。{@code total} は組織の生存割当の実件数で、
     * 一覧と同じ読み取り TX で数える。範囲外のページは {@code items} が空になる。</p>
     *
     * <p>権限: {@code BUDGET_VIEW}</p>
     */
    @Transactional(readOnly = true)
    public AllocationListResponse listAllocations(Long organizationId, int page, int size) {
        featureService.requireEnabled(organizationId);
        requireBudgetView(organizationId);

        int safeSize = Math.min(Math.max(size, 1), 100);
        int safePage = Math.max(page, 0);
        Pageable pageable = PageRequest.of(safePage, safeSize);

        List<ShiftBudgetAllocationEntity> entities =
                allocationRepository.findByOrganizationIdAndDeletedAtIsNullOrderByPeriodStartDescIdDesc(
                        organizationId, pageable);

        List<Long> ids = entities.stream().map(ShiftBudgetAllocationEntity::getId).toList();
        Map<Long, ConfirmedAggregateRow> confirmed = confirmedAggregates(ids);
        Map<Long, BigDecimal> confirmedYen = confirmedYen(ids);
        List<AllocationResponse> items = entities.stream()
                .map(entity -> toResponse(entity, entity.getId(), confirmed, confirmedYen))
                .toList();

        return AllocationListResponse.builder()
                .items(items)
                .page(safePage)
                .size(safeSize)
                .total(allocationRepository.countByOrganizationIdAndDeletedAtIsNull(organizationId))
                .build();
    }

    // ====================================================================
    // 詳細 #2
    // ====================================================================

    /**
     * 割当詳細を取得する。別組織IDを指定した場合は IDOR 対策で 404 を返す。
     *
     * <p>権限: {@code BUDGET_VIEW}</p>
     */
    /**
     * CMP-260909-2152（Codex r9 P2）: 更新応答の読み直し。更新の前後で訂正が確定して訂正番号が揃わなかったとき、段取り役
     * （{@code ShiftBudgetAllocationReadFacade#update}）が更新済みの割当を読み直すためだけに使う。認可は直前の更新 TX
     * （{@link #updateAllocation}）で確認済みなので、ここでは組織に属する生存割当であることだけを確かめる（別組織は 404）。
     */
    @Transactional(readOnly = true)
    AllocationResponse readAllocationAfterUpdate(Long organizationId, Long allocationId) {
        ShiftBudgetAllocationEntity entity = findOrThrow(allocationId, organizationId);
        return toResponse(entity, allocationId, confirmedAggregates(List.of(allocationId)),
                confirmedYen(List.of(allocationId)));
    }

    @Transactional(readOnly = true)
    public AllocationResponse getAllocation(Long organizationId, Long allocationId) {
        featureService.requireEnabled(organizationId);
        requireBudgetView(organizationId);

        ShiftBudgetAllocationEntity entity = findOrThrow(allocationId, organizationId);
        return toResponse(entity, allocationId, confirmedAggregates(List.of(allocationId)),
                confirmedYen(List.of(allocationId)));
    }

    // ====================================================================
    // 作成 #3
    // ====================================================================

    /**
     * 新規割当を作成する。
     *
     * <p>処理順序:</p>
     * <ol>
     *   <li>フィーチャーフラグ判定 → {@code BUDGET_MANAGE} 権限チェック</li>
     *   <li>{@code team_id} 指定時は組織所属検証（IDOR 対策）</li>
     *   <li>{@code project_id} 指定時はプロジェクト存在検証（Phase 9-γ 追加）</li>
     *   <li>バリデーション: {@code period_start ≤ period_end} / {@code allocated_amount ≥ 0}</li>
     *   <li>{@code SELECT FOR UPDATE} で同一スコープ（project_id 含む）生存重複をロック付きチェック</li>
     *   <li>INSERT</li>
     *   <li>監査ログ {@code SHIFT_BUDGET_ALLOCATION_CREATED}</li>
     * </ol>
     *
     * <p>Phase 9-γ: {@code project_id} を受け付け開始。NULL = 通常割当 / 非NULL = プロジェクト専用割当。
     * マスター御裁可 Q3 により {@code project_id} は NULLABLE 維持。</p>
     */
    @Transactional
    public AllocationResponse createAllocation(Long organizationId, AllocationCreateRequest request) {
        requireAllocationCreationAccess(organizationId);

        // バリデーション
        validatePeriod(request.periodStart(), request.periodEnd());
        validateAllocatedAmount(request.allocatedAmount());

        // team_id 指定時は組織所属検証
        if (request.teamId() != null) {
            // F01.2.1 AC-N15: 重なり判定と INSERT を同じチームへの作成同士で直列化するため、
            // 判定より前にチーム行を排他ロックする（PESSIMISTIC_WRITE 相当の SELECT ... FOR UPDATE）。
            // チームは複数の組織に加盟しうるので、組織単位ではなくチーム単位でロックする。
            // 越境注記: teams は team ドメインの表だが、ロックのためだけに読む（Repository 冒頭参照）。
            rateQueryRepository.lockTeamForUpdate(request.teamId(), organizationId)
                    .orElseThrow(() -> new BusinessException(ShiftBudgetErrorCode.ALLOCATION_NOT_FOUND));
            requireTeamInOrganization(request.teamId(), organizationId);
            requireNoOverlapWithOtherOrganizations(request.teamId(), organizationId,
                    request.periodStart(), request.periodEnd());
        }

        // project_id 指定時は存在検証（FK 制約に頼らずアプリ層でも検証して 404 を統一）
        if (request.projectId() != null) {
            requireProjectExists(request.projectId());
        }

        // 同一スコープ重複チェック（SELECT FOR UPDATE で同時 INSERT 競合を排除）
        // Phase 9-γ: project_id を含めて重複判定（NULL を含む UNIQUE は MySQL 仕様で機能しないための真の防衛線）
        Optional<ShiftBudgetAllocationEntity> existing = allocationRepository.findLiveByScope(
                organizationId,
                request.teamId(),
                request.projectId(),
                request.budgetCategoryId(),
                request.periodStart(),
                request.periodEnd());
        if (existing.isPresent()) {
            throw new BusinessException(ShiftBudgetErrorCode.ALLOCATION_ALREADY_EXISTS);
        }

        Long currentUserId = SecurityUtils.getCurrentUserId();

        ShiftBudgetAllocationEntity entity = ShiftBudgetAllocationEntity.builder()
                .organizationId(organizationId)
                .teamId(request.teamId())
                .projectId(request.projectId())
                .fiscalYearId(request.fiscalYearId())
                .budgetCategoryId(request.budgetCategoryId())
                .periodStart(request.periodStart())
                .periodEnd(request.periodEnd())
                .allocatedAmount(request.allocatedAmount())
                .consumedAmount(BigDecimal.ZERO)
                .confirmedAmount(BigDecimal.ZERO)
                .currency(request.currency() != null ? request.currency() : DEFAULT_CURRENCY)
                .note(request.note())
                .createdBy(currentUserId)
                .build();

        entity = allocationRepository.save(entity);
        log.info("シフト予算割当を作成しました: id={}, organizationId={}, teamId={}, projectId={}, "
                        + "period={}〜{}, amount={}",
                entity.getId(), organizationId, request.teamId(), request.projectId(),
                request.periodStart(), request.periodEnd(), request.allocatedAmount());

        // 監査ログ（非同期）
        auditLogService.record(
                "SHIFT_BUDGET_ALLOCATION_CREATED",
                currentUserId, null,
                request.teamId(), organizationId,
                null, null, null,
                buildCreateMetadata(entity));

        return AllocationResponse.from(entity);
    }

    // ====================================================================
    // 更新 #4
    // ====================================================================

    /**
     * 割当を更新する（{@code allocated_amount} と {@code note} のみ）。
     *
     * <p>楽観ロックは {@link AllocationUpdateRequest#version()} と {@code @Version} カラムで衝突検出。
     * 衝突時は {@link ShiftBudgetErrorCode#OPTIMISTIC_LOCK_CONFLICT} (409) を返す。</p>
     *
     * <p>権限: {@code BUDGET_ADMIN}（Phase 9-δ クリーンカット）</p>
     */
    @Transactional
    public AllocationResponse updateAllocation(Long organizationId, Long allocationId,
                                               AllocationUpdateRequest request) {
        requireAllocationCreationAccess(organizationId);

        validateAllocatedAmount(request.allocatedAmount());

        ShiftBudgetAllocationEntity entity = findOrThrow(allocationId, organizationId);
        rejectPeriodChange(entity, request);

        // クライアント送付 version との不一致を即座に検知
        if (!entity.getVersion().equals(request.version())) {
            throw new BusinessException(ShiftBudgetErrorCode.OPTIMISTIC_LOCK_CONFLICT);
        }

        BigDecimal beforeAmount = entity.getAllocatedAmount();
        entity.updateAllocation(request.allocatedAmount(), request.note());

        try {
            entity = allocationRepository.saveAndFlush(entity);
        } catch (OptimisticLockingFailureException | OptimisticLockException e) {
            // 厳密一致した直後に他のトランザクションが先に commit したケース
            throw new BusinessException(ShiftBudgetErrorCode.OPTIMISTIC_LOCK_CONFLICT, e);
        }

        log.info("シフト予算割当を更新しました: id={}, before={}, after={}",
                allocationId, beforeAmount, request.allocatedAmount());

        Long currentUserId = SecurityUtils.getCurrentUserId();
        auditLogService.record(
                "SHIFT_BUDGET_ALLOCATION_UPDATED",
                currentUserId, null,
                entity.getTeamId(), organizationId,
                null, null, null,
                buildUpdateMetadata(entity, beforeAmount));

        return toResponse(entity, allocationId, confirmedAggregates(List.of(allocationId)),
                confirmedYen(List.of(allocationId)));
    }

    // ====================================================================
    // 論理削除 #5
    // ====================================================================

    /**
     * 割当を論理削除する。PLANNED/CONFIRMED 残存時は 409 で拒否。
     *
     * <p>権限: {@code BUDGET_ADMIN}（Phase 9-δ クリーンカット）</p>
     */
    @Transactional
    public void deleteAllocation(Long organizationId, Long allocationId) {
        requireAllocationCreationAccess(organizationId);

        ShiftBudgetAllocationEntity entity = findOrThrow(allocationId, organizationId);

        // CMP-260909-2152: 締めイベント（PREPARED／CLOSED）がある割当は削除できない（ABORTED は履歴のみで妨げない）。
        // 割当を FOR UPDATE で取ってから、ロック付き読取でイベントを見る（Prepare とは割当ロックで直列化され、
        // 先に Prepare が確定していれば必ず 409、削除が先なら Prepare は論理削除済みの割当を締めない）。
        requireNoLiveCloseEvent(allocationId);

        // PLANNED 残存チェック
        boolean hasPlanned = consumptionRepository.existsByAllocationIdAndStatusInAndDeletedAtIsNull(
                allocationId, List.of(ShiftBudgetConsumptionStatus.PLANNED));
        if (hasPlanned) {
            throw new BusinessException(ShiftBudgetErrorCode.HAS_CONSUMPTIONS_PLANNED);
        }

        // CONFIRMED 残存チェック。確定額表示と同じ「生存 CONFIRMED 消化」の集計で判定する（CMP-260910-1558）。
        // 残っていれば、管理者は確定済み消化の一覧から会計未計上のものを解除してから削除する。
        boolean hasConfirmed = confirmedAggregates(List.of(allocationId)).containsKey(allocationId);
        if (hasConfirmed) {
            throw new BusinessException(ShiftBudgetErrorCode.HAS_CONSUMPTIONS_CONFIRMED);
        }

        entity.markDeleted();
        allocationRepository.save(entity);

        log.info("シフト予算割当を論理削除しました: id={}", allocationId);

        Long currentUserId = SecurityUtils.getCurrentUserId();
        auditLogService.record(
                "SHIFT_BUDGET_ALLOCATION_DELETED",
                currentUserId, null,
                entity.getTeamId(), organizationId,
                null, null, null,
                String.format("{\"allocation_id\":%d}", allocationId));
    }

    // ====================================================================
    // ヘルパー
    // ====================================================================

    /**
     * 締めイベント（PREPARED／CLOSED）が残る割当の変更・削除を 409 で拒否する（同じエラーコード。CMP-260909-2152）。
     * 割当行を {@code FOR UPDATE} で取り、イベントはロック付き読取で見る（通常 SELECT の古いスナップショットで見落とさない）。
     */
    private void requireNoLiveCloseEvent(Long allocationId) {
        allocationRepository.findByIdForUpdate(allocationId);
        if (!allocationRepository.lockLiveCloseEventIds(allocationId).isEmpty()) {
            throw new BusinessException(ShiftBudgetErrorCode.HAS_CONSUMPTIONS_CONFIRMED);
        }
    }

    /**
     * 期間の変更要求の拒否（CMP-260909-2152）。期間・スコープ・費目の変更は不可。指定が現在値と異なる場合、
     * 締め済み（PREPARED／CLOSED のイベントあり）なら締め済みの割当削除と同じ 409、そうでなくても 400 で拒否し、変更0。
     */
    private void rejectPeriodChange(ShiftBudgetAllocationEntity entity, AllocationUpdateRequest request) {
        boolean startChanged = request.periodStart() != null && !request.periodStart().equals(entity.getPeriodStart());
        boolean endChanged = request.periodEnd() != null && !request.periodEnd().equals(entity.getPeriodEnd());
        if (!startChanged && !endChanged) {
            return;
        }
        requireNoLiveCloseEvent(entity.getId());
        throw new BusinessException(ShiftBudgetErrorCode.INVALID_PERIOD);
    }

    /**
     * 割当ごとの生存 CONFIRMED 消化の件数・合計を引く（CMP-260910-1558）。
     *
     * <p>「確定済み」の唯一の定義。確定額の表示も削除可否もこれを使い、集計列 {@code confirmed_amount}
     * （写し）は読まない。写しだけがずれた割当で「確定額 0 円なのに確定済みだから消せない」という
     * 矛盾が起きたため。</p>
     */
    private Map<Long, ConfirmedAggregateRow> confirmedAggregates(List<Long> allocationIds) {
        if (allocationIds.isEmpty()) {
            return Map.of();
        }
        return consumptionRepository.aggregateLiveConfirmed(allocationIds).stream()
                .filter(row -> row.getAllocationId() != null)
                .collect(Collectors.toMap(ConfirmedAggregateRow::getAllocationId, Function.identity()));
    }

    /**
     * 割当ごとの生存 CONFIRMED 消化を明細ごとに円へ丸めた合計（CMP-260909-2152 Codex r5 P1）。訂正後の消化額の予定額部分を、
     * 明細ごとに円で丸めて加減算される消化額キャッシュと同じ丸め単位で出すために、割当の読取と同じ TX で集計する。
     */
    private Map<Long, BigDecimal> confirmedYen(List<Long> allocationIds) {
        if (allocationIds.isEmpty()) {
            return Map.of();
        }
        Map<Long, BigDecimal> yen = new java.util.HashMap<>();
        for (ShiftBudgetConsumptionRepository.ConfirmedYenRow row
                : consumptionRepository.aggregateLiveConfirmedYen(allocationIds)) {
            if (row.getAllocationId() != null && row.getConfirmedYen() != null) {
                yen.put(row.getAllocationId(), row.getConfirmedYen());
            }
        }
        return yen;
    }

    private static AllocationResponse toResponse(ShiftBudgetAllocationEntity entity, Long allocationId,
                                                 Map<Long, ConfirmedAggregateRow> confirmed,
                                                 Map<Long, BigDecimal> confirmedYen) {
        ConfirmedAggregateRow row = allocationId == null ? null : confirmed.get(allocationId);
        BigDecimal yen = allocationId == null ? BigDecimal.ZERO : confirmedYen.getOrDefault(allocationId, BigDecimal.ZERO);
        if (row == null) {
            return AllocationResponse.from(entity, 0L, BigDecimal.ZERO, yen);
        }
        BigDecimal amount = row.getConfirmedAmount() == null ? BigDecimal.ZERO : row.getConfirmedAmount();
        return AllocationResponse.from(entity, row.getConfirmedCount(), amount, yen);
    }

    /**
     * 多テナント分離: 別組織 ID を指定したアクセスは 404 (IDOR 対策)。
     */
    private ShiftBudgetAllocationEntity findOrThrow(Long allocationId, Long organizationId) {
        return allocationRepository.findByIdAndOrganizationIdAndDeletedAtIsNull(
                        allocationId, organizationId)
                .orElseThrow(() -> new BusinessException(ShiftBudgetErrorCode.ALLOCATION_NOT_FOUND));
    }

    /**
     * 一覧/詳細など参照系の権限要件: {@code BUDGET_VIEW}（V11.034 で全 MEMBER に自動付与済）。
     * <p>{@code BUDGET_ADMIN} 保有者は階層上 {@code BUDGET_VIEW} も持つため通過する。</p>
     * <p>CMP-260909-2152 β: 訂正後の値を重ねる段取り役（{@code ShiftBudgetAllocationReadFacade}）が、budget 側の読取の前に
     * 同じ判定を呼べるよう public にする（判定を複製しない）。</p>
     */
    public void requireBudgetView(Long organizationId) {
        Long currentUserId = SecurityUtils.getCurrentUserId();
        if (!accessControlService.isSystemAdmin(currentUserId)
                && !hasOrgPermission(currentUserId, organizationId, "BUDGET_VIEW")) {
            throw new BusinessException(ShiftBudgetErrorCode.BUDGET_VIEW_REQUIRED);
        }
    }

    /** 作成と作成候補に共通の機能・権限判定。既存の判定順とエラーを維持する。 */
    public void requireAllocationCreationAccess(Long organizationId) {
        featureService.requireEnabled(organizationId);
        Long currentUserId = SecurityUtils.getCurrentUserId();
        if (!accessControlService.isSystemAdmin(currentUserId)
                && !hasOrgPermission(currentUserId, organizationId, "BUDGET_ADMIN")) {
            throw new BusinessException(ShiftBudgetErrorCode.BUDGET_ADMIN_REQUIRED);
        }
    }

    /**
     * 組織スコープでの権限保有判定（メンバーでない場合は false で安全側）。
     */
    private boolean hasOrgPermission(Long userId, Long organizationId, String permissionName) {
        if (!accessControlService.isMember(userId, organizationId, "ORGANIZATION")) {
            return false;
        }
        return accessControlService.hasPermission(userId, organizationId, "ORGANIZATION", permissionName);
    }

    /**
     * team_id の組織所属検証 (IDOR 対策)。所属違反時は 404 を返す。
     */
    private void requireTeamInOrganization(Long teamId, Long organizationId) {
        long count = rateQueryRepository.countTeamInOrganization(teamId, organizationId);
        if (count == 0) {
            throw new BusinessException(ShiftBudgetErrorCode.ALLOCATION_NOT_FOUND);
        }
    }

    /**
     * project_id の存在検証（Phase 9-γ で追加）。
     *
     * <p>FK 制約で物理的にも保証されるが、アプリ層でも事前検証して 404 を統一する。
     * scope による組織所属検証はここでは行わない（プロジェクト専用割当の利用ケースは
     * 「組織配下プロジェクトに人件費枠を割当てる」運用が主のため、scope 側ではなく
     * 紐付ける allocation 側の {@code organizationId} で多テナント分離を担保する設計）。</p>
     */
    private void requireProjectExists(Long projectId) {
        if (projectRepository.findByIdAndDeletedAtIsNull(projectId).isEmpty()) {
            // PROJECT_NOT_FOUND は 9-γ TODO 紐付系で導入。allocation 系も同コードで統一
            throw new BusinessException(ShiftBudgetErrorCode.PROJECT_NOT_FOUND);
        }
    }

    /**
     * F01.2.1 AC-N10: 同じチーム・重なる期間に、別の組織が割当を持つことを禁止する（409）。
     *
     * <p>シフト公開時の予算消化は「そのチームに予算割当を持つ組織」へ計上する。計上先を一意に保つため、
     * 作成時に重複を拒否する。呼び出し側はチーム行をロック済みであること（AC-N15）。</p>
     *
     * <p>エラーコードは既存の {@link ShiftBudgetErrorCode#ALLOCATION_ALREADY_EXISTS}（409）を使う。
     * 設計書 §11 にはシフト予算用の専用コードが予約されていない。</p>
     */
    private void requireNoOverlapWithOtherOrganizations(Long teamId, Long organizationId,
                                                        java.time.LocalDate periodStart,
                                                        java.time.LocalDate periodEnd) {
        if (!allocationRepository.findLiveOverlappingByOtherOrganizations(
                teamId, organizationId, periodStart, periodEnd).isEmpty()) {
            throw new BusinessException(ShiftBudgetErrorCode.ALLOCATION_ALREADY_EXISTS);
        }
    }

    private void validatePeriod(java.time.LocalDate periodStart, java.time.LocalDate periodEnd) {
        if (periodStart.isAfter(periodEnd)) {
            throw new BusinessException(ShiftBudgetErrorCode.INVALID_PERIOD);
        }
    }

    private void validateAllocatedAmount(BigDecimal amount) {
        if (amount.signum() < 0) {
            throw new BusinessException(ShiftBudgetErrorCode.INVALID_ALLOCATED_AMOUNT);
        }
    }

    private String buildCreateMetadata(ShiftBudgetAllocationEntity entity) {
        return String.format(
                "{\"allocation_id\":%d,\"team_id\":%s,\"period_start\":\"%s\",\"period_end\":\"%s\",\"amount\":%s}",
                entity.getId(),
                entity.getTeamId() != null ? entity.getTeamId().toString() : "null",
                entity.getPeriodStart(),
                entity.getPeriodEnd(),
                entity.getAllocatedAmount());
    }

    private String buildUpdateMetadata(ShiftBudgetAllocationEntity entity, BigDecimal beforeAmount) {
        return String.format(
                "{\"allocation_id\":%d,\"before_amount\":%s,\"after_amount\":%s}",
                entity.getId(), beforeAmount, entity.getAllocatedAmount());
    }
}
