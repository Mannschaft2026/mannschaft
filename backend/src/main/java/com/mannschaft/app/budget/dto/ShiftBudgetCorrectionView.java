package com.mannschaft.app.budget.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.mannschaft.app.budget.entity.BudgetMonthlyCloseCorrectionEntity;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.Instant;
import java.util.UUID;

/**
 * CMP-260909-2152 訂正行の応答（履歴・登録結果で共通）。金額は明細1行ぶんの前後と、月合計の増減。
 */
public record ShiftBudgetCorrectionView(
        @JsonProperty("id") UUID id,
        @JsonProperty("revision") long revision,
        @JsonProperty("kind") String kind,
        @JsonProperty("line_kind") String lineKind,
        @JsonProperty("consumption_id") Long consumptionId,
        @JsonProperty("added_line_id") UUID addedLineId,
        @JsonProperty("reverses_correction_id") UUID reversesCorrectionId,
        @JsonProperty("user_id") Long userId,
        @JsonProperty("work_date") LocalDate workDate,
        @JsonProperty("slot_id") Long slotId,
        @JsonProperty("shift_id") Long shiftId,
        @JsonProperty("before_hours") BigDecimal beforeHours,
        @JsonProperty("before_hourly_rate") BigDecimal beforeHourlyRate,
        @JsonProperty("before_amount") BigDecimal beforeAmount,
        @JsonProperty("before_line_status") String beforeLineStatus,
        @JsonProperty("after_hours") BigDecimal afterHours,
        @JsonProperty("after_hourly_rate") BigDecimal afterHourlyRate,
        @JsonProperty("after_amount") BigDecimal afterAmount,
        @JsonProperty("after_line_status") String afterLineStatus,
        @JsonProperty("exact_delta") BigDecimal exactDelta,
        @JsonProperty("posted_delta") BigDecimal postedDelta,
        @JsonProperty("content") String content,
        @JsonProperty("reason") String reason,
        @JsonProperty("actor_user_id") Long actorUserId,
        @JsonProperty("created_at") Instant createdAt,
        @JsonProperty("budget_transaction_id") Long budgetTransactionId
) {

    /**
     * 明細ごとの勤務時間・時給・金額・差額・行ごとの増減額・対応する仕訳の番号を外した応答（Codex r2 P1-1・2026-12-16 マスター裁可:
     * 個人の時給・時間は組織 BUDGET_ADMIN の閲覧者にだけ返す。金額は時給×時間から時給を逆算できるので明細の金額・差額も外す）。
     * 行ごとの増減額（{@code posted_delta}）は1行の増減額から個人の金額が分かるため外し、対応する仕訳の番号も
     * 同じ理由で外す（2026-12-24 マスター裁可）。種別・日時・理由・操作者・勤務者・勤務日・摘要・行状態は残す。
     * 月全体の増減の合計は締め事実（{@code close}）の側で返す。
     */
    public ShiftBudgetCorrectionView withoutPay() {
        return new ShiftBudgetCorrectionView(id, revision, kind, lineKind, consumptionId, addedLineId,
                reversesCorrectionId, userId, workDate, slotId, shiftId, null, null, null, beforeLineStatus,
                null, null, null, afterLineStatus, null, null, content, reason, actorUserId, createdAt,
                null);
    }

    public static ShiftBudgetCorrectionView from(BudgetMonthlyCloseCorrectionEntity e) {
        return new ShiftBudgetCorrectionView(e.getId(), e.getRevision(), e.getKind(), e.getLineKind(),
                e.getConsumptionId(), e.getAddedLineId(), e.getReversesCorrectionId(), e.getUserId(), e.getWorkDate(),
                e.getSlotId(), e.getShiftId(), e.getBeforeHours(), e.getBeforeHourlyRate(), e.getBeforeAmount(),
                e.getBeforeLineStatus(), e.getAfterHours(), e.getAfterHourlyRate(), e.getAfterAmount(),
                e.getAfterLineStatus(), e.getExactDelta(), e.getPostedDelta(), e.getContent(), e.getReason(),
                e.getActorUserId(), e.getCreatedAt(), e.getBudgetTransactionId());
    }
}
