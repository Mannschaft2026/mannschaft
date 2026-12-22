package com.mannschaft.app.budget.service;

import com.mannschaft.app.budget.entity.BudgetFiscalYearEntity;
import com.mannschaft.app.budget.repository.BudgetCategoryRepository;
import com.mannschaft.app.budget.repository.BudgetFiscalYearRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDate;
import java.util.List;

/** 作成候補向けに、組織年度とその年度の全費目を最小限の値で公開する。 */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class ShiftBudgetOptionBudgetReadService {

    private final BudgetFiscalYearRepository fiscalYearRepository;
    private final BudgetCategoryRepository categoryRepository;

    public List<FiscalYearOption> fiscalYears(Long organizationId) {
        return fiscalYearRepository.findByScopeTypeAndScopeId("ORGANIZATION", organizationId).stream()
                .map(year -> new FiscalYearOption(year.getId(), year.getName(), year.getStartDate(),
                        year.getEndDate(), year.getStatus().name()))
                .toList();
    }

    public List<CategoryOption> categories(Long organizationId, Long fiscalYearId) {
        if (fiscalYearId == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        BudgetFiscalYearEntity year = fiscalYearRepository.findById(fiscalYearId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST));
        if (!"ORGANIZATION".equals(year.getScopeType()) || !organizationId.equals(year.getScopeId())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        return categoryRepository.findByFiscalYearId(fiscalYearId).stream()
                .map(category -> new CategoryOption(category.getId(), category.getName(),
                        category.getParentId(), category.getCategoryType().name()))
                .toList();
    }

    public record FiscalYearOption(Long id, String name, LocalDate startDate, LocalDate endDate, String status) {
    }

    public record CategoryOption(Long id, String name, Long parentId, String categoryType) {
    }
}
