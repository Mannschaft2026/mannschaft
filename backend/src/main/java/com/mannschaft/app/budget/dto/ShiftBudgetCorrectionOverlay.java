package com.mannschaft.app.budget.dto;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * CMP-260909-2152 割当ひとつぶんの訂正の重ね合わせ（reader が訂正後値を出すための値）。
 *
 * @param correctionDeltaTotal 訂正による月合計の増減（Σ 訂正後の月合計 − 締めた時点の月合計。仕訳ベース＝丸め済み）
 * @param correctedLines       訂正された元の確定明細の現在値（消化行ID → 値）。取消済みは live=false
 * @param addedLines           締め後に追加した明細の現在値（取消済みを含む）
 * @param exactDeltaTotal      丸め前の月合計の増減。生存 CONFIRMED 明細の生合計に重ねて訂正後確定額を出す
 */
public record ShiftBudgetCorrectionOverlay(
        BigDecimal correctionDeltaTotal,
        Map<Long, Line> correctedLines,
        List<AddedLine> addedLines,
        BigDecimal exactDeltaTotal
) {

    public static final ShiftBudgetCorrectionOverlay EMPTY =
            new ShiftBudgetCorrectionOverlay(BigDecimal.ZERO, Map.of(), List.of(), BigDecimal.ZERO);

    /** 丸め前の差額を仕訳ベースの差額と同じとみなす（端数の無い訂正だけを扱う試験・呼出用）。 */
    public ShiftBudgetCorrectionOverlay(BigDecimal correctionDeltaTotal, Map<Long, Line> correctedLines,
                                        List<AddedLine> addedLines) {
        this(correctionDeltaTotal, correctedLines, addedLines, correctionDeltaTotal);
    }

    public ShiftBudgetCorrectionOverlay {
        correctionDeltaTotal = correctionDeltaTotal == null ? BigDecimal.ZERO : correctionDeltaTotal;
        exactDeltaTotal = exactDeltaTotal == null ? correctionDeltaTotal : exactDeltaTotal;
        correctedLines = correctedLines == null ? Map.of() : Map.copyOf(correctedLines);
        addedLines = addedLines == null ? List.of() : List.copyOf(addedLines);
    }

    /** 訂正後の明細の現在値。live=false（取消）のとき amount / hours は集計に入れない。 */
    public record Line(boolean live, BigDecimal hours, BigDecimal hourlyRate, BigDecimal amount) {
    }

    /** 締め後に追加した明細の現在値。勤務日は人別の勤務日別内訳（CMP-260909-2148）に重ねるために持つ。 */
    public record AddedLine(UUID id, Long userId, Long slotId, boolean live, BigDecimal hours, BigDecimal hourlyRate,
                            BigDecimal amount, LocalDate workDate) {
    }
}
