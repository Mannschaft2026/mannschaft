package com.mannschaft.app.budget.entity;

import com.mannschaft.app.common.entity.UuidV7Entity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Index;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.experimental.SuperBuilder;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

/**
 * CMP-260909-2152 月次締め後の訂正履歴 (b)。追記専用（UPDATE / DELETE の経路を持たない）。
 *
 * <p>1行 = 1回の訂正・追加・取消。明細は line_kind で特定する。ORIGINAL は元の確定明細の消化行ID、
 * ADDED は締め後に追加した明細（ADD 行自身の ID）。before / after は明細1行ぶんの値で、
 * exact_delta は月合計（丸め前）の増減、posted_delta は月合計を丸めた値の増減（差額仕訳の金額）。</p>
 */
@Entity
// 索引・一意制約は migration（V307）と同じものを宣言する（Codex r5 P1）。エンティティから作るテストのスキーマでも
// 同じ実行計画にし、冪等キー・明細・勤務枠のロック付き読み取りが表全体を走査してロックしないようにする
// （索引が無いと冪等キーの照会が全行を FOR UPDATE で取り、勤務枠より先に訂正行をロックしてしまう）。
@Table(name = "budget_monthly_close_corrections",
        uniqueConstraints = {
                @UniqueConstraint(name = "uq_bmcc_close_revision", columnNames = {"close_record_id", "revision"}),
                @UniqueConstraint(name = "uq_bmcc_command", columnNames = {"command_id"}),
                @UniqueConstraint(name = "uq_bmcc_reverses", columnNames = {"reverses_correction_id"}),
                @UniqueConstraint(name = "uq_bmcc_transaction", columnNames = {"budget_transaction_id"})
        },
        indexes = {
                @Index(name = "idx_bmcc_consumption_revision", columnList = "consumption_id, revision"),
                @Index(name = "idx_bmcc_added_line", columnList = "added_line_id, revision"),
                @Index(name = "idx_bmcc_slot_user", columnList = "slot_id, user_id")
        })
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@SuperBuilder(toBuilder = true)
public class BudgetMonthlyCloseCorrectionEntity extends UuidV7Entity {

    public static final String KIND_MODIFY = "MODIFY";
    public static final String KIND_CANCEL = "CANCEL";
    public static final String KIND_ADD = "ADD";
    public static final String KIND_REVERSAL = "REVERSAL";
    public static final String LINE_ORIGINAL = "ORIGINAL";
    public static final String LINE_ADDED = "ADDED";
    public static final String STATUS_ABSENT = "ABSENT";
    public static final String STATUS_CONFIRMED = "CONFIRMED";
    public static final String STATUS_CANCELLED = "CANCELLED";

    @Column(name = "close_record_id", nullable = false)
    private UUID closeRecordId;

    @Column(name = "revision", nullable = false)
    private long revision;

    @Column(name = "kind", nullable = false, length = 10)
    private String kind;

    @Column(name = "line_kind", nullable = false, length = 10)
    private String lineKind;

    @Column(name = "consumption_id")
    private Long consumptionId;

    @Column(name = "added_line_id")
    private UUID addedLineId;

    @Column(name = "reverses_correction_id")
    private UUID reversesCorrectionId;

    @Column(name = "user_id", nullable = false)
    private Long userId;

    @Column(name = "work_date")
    private LocalDate workDate;

    @Column(name = "slot_id")
    private Long slotId;

    @Column(name = "shift_id")
    private Long shiftId;

    @Column(name = "before_hours", nullable = false, precision = 6, scale = 2)
    private BigDecimal beforeHours;

    @Column(name = "before_hourly_rate", precision = 10, scale = 2)
    private BigDecimal beforeHourlyRate;

    @Column(name = "before_amount", nullable = false, precision = 12, scale = 2)
    private BigDecimal beforeAmount;

    @Column(name = "before_line_status", nullable = false, length = 10)
    private String beforeLineStatus;

    @Column(name = "after_hours", nullable = false, precision = 6, scale = 2)
    private BigDecimal afterHours;

    @Column(name = "after_hourly_rate", precision = 10, scale = 2)
    private BigDecimal afterHourlyRate;

    @Column(name = "after_amount", nullable = false, precision = 12, scale = 2)
    private BigDecimal afterAmount;

    @Column(name = "after_line_status", nullable = false, length = 10)
    private String afterLineStatus;

    @Column(name = "exact_delta", nullable = false, precision = 12, scale = 2)
    private BigDecimal exactDelta;

    @Column(name = "posted_delta", nullable = false, precision = 12, scale = 0)
    private BigDecimal postedDelta;

    @Column(name = "exact_month_total_after", nullable = false, precision = 14, scale = 2)
    private BigDecimal exactMonthTotalAfter;

    @Column(name = "content", length = 500)
    private String content;

    @Column(name = "reason", nullable = false, length = 500)
    private String reason;

    @Column(name = "actor_user_id", nullable = false)
    private Long actorUserId;

    @Column(name = "command_id", nullable = false)
    private UUID commandId;

    @Column(name = "request_hash", nullable = false, length = 64, columnDefinition = "CHAR(64)")
    private String requestHash;

    @Column(name = "budget_transaction_id")
    private Long budgetTransactionId;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    /**
     * 作成日時は列の精度（DATETIME＝秒）に切り詰めて持つ。切り詰めないと、1回目の応答は保存前のナノ秒を返し、
     * 同じ command の再送（保存済みの行を読み直す）は秒で返して、冪等な再送の応答が1回目と一致しない。
     */
    @PrePersist
    void stampCreatedAt() {
        createdAt = (createdAt == null ? Instant.now() : createdAt).truncatedTo(ChronoUnit.SECONDS);
    }

    /** 訂正後の明細が集計に入る状態か。 */
    public boolean isAfterLive() {
        return STATUS_CONFIRMED.equals(afterLineStatus);
    }

    /** 訂正前の明細が集計に入る状態か。 */
    public boolean isBeforeLive() {
        return STATUS_CONFIRMED.equals(beforeLineStatus);
    }
}
