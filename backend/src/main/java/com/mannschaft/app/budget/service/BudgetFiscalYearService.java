package com.mannschaft.app.budget.service;

import com.mannschaft.app.budget.BudgetErrorCode;
import com.mannschaft.app.budget.BudgetFiscalYearStatus;
import com.mannschaft.app.budget.BudgetMapper;
import com.mannschaft.app.budget.dto.CreateFiscalYearRequest;
import com.mannschaft.app.budget.dto.FiscalYearResponse;
import com.mannschaft.app.budget.entity.BudgetFiscalYearEntity;
import com.mannschaft.app.budget.repository.BudgetFiscalYearRepository;
import com.mannschaft.app.budget.repository.BudgetTransactionRepository;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.SecurityUtils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/**
 * 会計年度サービス。会計年度のCRUD・クローズ・再開を担当する。
 */
@Slf4j
@Service
@Transactional(readOnly = true)
@RequiredArgsConstructor
public class BudgetFiscalYearService {

    private final BudgetFiscalYearRepository fiscalYearRepository;
    private final BudgetTransactionRepository transactionRepository;
    private final BudgetCategoryService categoryService;
    private final BudgetMapper budgetMapper;
    private final AccessControlService accessControlService;

    /**
     * スコープ指定で会計年度を作成する（Controller経由）。
     * PathVariableのスコープ値を使用し、リクエストボディの値は無視する。
     */
    @Transactional
    public FiscalYearResponse create(String scopeType, Long scopeId, CreateFiscalYearRequest request) {
        Long currentUserId = SecurityUtils.getCurrentUserId();
        accessControlService.checkAdminOrAbove(currentUserId, scopeId, scopeType);

        return doCreate(scopeType, scopeId, request, currentUserId);
    }

    /**
     * 会計年度を作成する。
     */
    @Transactional
    public FiscalYearResponse create(CreateFiscalYearRequest request) {
        Long currentUserId = SecurityUtils.getCurrentUserId();
        accessControlService.checkAdminOrAbove(currentUserId, request.scopeId(), request.scopeType());

        return doCreate(request.scopeType(), request.scopeId(), request, currentUserId);
    }

    private FiscalYearResponse doCreate(String scopeType, Long scopeId,
                                         CreateFiscalYearRequest request, Long currentUserId) {

        if (!request.startDate().isBefore(request.endDate())) {
            throw new BusinessException(CommonErrorCode.COMMON_001);
        }

        // 同一スコープ・期間の重複チェック
        List<BudgetFiscalYearEntity> overlapping = fiscalYearRepository
                .findByScopeTypeAndScopeId(scopeType, scopeId)
                .stream()
                .filter(fy -> !fy.getEndDate().isBefore(request.startDate())
                        && !fy.getStartDate().isAfter(request.endDate()))
                .toList();
        if (!overlapping.isEmpty()) {
            throw new BusinessException(BudgetErrorCode.BUDGET_016);
        }

        BudgetFiscalYearEntity entity = BudgetFiscalYearEntity.builder()
                .name(request.name())
                .startDate(request.startDate())
                .endDate(request.endDate())
                .scopeId(scopeId)
                .scopeType(scopeType)
                .status(BudgetFiscalYearStatus.OPEN)
                .createdBy(currentUserId)
                .build();

        BudgetFiscalYearEntity saved = fiscalYearRepository.save(entity);
        log.info("会計年度を作成しました: id={}, name={}", saved.getId(), saved.getName());
        return budgetMapper.toFiscalYearResponse(saved);
    }

    /**
     * 会計年度をIDで取得する。
     */
    public FiscalYearResponse getById(Long id) {
        BudgetFiscalYearEntity entity = findById(id);
        Long currentUserId = SecurityUtils.getCurrentUserId();
        // 認可根治戦役 CMP-260917-2102 Phase 1 の追撃: checkMembership止まりでMEMBERも会計年度詳細を
        // 閲覧できていた実機バグを根治する。予算はスコープ問わずDEPUTY_ADMIN限定のためスコープ分岐は不要。
        accessControlService.checkAdminOrAbove(currentUserId, entity.getScopeId(), entity.getScopeType());
        return budgetMapper.toFiscalYearResponse(entity);
    }

    /**
     * スコープ内の会計年度一覧を取得する。
     */
    public List<FiscalYearResponse> listByScope(String scopeType, Long scopeId) {
        Long currentUserId = SecurityUtils.getCurrentUserId();
        // 認可根治戦役 CMP-260917-2102 Phase 1 の追撃: checkMembership止まりでMEMBERも会計年度一覧を
        // 閲覧できていた実機バグを根治する。予算はスコープ問わずDEPUTY_ADMIN限定のためスコープ分岐は不要。
        accessControlService.checkAdminOrAbove(currentUserId, scopeId, scopeType);

        return fiscalYearRepository.findByScopeTypeAndScopeId(scopeType, scopeId)
                .stream()
                .map(budgetMapper::toFiscalYearResponse)
                .toList();
    }

    /**
     * 会計年度を更新する。
     */
    @Transactional
    public FiscalYearResponse update(Long id, CreateFiscalYearRequest request) {
        BudgetFiscalYearEntity entity = findById(id);
        Long currentUserId = SecurityUtils.getCurrentUserId();
        accessControlService.checkAdminOrAbove(currentUserId, entity.getScopeId(), entity.getScopeType());

        checkOpen(entity);

        // 管理対象エンティティを直接ミューテートして id 保持＝UPDATE を保証する
        // （toBuilder().build()→save は継承フィールド id を引き継がず INSERT 化するため廃止）
        entity.applyUpdate(
                request.name(),
                request.startDate(),
                request.endDate()
        );

        BudgetFiscalYearEntity saved = fiscalYearRepository.save(entity);
        log.info("会計年度を更新しました: id={}", saved.getId());
        return budgetMapper.toFiscalYearResponse(saved);
    }

    /**
     * 会計年度をクローズする。
     */
    @Transactional
    public FiscalYearResponse close(Long id) {
        BudgetFiscalYearEntity entity = findById(id);
        Long currentUserId = SecurityUtils.getCurrentUserId();
        accessControlService.checkAdminOrAbove(currentUserId, entity.getScopeId(), entity.getScopeType());

        checkOpen(entity);

        entity.close();
        BudgetFiscalYearEntity saved = fiscalYearRepository.save(entity);
        log.info("会計年度をクローズしました: id={}", saved.getId());
        return budgetMapper.toFiscalYearResponse(saved);
    }

    /**
     * 会計年度を再開する。
     */
    @Transactional
    public FiscalYearResponse reopen(Long id) {
        BudgetFiscalYearEntity entity = findById(id);
        Long currentUserId = SecurityUtils.getCurrentUserId();
        accessControlService.checkAdminOrAbove(currentUserId, entity.getScopeId(), entity.getScopeType());

        if (entity.getStatus() != BudgetFiscalYearStatus.CLOSED) {
            throw new BusinessException(BudgetErrorCode.BUDGET_004);
        }

        entity.reopen();
        BudgetFiscalYearEntity saved = fiscalYearRepository.save(entity);
        log.info("会計年度を再開しました: id={}", saved.getId());
        return budgetMapper.toFiscalYearResponse(saved);
    }

    /**
     * 会計年度を削除する（論理削除）。
     */
    @Transactional
    public void delete(Long id) {
        BudgetFiscalYearEntity entity = findById(id);
        Long currentUserId = SecurityUtils.getCurrentUserId();
        accessControlService.checkAdminOrAbove(currentUserId, entity.getScopeId(), entity.getScopeType());

        // 認可の後に年度行を FOR UPDATE で取り、シフト予算の締めの段2 Post（同じ年度行を FOR UPDATE で取る）と直列化する
        // （CMP-260909-2152 r20 P1）。Post が先なら仕訳が残るので下の取引履歴検査で拒否し、削除が先なら Post は
        // 中止（FY_DELETED）を確定して段取り役が印を外す。どちらの順でも締め途中のまま止まらない
        fiscalYearRepository.findByIdForUpdate(id)
                .orElseThrow(() -> new BusinessException(BudgetErrorCode.BUDGET_003));

        // 年度行ロックの後の取引履歴はロック読みで最新の確定値を見る（REPEATABLE READ の通常の読みは findById 時点の
        // スナップショットのままで、ロック待ちの間にコミットされた Post の仕訳を見落とす。CMP-260909-2152 r21 P1）
        if (transactionRepository.countAllHistoryByFiscalYearIdForShare(id) > 0) {
            throw new BusinessException(BudgetErrorCode.BUDGET_020);
        }
        entity.softDelete();
        fiscalYearRepository.save(entity);
        log.info("会計年度を削除しました: id={}", id);
    }

    /**
     * 前年度からカテゴリをコピーする。
     */
    @Transactional
    public void copyCategories(Long sourceFiscalYearId, Long targetFiscalYearId) {
        BudgetFiscalYearEntity source = findById(sourceFiscalYearId);
        BudgetFiscalYearEntity target = findById(targetFiscalYearId);
        Long currentUserId = SecurityUtils.getCurrentUserId();
        accessControlService.checkAdminOrAbove(currentUserId, target.getScopeId(), target.getScopeType());

        checkOpen(target);

        categoryService.copyFromPreviousYear(source.getId(), target.getId());
        log.info("カテゴリをコピーしました: source={}, target={}", sourceFiscalYearId, targetFiscalYearId);
    }

    // ========================================
    // ヘルパー（package-private）
    // ========================================

    BudgetFiscalYearEntity findById(Long id) {
        return fiscalYearRepository.findById(id)
                .orElseThrow(() -> new BusinessException(BudgetErrorCode.BUDGET_003));
    }

    private void checkOpen(BudgetFiscalYearEntity entity) {
        if (entity.getStatus() != BudgetFiscalYearStatus.OPEN) {
            throw new BusinessException(BudgetErrorCode.BUDGET_004);
        }
    }
}
