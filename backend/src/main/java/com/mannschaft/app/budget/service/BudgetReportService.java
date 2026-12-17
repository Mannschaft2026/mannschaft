package com.mannschaft.app.budget.service;

import com.mannschaft.app.budget.BudgetErrorCode;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.budget.BudgetMapper;
import com.mannschaft.app.budget.BudgetReportStatus;
import com.mannschaft.app.budget.BudgetReportType;
import com.mannschaft.app.budget.dto.BudgetSummaryResponse;
import com.mannschaft.app.budget.dto.CreateReportRequest;
import com.mannschaft.app.budget.dto.DownloadUrlResponse;
import com.mannschaft.app.budget.dto.ReportResponse;
import com.mannschaft.app.budget.entity.BudgetFiscalYearEntity;
import com.mannschaft.app.budget.entity.BudgetReportEntity;
import com.mannschaft.app.budget.repository.BudgetReportRepository;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.EnumInputParser;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.common.storage.StorageService;
import com.mannschaft.app.common.storage.acl.StorageAccessService;
import com.mannschaft.app.common.storage.acl.StorageAclAttachmentBinding;
import com.mannschaft.app.common.storage.acl.StorageAclContentReference;
import com.mannschaft.app.common.storage.acl.StorageAclScope;
import com.mannschaft.app.common.storage.acl.StorageAclService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;

/**
 * 予算報告書サービス。非同期報告書生成・ダウンロードURL発行を担当する。
 */
@Slf4j
@Service
@Transactional(readOnly = true)
@RequiredArgsConstructor
public class BudgetReportService {

    private final BudgetReportRepository reportRepository;
    private final BudgetFiscalYearService fiscalYearService;
    private final BudgetSummaryService summaryService;
    private final BudgetMapper budgetMapper;
    private final AccessControlService accessControlService;
    /** 在籍確認は親チーム上限（非公開チームの中身は ADMIN/DEPUTY_ADMIN/MEMBER だけ。F00 §20）を含む共通の門を通す。 */
    private final ScopeContentAccessGate scopeContentAccessGate;
    private final StorageService storageService;
    private final StorageAclService storageAclService;
    private final StorageAccessService storageAccessService;

    private static final Duration DOWNLOAD_URL_TTL = Duration.ofMinutes(30);
    private static final Duration ACL_CLAIM_TTL = Duration.ofMinutes(10);

    /**
     * 報告書生成をリクエストし、非同期で生成する。
     */
    @Transactional
    public ReportResponse generateReport(CreateReportRequest request) {
        Long currentUserId = SecurityUtils.getCurrentUserId();
        BudgetFiscalYearEntity fy = fiscalYearService.findById(request.fiscalYearId());
        accessControlService.checkAdminOrAbove(currentUserId, fy.getScopeId(), fy.getScopeType());

        BudgetReportEntity entity = BudgetReportEntity.builder()
                .fiscalYearId(request.fiscalYearId())
                .scopeType(fy.getScopeType())
                .scopeId(fy.getScopeId())
                .reportType(EnumInputParser.parse(
                        BudgetReportType.class, request.reportType(), "reportType"))
                .periodStart(fy.getStartDate())
                .periodEnd(fy.getEndDate())
                .status(BudgetReportStatus.GENERATING)
                .generatedBy(currentUserId)
                .build();

        BudgetReportEntity saved = reportRepository.save(entity);
        log.info("報告書生成をリクエストしました: id={}", saved.getId());

        // 非同期で生成実行
        doGenerateReport(saved.getId());

        return budgetMapper.toReportResponse(saved);
    }

    /**
     * 報告書を非同期で生成する。
     */
    @Async("job-pool")
    @Transactional
    public void doGenerateReport(Long reportId) {
        BudgetReportEntity report = reportRepository.findById(reportId)
                .orElse(null);
        if (report == null) {
            log.warn("報告書が見つかりません: id={}", reportId);
            return;
        }

        try {
            // サマリデータを取得して報告書を生成
            BudgetSummaryResponse summary = summaryService.getFiscalYearSummary(report.getFiscalYearId());
            byte[] reportContent = buildReportContent(report, summary);

            // S3にアップロード
            String s3Key = "budget/reports/" + report.getFiscalYearId() + "/"
                    + report.getId() + "_" + System.currentTimeMillis() + ".csv";
            StorageAclScope scope = scopeOf(report);
            StorageAclContentReference parent =
                    new StorageAclContentReference("BUDGET_REPORT", report.getId().toString());
            StorageAclAttachmentBinding binding =
                    new StorageAclAttachmentBinding("BUDGET_REPORT_FILE", report.getId().toString());
            storageAclService.registerPending(s3Key, report.getGeneratedBy(), scope,
                    "BUDGET_REPORT_CSV", ACL_CLAIM_TTL, parent);
            storageService.upload(s3Key, reportContent, "text/csv");
            storageAclService.claimPending(s3Key, report.getGeneratedBy(), scope, parent, binding);

            report.markCompleted(s3Key, (long) reportContent.length);
            reportRepository.save(report);
            log.info("報告書生成が完了しました: id={}", reportId);
        } catch (Exception e) {
            log.error("報告書生成に失敗しました: id={}", reportId, e);
            report.markFailed();
            reportRepository.save(report);
        }
    }

    /**
     * 会計年度の報告書一覧を取得する。
     */
    public List<ReportResponse> listByFiscalYear(Long fiscalYearId) {
        BudgetFiscalYearEntity fy = fiscalYearService.findById(fiscalYearId);
        Long currentUserId = SecurityUtils.getCurrentUserId();
        scopeContentAccessGate.checkScopeContentAccess(currentUserId, fy.getScopeId(), fy.getScopeType());

        return reportRepository.findByFiscalYearId(fiscalYearId)
                .stream()
                .map(budgetMapper::toReportResponse)
                .toList();
    }

    /**
     * 報告書のダウンロードURL（S3 pre-signed）を取得する。
     *
     * <p>認可根治戦役 Wave3-B9: 旧実装は認可ゼロ（任意の認証ユーザーが任意 reportId の
     * ダウンロードURLを取得できた）。本 EP は scope を宣言する query パラメータを持たない
     * 「ID 直指定」EP のため、entity 由来 scope に非所属の場合は越境 reportId の存在を秘匿する
     * ため通常の {@code checkMembership}（403）ではなく報告書の NOT_FOUND コード（404）を投げる
     * （incident ドメイン {@code requireMemberOrConceal} と同じ設計判断）。</p>
     */
    public DownloadUrlResponse getDownloadUrl(Long reportId) {
        BudgetReportEntity report = reportRepository.findById(reportId)
                .orElseThrow(() -> new BusinessException(BudgetErrorCode.BUDGET_010));
        Long currentUserId = SecurityUtils.getCurrentUserId();
        if (!scopeContentAccessGate.canAccessScopeContent(currentUserId, report.getScopeId(), report.getScopeType())) {
            throw new BusinessException(BudgetErrorCode.BUDGET_010);
        }

        if (report.getStatus() != BudgetReportStatus.COMPLETED || report.getFileKey() == null) {
            throw new BusinessException(BudgetErrorCode.BUDGET_011);
        }

        String url = storageAccessService.generateDownloadUrl(
                report.getFileKey(), scopeOf(report),
                new StorageAclContentReference("BUDGET_REPORT", report.getId().toString()),
                new StorageAclAttachmentBinding("BUDGET_REPORT_FILE", report.getId().toString()),
                DOWNLOAD_URL_TTL);
        return new DownloadUrlResponse(reportId, url, DOWNLOAD_URL_TTL.getSeconds());
    }

    // ========================================
    // ヘルパー
    // ========================================

    private byte[] buildReportContent(BudgetReportEntity report, BudgetSummaryResponse summary) {
        StringBuilder csv = new StringBuilder();
        csv.append('\uFEFF'); // BOM for Excel
        csv.append("カテゴリ,種別,予算額,実績額,残額,消化率(%),警告レベル\n");

        if (summary.categories() != null) {
            for (var cat : summary.categories()) {
                csv.append(escapeCsv(cat.categoryName())).append(',');
                csv.append(cat.categoryType()).append(',');
                csv.append(cat.budgetAmount()).append(',');
                csv.append(cat.actualAmount()).append(',');
                csv.append(cat.remainingAmount()).append(',');
                csv.append(cat.executionRate()).append(',');
                csv.append(cat.warningLevel()).append('\n');
            }
        }

        csv.append("\n合計,,");
        csv.append(summary.totalBudget()).append(',');
        csv.append(summary.totalExpense()).append(",,,\n");
        csv.append("収入合計,,,,").append(summary.totalIncome()).append(",,\n");
        csv.append("差引残高,,,,").append(summary.balance()).append(",,\n");

        return csv.toString().getBytes(StandardCharsets.UTF_8);
    }

    private String escapeCsv(String value) {
        if (value == null) return "";
        if (value.contains(",") || value.contains("\"") || value.contains("\n")) {
            return "\"" + value.replace("\"", "\"\"") + "\"";
        }
        return value;
    }

    private StorageAclScope scopeOf(BudgetReportEntity report) {
        return switch (report.getScopeType()) {
            case "TEAM" -> StorageAclScope.team(report.getScopeId());
            case "ORGANIZATION" -> StorageAclScope.organization(report.getScopeId());
            default -> throw new BusinessException(com.mannschaft.app.common.storage.StorageErrorCode.ACL_INVALID_REQUEST);
        };
    }
}
