package com.mannschaft.app.shiftbudget.service;

import com.mannschaft.app.auth.service.AuditLogService;
import com.mannschaft.app.budget.BudgetErrorCode;
import com.mannschaft.app.budget.dto.ShiftBudgetCorrectionCommand;
import com.mannschaft.app.budget.dto.ShiftBudgetCorrectionOutcome;
import com.mannschaft.app.budget.dto.ShiftBudgetCorrectionView;
import com.mannschaft.app.budget.entity.BudgetMonthlyCloseCorrectionEntity;
import com.mannschaft.app.budget.service.ShiftBudgetCorrectionCommandService;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.shiftbudget.ShiftBudgetErrorCode;
import com.mannschaft.app.shiftbudget.ShiftBudgetFailedEventType;
import com.mannschaft.app.shiftbudget.ShiftBudgetFeatureService;
import com.mannschaft.app.shiftbudget.dto.MonthlyCloseCorrectionRequest;
import com.mannschaft.app.shiftbudget.dto.MonthlyCloseReversalRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.YearMonth;
import java.time.format.DateTimeParseException;
import java.util.Map;
import java.util.UUID;

/**
 * CMP-260909-2152 月次締め後訂正の段取り役。<b>{@code @Transactional} を一切付けない</b>。
 *
 * <p>他ドメインを呼ぶのはこのクラスだけで、各ドメインの TX は自ドメインの Repository のみを使う。値は DTO で渡す。</p>
 * <ol>
 *   <li>認可（組織 BUDGET_ADMIN。SYSTEM_ADMIN 単独は拒否）・機能フラグ・入力検証</li>
 *   <li>shiftbudget の読取 TX で、割当・当月の確定明細・締めイベントを値で取得（他組織の割当は 404）</li>
 *   <li>月次締め仕訳の存在確認。締めイベントの無い旧締めは操作者 UNKNOWN で補完（割当行ロックの TX）</li>
 *   <li>ADD は勤務者の組織所属と勤務枠（この割当の勤務か）を確認</li>
 *   <li>budget の訂正 TX（年度行→原仕訳→締め記録のロック順）で訂正行と差額仕訳を追記</li>
 *   <li>監査ログ、訂正後の消化額での閾値再判定（コミット後）</li>
 * </ol>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class MonthlyShiftBudgetCorrectionCoordinator {

    private static final String SOURCE_AUDIT = "SHIFT_BUDGET_CORRECTION_RECORDED";
    /** 追加する勤務は1日（24時間）まで。既存の明細の訂正は、消化行の上限（hours の列幅）まで許す。 */
    private static final BigDecimal MAX_ADD_HOURS = new BigDecimal("24");
    private static final BigDecimal MAX_LINE_HOURS = new BigDecimal("999.99");

    private final ShiftBudgetFeatureService featureService;
    private final ShiftBudgetScopeAccessPolicy scopePolicy;
    private final ShiftBudgetCorrectionSnapshotService snapshotService;
    private final ShiftBudgetCorrectionCommandService commandService;
    private final ScopeContentAccessGate scopeContentAccessGate;
    private final AuditLogService auditLogService;
    private final ThresholdAlertEvaluationService thresholdAlertEvaluationService;
    private final ShiftBudgetFailedEventService failedEventService;

    /** 訂正（MODIFY / CANCEL / ADD）を登録し、登録した訂正行を返す。 */
    public ShiftBudgetCorrectionView correct(Long organizationId, Long allocationId, String yearMonth,
                                             MonthlyCloseCorrectionRequest request) {
        Long actorId = SecurityUtils.getCurrentUserId();
        featureService.requireEnabled(organizationId);
        scopePolicy.requireBudgetAdmin(actorId, organizationId);
        YearMonth month = parseMonth(yearMonth);
        String kind = request.kind() == null ? "" : request.kind().trim();
        boolean add = BudgetMonthlyCloseCorrectionEntity.KIND_ADD.equals(kind);
        validate(request, kind);

        ShiftBudgetCorrectionSnapshotService.Facts facts = loadClosedFacts(organizationId, allocationId, month);
        UUID commandId = parseUuid(request.commandId());
        String lineKind = add ? BudgetMonthlyCloseCorrectionEntity.LINE_ADDED : normalize(request.lineKind());
        UUID addedLineId = request.addedLineId() == null || request.addedLineId().isBlank() ? null
                : parseUuid(request.addedLineId());
        ShiftBudgetCorrectionCommand command = new ShiftBudgetCorrectionCommand(commandId, allocationId,
                month.toString(), facts.journalDate(), request.expectedRevision(), kind, lineKind,
                request.consumptionId(), addedLineId, null, request.userId(), request.workDate(), request.slotId(),
                request.shiftId(), request.hours(), request.hourlyRate(), emptyToNull(request.content()),
                request.reason(), actorId, facts.snapshot(), null);
        // 同じ command の再送は、後から変わりうる業務条件（締め期間・勤務者の所属・勤務枠の日付）を見る前に
        // 保存済みの結果を返す（登録後に勤務者が退会・勤務枠が移動しても、再送は1回目と同じ応答。内容違いは 409）
        java.util.Optional<ShiftBudgetCorrectionOutcome> recorded = commandService.findRecorded(command);
        if (recorded.isPresent()) {
            return recorded.get().correction();
        }
        if (add) {
            // 勤務日は締め期間キーの締め期間（締め日が末日でない組織では暦月と一致しない）と割当期間の共通範囲
            snapshotService.requireWorkDateInClosePeriod(organizationId, allocationId, month, request.workDate());
            // 追加する勤務者（操作者本人ではない対象者）が組織に在籍するかの資格判定。F00 §20.5.1 の区分 (b)（免除なし）
            if (!scopeContentAccessGate.canAccessScopeContentWithoutExemption(request.userId(), organizationId, "ORGANIZATION")) {
                throw new BusinessException(ShiftBudgetErrorCode.CORRECTION_USER_NOT_FOUND);
            }
            if (request.slotId() != null) {
                snapshotService.requireSlotOfAllocation(organizationId, allocationId, request.slotId(),
                        request.shiftId(), request.workDate());
            }
            // 別の締め期間の明細（元の確定明細・追加明細）との二重計上は budget の訂正 TX が割当内の全締めで判定する
        }
        return finish(command, facts, organizationId);
    }

    /** 最新の訂正を取り消す（REVERSAL 行を追記する）。 */
    public ShiftBudgetCorrectionView reverse(Long organizationId, Long allocationId, String yearMonth,
                                             String correctionId, MonthlyCloseReversalRequest request) {
        Long actorId = SecurityUtils.getCurrentUserId();
        featureService.requireEnabled(organizationId);
        scopePolicy.requireBudgetAdmin(actorId, organizationId);
        YearMonth month = parseMonth(yearMonth);
        if (request.expectedRevision() == null || request.expectedRevision() < 0
                || request.reason() == null || request.reason().isBlank() || request.reason().length() > 500) {
            throw new BusinessException(ShiftBudgetErrorCode.CORRECTION_INVALID_REQUEST);
        }
        UUID target;
        try {
            target = UUID.fromString(correctionId);
        } catch (IllegalArgumentException e) {
            // 形式の不正な ID は存在しない訂正と同じ（404）
            throw new BusinessException(BudgetErrorCode.BUDGET_028);
        }
        ShiftBudgetCorrectionSnapshotService.Facts facts = loadClosedFacts(organizationId, allocationId, month);
        ShiftBudgetCorrectionCommand command = new ShiftBudgetCorrectionCommand(parseUuid(request.commandId()),
                allocationId, month.toString(), facts.journalDate(), request.expectedRevision(),
                BudgetMonthlyCloseCorrectionEntity.KIND_REVERSAL, null, null, null, target, null, null, null, null,
                null, null, null, request.reason(), actorId, facts.snapshot(), null);
        return finish(command, facts, organizationId);
    }

    // ───────────────────────── 内部 ─────────────────────────

    /** 割当・当該締め期間の事実を取得し、締め済み（CLOSED の締めイベントあり）であることを確認する。 */
    private ShiftBudgetCorrectionSnapshotService.Facts loadClosedFacts(Long organizationId, Long allocationId,
                                                                       YearMonth month) {
        ShiftBudgetCorrectionSnapshotService.Facts facts = snapshotService.snapshot(organizationId, allocationId, month);
        // 締めイベント (c) は α が作る（旧締めも α の移行で LEGACY_IMPORT として取り込み済み）。CLOSED が無ければ未締め。
        if (!facts.closeEventPresent()) {
            throw new BusinessException(BudgetErrorCode.BUDGET_024);
        }
        return facts;
    }

    private ShiftBudgetCorrectionView finish(ShiftBudgetCorrectionCommand command,
                                             ShiftBudgetCorrectionSnapshotService.Facts facts, Long organizationId) {
        // 対象の訂正行の勤務枠は、書込み TX（年度行・原仕訳・締め記録のロック）を始める前に読む（Codex r7 P2）
        ShiftBudgetCorrectionOutcome outcome;
        try {
            outcome = commandService.record(commandService.withTargetSlot(command));
        } catch (DataIntegrityViolationException e) {
            // 同じ command_id が別の要求で先に確定した（command_id の一意制約。Codex r8 P2）。保存済みの結果を別の読取 TX で
            // 読み、同じ内容なら1回目と同じ応答、違えば BUDGET_032 を返す。保存済みが無ければ別の制約違反なのでそのまま返す
            outcome = commandService.findRecorded(command).orElseThrow(() -> e);
        }
        ShiftBudgetCorrectionView view = outcome.correction();
        if (!outcome.replayed()) {
            auditLogService.record(SOURCE_AUDIT, command.actorUserId(), null, facts.teamId(), organizationId,
                    null, null, null,
                    String.format("{\"allocation_id\":%d,\"target_month\":\"%s\",\"correction_id\":\"%s\","
                                    + "\"kind\":\"%s\",\"revision\":%d,\"posted_delta\":%s}",
                            command.allocationId(), command.targetMonth(), view.id(), view.kind(), view.revision(),
                            view.postedDelta().toPlainString()));
            reevaluateThresholds(command.allocationId(), organizationId);
        }
        return view;
    }

    /**
     * 訂正のコミット後に、訂正後の消化額で閾値を再判定する。判定の失敗は訂正の成否を変えないが、
     * 握りつぶさず失敗イベントに残して再実行の入口にする。
     */
    private void reevaluateThresholds(Long allocationId, Long organizationId) {
        try {
            // 閾値判定の全入口と同じ式（生存 CONFIRMED 明細の生合計＋丸め前の訂正差額。F08.7 §6.8）で再判定する。
            // 差額の取得（budget の読取）は TX の外、判定は独立 TX（通知の AFTER_COMMIT が配送されるよう REQUIRES_NEW）。
            thresholdAlertEvaluationService.evaluateAndTrigger(allocationId);
        } catch (Exception e) {
            log.error("締め後訂正: 閾値の再判定に失敗（訂正自体は確定済み）: allocId={}", allocationId, e);
            try {
                failedEventService.recordFailure(organizationId, ShiftBudgetFailedEventType.THRESHOLD_ALERT,
                        allocationId, Map.of("allocation_id", allocationId, "reason", "MONTHLY_CLOSE_CORRECTION"),
                        e.getClass().getSimpleName() + ": " + e.getMessage());
            } catch (Exception recordEx) {
                log.error("締め後訂正: 閾値再判定の失敗イベント記録も失敗: allocId={}", allocationId, recordEx);
            }
        }
    }

    private static void validate(MonthlyCloseCorrectionRequest r, String kind) {
        boolean ok = r.expectedRevision() != null && r.expectedRevision() >= 0
                && r.reason() != null && !r.reason().isBlank() && r.reason().length() <= 500
                && (r.content() == null || r.content().length() <= 500);
        switch (kind) {
            // 勤務日が締め期間に入るかは、締め期間を解決してから判定する（暦月では判定しない）
            // 勤務枠なしのシフト単独指定は拒否する（Codex r6 P2）: 追加明細の勤務の同一性と重複検査は勤務枠×人で決まり、
            // シフトは勤務枠から導かれる付随情報（勤務枠を指定したときだけ勤務枠のシフトと一致するかを検証する）。
            // 勤務枠なしの追加は「勤務枠の無い勤務」なので、検証できないシフトの参照を台帳に残さない
            case BudgetMonthlyCloseCorrectionEntity.KIND_ADD -> ok = ok && r.userId() != null && r.workDate() != null
                    && (r.shiftId() == null || r.slotId() != null)
                    && validAmounts(r.hours(), r.hourlyRate(), MAX_ADD_HOURS, true);
            case BudgetMonthlyCloseCorrectionEntity.KIND_MODIFY -> ok = ok
                    && validAmounts(r.hours(), r.hourlyRate(), MAX_LINE_HOURS, false) && hasLineTarget(r);
            case BudgetMonthlyCloseCorrectionEntity.KIND_CANCEL -> ok = ok && hasLineTarget(r);
            default -> ok = false;
        }
        if (!ok) {
            throw new BusinessException(ShiftBudgetErrorCode.CORRECTION_INVALID_REQUEST);
        }
    }

    /**
     * 時間・時給を保存精度（小数2桁）に丸めた値で検証する。時間は 0 より大きく上限以下、時給は ADD なら 0 より大きく
     * （訂正は 0 以上）、時給・金額は列幅（DECIMAL(10,2)・DECIMAL(12,2)）に収まること。
     */
    private static boolean validAmounts(BigDecimal hours, BigDecimal rate, BigDecimal maxHours, boolean positiveRate) {
        if (hours == null || rate == null) {
            return false;
        }
        BigDecimal h = hours.setScale(2, RoundingMode.HALF_UP);
        BigDecimal r = rate.setScale(2, RoundingMode.HALF_UP);
        return h.signum() > 0 && h.compareTo(maxHours) <= 0
                && (positiveRate ? r.signum() > 0 : r.signum() >= 0)
                && r.compareTo(ShiftBudgetCorrectionCommandService.MAX_HOURLY_RATE) <= 0
                && r.multiply(h).setScale(2, RoundingMode.HALF_UP)
                .compareTo(ShiftBudgetCorrectionCommandService.MAX_LINE_AMOUNT) <= 0;
    }

    private static boolean hasLineTarget(MonthlyCloseCorrectionRequest r) {
        String lineKind = normalize(r.lineKind());
        return (BudgetMonthlyCloseCorrectionEntity.LINE_ORIGINAL.equals(lineKind) && r.consumptionId() != null)
                || (BudgetMonthlyCloseCorrectionEntity.LINE_ADDED.equals(lineKind)
                && r.addedLineId() != null && !r.addedLineId().isBlank());
    }

    private static String normalize(String v) {
        return v == null ? null : v.trim();
    }

    private static String emptyToNull(String v) {
        return v == null || v.isBlank() ? null : v;
    }

    private static YearMonth parseMonth(String yearMonth) {
        try {
            return YearMonth.parse(yearMonth);
        } catch (DateTimeParseException e) {
            throw new BusinessException(ShiftBudgetErrorCode.CORRECTION_INVALID_REQUEST);
        }
    }

    private static UUID parseUuid(String value) {
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException | NullPointerException e) {
            throw new BusinessException(ShiftBudgetErrorCode.CORRECTION_INVALID_REQUEST);
        }
    }
}
