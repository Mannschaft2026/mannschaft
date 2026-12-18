package com.mannschaft.app.budget.service;

import com.mannschaft.app.budget.BudgetApprovalStatus;
import com.mannschaft.app.budget.BudgetErrorCode;
import com.mannschaft.app.budget.BudgetFiscalYearStatus;
import com.mannschaft.app.budget.BudgetTransactionType;
import com.mannschaft.app.budget.ShiftBudgetJournalSources;
import com.mannschaft.app.budget.dto.ShiftBudgetCorrectionCommand;
import com.mannschaft.app.budget.dto.ShiftBudgetCorrectionCommand.ClosedLine;
import com.mannschaft.app.budget.dto.ShiftBudgetCorrectionOutcome;
import com.mannschaft.app.budget.dto.ShiftBudgetCorrectionView;
import com.mannschaft.app.budget.entity.BudgetFiscalYearEntity;
import com.mannschaft.app.budget.entity.BudgetMonthlyCloseCorrectionEntity;
import com.mannschaft.app.budget.entity.BudgetMonthlyCloseRecordEntity;
import com.mannschaft.app.budget.entity.BudgetTransactionEntity;
import com.mannschaft.app.budget.repository.BudgetFiscalYearRepository;
import com.mannschaft.app.budget.repository.BudgetMonthlyCloseCorrectionRepository;
import com.mannschaft.app.budget.repository.BudgetMonthlyCloseRecordRepository;
import com.mannschaft.app.budget.repository.BudgetTransactionRepository;
import com.mannschaft.app.common.BusinessException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import static com.mannschaft.app.budget.entity.BudgetMonthlyCloseCorrectionEntity.KIND_ADD;
import static com.mannschaft.app.budget.entity.BudgetMonthlyCloseCorrectionEntity.KIND_CANCEL;
import static com.mannschaft.app.budget.entity.BudgetMonthlyCloseCorrectionEntity.KIND_MODIFY;
import static com.mannschaft.app.budget.entity.BudgetMonthlyCloseCorrectionEntity.KIND_REVERSAL;
import static com.mannschaft.app.budget.entity.BudgetMonthlyCloseCorrectionEntity.LINE_ADDED;
import static com.mannschaft.app.budget.entity.BudgetMonthlyCloseCorrectionEntity.LINE_ORIGINAL;
import static com.mannschaft.app.budget.entity.BudgetMonthlyCloseCorrectionEntity.STATUS_ABSENT;
import static com.mannschaft.app.budget.entity.BudgetMonthlyCloseCorrectionEntity.STATUS_CANCELLED;
import static com.mannschaft.app.budget.entity.BudgetMonthlyCloseCorrectionEntity.STATUS_CONFIRMED;

/**
 * CMP-260909-2152 月次締め後訂正の登録（budget ドメインの書込み TX）。
 *
 * <p>TX 規則: 本クラスは budget の Repository だけを使う。shiftbudget の値（締め時点の確定明細・締めイベント）は
 * 段取り役が読取 TX で取得し、{@link ShiftBudgetCorrectionCommand.Snapshot} として値で持ち込む。</p>
 *
 * <p>順序（デッドロックを避けるため年度行→原仕訳→締め記録の固定順）:</p>
 * <ol>
 *   <li>同じ command_id の保存済み結果があれば返す（内容違いは 409）</li>
 *   <li>年度行を {@code FOR UPDATE} で読み、OPEN でなければ BUDGET_004（年度クローズはこのロックを待つ）</li>
 *   <li>原月次仕訳を {@code FOR UPDATE}（生存0件は404、2件以上は409）</li>
 *   <li>ロック待ちの間に同 command が確定した場合に備えて再検索</li>
 *   <li>締め記録を取得（無ければ作成。確定明細の合計・件数を原仕訳と照合）</li>
 *   <li>expected_revision を照合</li>
 *   <li>明細の訂正前後・月合計の差額を計算し、差額仕訳と訂正行を INSERT</li>
 *   <li>締め記録の revision・訂正後合計を更新</li>
 * </ol>
 * <p>原仕訳・元の消化行は書き換えない。訂正は追記だけで、月合計は丸め前の合計（exact_total）を持ち回り、
 * 丸めた値の差額を仕訳にするため、訂正を重ねても丸め誤差が累積しない。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ShiftBudgetCorrectionCommandService {

    private static final int MAX_CONTENT_OR_REASON = 500;
    /** 追加する勤務は1日まで。既存の明細の訂正は消化行の hours の列幅（5,2）の上限まで。 */
    private static final BigDecimal MAX_ADD_HOURS = new BigDecimal("24");
    private static final BigDecimal MAX_LINE_HOURS = new BigDecimal("999.99");
    /** 時給の列幅（DECIMAL(10,2)）の上限。 */
    public static final BigDecimal MAX_HOURLY_RATE = new BigDecimal("99999999.99");
    /** 明細金額の列幅（DECIMAL(12,2)）の上限。 */
    public static final BigDecimal MAX_LINE_AMOUNT = new BigDecimal("9999999999.99");
    /** 訂正後の月合計（丸め前）の上限（{@code exact_total}・{@code exact_month_total_after} の DECIMAL(14,2)）。 */
    static final BigDecimal MAX_EXACT_TOTAL = new BigDecimal("999999999999.99");
    /** 訂正後の月合計（円に丸めた値）の上限（{@code posted_total} の DECIMAL(12,0)）。 */
    static final BigDecimal MAX_POSTED_TOTAL = new BigDecimal("999999999999");

    private final BudgetTransactionRepository transactionRepository;
    private final BudgetFiscalYearRepository fiscalYearRepository;
    private final BudgetMonthlyCloseRecordRepository recordRepository;
    private final BudgetMonthlyCloseCorrectionRepository correctionRepository;
    /** 訂正行の勤務枠を別 TX で読む（勤務枠 → 訂正行のロック順のため。Codex r5 P1）。 */

    /** 明細1行の現在値。 */
    private record LineState(String lineKind, Long consumptionId, UUID addedLineId, Long userId, Long slotId,
                             Long shiftId, LocalDate workDate, BigDecimal hours, BigDecimal hourlyRate,
                             BigDecimal amount, String status) {
        boolean live() {
            return STATUS_CONFIRMED.equals(status);
        }

        /** 月合計に入る金額。 */
        BigDecimal effective() {
            return live() ? amount : BigDecimal.ZERO;
        }
    }

    /**
     * 訂正を1件登録する。
     *
     * <p>分離レベルは READ COMMITTED（Codex r8 P2）。REPEATABLE READ のままだと、欠番の command_id・まだ無い締め記録
     * （初回の訂正）へのロック付き読み取りがギャップロックを取り、別の年度の訂正どうしがデッドロックする。READ COMMITTED の
     * ロック付き読み取りはギャップをロックしない。同じ締め記録への書込みは年度行・原仕訳・締め記録の行ロックで直列化され、
     * 待った後の読み取りは最新のコミット済み行を読む。</p>
     *
     * @return 登録した訂正行。同 command の再送では保存済みの結果（{@code replayed=true}）
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public ShiftBudgetCorrectionOutcome record(ShiftBudgetCorrectionCommand cmd) {
        validate(cmd);
        String hash = requestHash(cmd);

        // 1
        Optional<BudgetMonthlyCloseCorrectionEntity> prior = correctionRepository.findByCommandId(cmd.commandId());
        if (prior.isPresent()) {
            return replay(prior.get(), hash);
        }

        // 2 年度行（年度クローズと直列化）
        BudgetTransactionEntity peek = requireSingle(transactionRepository
                .findBySourceTypeAndSourceIdAndTransactionDate(ShiftBudgetJournalSources.MONTHLY,
                        cmd.allocationId(), cmd.originalTransactionDate()));
        BudgetFiscalYearEntity fiscalYear = fiscalYearRepository.findByIdForUpdate(peek.getFiscalYearId())
                .orElseThrow(() -> new BusinessException(BudgetErrorCode.BUDGET_001));
        if (fiscalYear.getStatus() != BudgetFiscalYearStatus.OPEN) {
            throw new BusinessException(BudgetErrorCode.BUDGET_004);
        }

        // 3 原月次仕訳
        BudgetTransactionEntity journal = requireSingle(transactionRepository
                .findBySourceForUpdate(ShiftBudgetJournalSources.MONTHLY, cmd.allocationId(),
                        cmd.originalTransactionDate()));
        // 3b 汎用取消の禁止（BUDGET_023）より前に反転された月次締め仕訳は、反転仕訳が生きている限り収支が 0 で、訂正後の
        // 月合計と食い違う（訂正の差額仕訳を重ねると実際の収支とずれる）。整合性を回復するまで訂正させない（Codex r9 P1）
        if (transactionRepository.existsByReversalOfId(journal.getId())) {
            throw new BusinessException(BudgetErrorCode.BUDGET_033);
        }

        // 4 ロック待ちの間に同 command が確定していないか。この TX は READ COMMITTED なので、ロックを取らない通常の読み取りで
        // 最新のコミット済み行を読める。以前は REPEATABLE READ のスナップショットを避けるため欠番の command_id を FOR UPDATE で
        // 読んでおり、存在しない一意キーへのロックがギャップロックになって、年度行で直列化されない別の年度の訂正どうしが同じ
        // ギャップへの INSERT で互いに待ち合いデッドロックした（Codex r8 P2）
        prior = correctionRepository.findByCommandId(cmd.commandId());
        if (prior.isPresent()) {
            return replay(prior.get(), hash);
        }

        // 5 締め記録
        BudgetMonthlyCloseRecordEntity record = recordRepository
                .findByOriginalTransactionIdForUpdate(journal.getId())
                .orElseGet(() -> createRecord(cmd, journal));

        // 6 expected_revision
        if (cmd.expectedRevision() != record.getRevision()) {
            throw new BusinessException(BudgetErrorCode.BUDGET_026);
        }

        // 7 訂正前後の明細と差額
        Transition t = transition(cmd, record);
        BigDecimal exactDelta = t.after().effective().subtract(t.before().effective()).setScale(2, RoundingMode.HALF_UP);
        BigDecimal newExact = record.getExactTotal().add(exactDelta).max(BigDecimal.ZERO).setScale(2, RoundingMode.HALF_UP);
        BigDecimal newPosted = newExact.setScale(0, RoundingMode.HALF_UP);
        // 訂正後の月合計が保存できる桁に収まるか（丸め前の exact_total・exact_month_total_after は DECIMAL(14,2)、
        // 円に丸めた posted_total は DECIMAL(12,0)）。明細ごとの上限内でも訂正を重ねれば超えうる。DB の保存時の例外
        // （500）にせず、仕訳を作る前に入力エラー（400）で拒否する（Codex r7 P2）
        if (newExact.compareTo(MAX_EXACT_TOTAL) > 0 || newPosted.compareTo(MAX_POSTED_TOTAL) > 0) {
            throw new BusinessException(BudgetErrorCode.BUDGET_035);
        }
        BigDecimal postedDelta = newPosted.subtract(record.getPostedTotal());

        Long journalId = null;
        if (postedDelta.signum() != 0) {
            journalId = transactionRepository.save(correctionJournal(cmd, journal, postedDelta, record.getRevision() + 1))
                    .getId();
        }
        // command_id の一意制約違反をこの TX の中で確定させる（保存時に flush。別の割当に同じ command_id を送った後着は、
        // 段取り役が保存済みの結果を読んで内容の違い（BUDGET_032）を返す）
        BudgetMonthlyCloseCorrectionEntity saved = correctionRepository.saveAndFlush(BudgetMonthlyCloseCorrectionEntity.builder()
                // ADD 行は自身の ID が追加明細ID。以後の訂正はこの ID で明細を特定する。
                .id(KIND_ADD.equals(t.kind()) ? t.after().addedLineId() : null)
                .closeRecordId(record.getId())
                .revision(record.getRevision() + 1)
                .kind(t.kind())
                .lineKind(t.after().lineKind())
                .consumptionId(t.after().consumptionId())
                .addedLineId(t.after().addedLineId())
                .reversesCorrectionId(t.reverses())
                .userId(t.after().userId())
                .workDate(t.after().workDate())
                .slotId(t.after().slotId())
                .shiftId(t.after().shiftId())
                .beforeHours(t.before().hours())
                .beforeHourlyRate(t.before().hourlyRate())
                .beforeAmount(t.before().amount())
                .beforeLineStatus(t.before().status())
                .afterHours(t.after().hours())
                .afterHourlyRate(t.after().hourlyRate())
                .afterAmount(t.after().amount())
                .afterLineStatus(t.after().status())
                .exactDelta(exactDelta)
                .postedDelta(postedDelta)
                .exactMonthTotalAfter(newExact)
                .content(cmd.content())
                .reason(cmd.reason())
                .actorUserId(cmd.actorUserId())
                .commandId(cmd.commandId())
                .requestHash(hash)
                .budgetTransactionId(journalId)
                .build());

        // 8
        record.applyCorrection(record.getRevision() + 1, newExact, newPosted);
        recordRepository.save(record);

        log.info("シフト予算の締め後訂正を登録: allocId={}, month={}, kind={}, revision={}, postedDelta={}",
                cmd.allocationId(), cmd.targetMonth(), t.kind(), saved.getRevision(), postedDelta);
        return new ShiftBudgetCorrectionOutcome(ShiftBudgetCorrectionView.from(saved), false,
                newPosted.subtract(record.getOriginalAmount()));
    }

    /**
     * 取り消す訂正（REVERSAL）・訂正する追加明細（ADDED の MODIFY／CANCEL）の勤務枠を読み、コマンドに入れる
     * （Codex r7 P2）。段取り役が書込み TX（{@link #record}）の<b>前</b>に呼ぶ。以前は書込み TX の中から別の読取 TX
     * （REQUIRES_NEW）で読んでいたため、年度行などのロックを持ったまま別の接続を取り、並行要求が接続プールを埋めると
     * 「年度行を待つ要求」と「別の接続を待つ先頭の要求」で詰まった。訂正行は追記のみで勤務枠は変わらないので、ここで読んだ
     * 値を書込み TX が勤務枠のロックに使い、ロック付きで読んだ訂正行の勤務枠と一致するかを再検証する。
     */
    @Transactional(readOnly = true)
    public ShiftBudgetCorrectionCommand withTargetSlot(ShiftBudgetCorrectionCommand cmd) {
        UUID target = KIND_REVERSAL.equals(cmd.kind()) ? cmd.reversesCorrectionId()
                : LINE_ADDED.equals(cmd.lineKind()) && !KIND_ADD.equals(cmd.kind()) ? cmd.addedLineId() : null;
        if (target == null) {
            return cmd;
        }
        return cmd.withTargetSlotId(correctionRepository.findById(target)
                .map(BudgetMonthlyCloseCorrectionEntity::getSlotId).orElse(null));
    }

    /** 書込み TX の前に読んだ勤務枠（ロック済み）と、ロック付きで読んだ訂正行の勤務枠が一致するか（Codex r7 P2）。 */
    private static void requireTargetSlot(ShiftBudgetCorrectionCommand cmd, Long lockedSlotId) {
        if (!Objects.equals(cmd.targetSlotId(), lockedSlotId)) {
            throw new BusinessException(BudgetErrorCode.BUDGET_026);
        }
    }

    /**
     * 同じ command の保存済みの結果（再送の判定）。段取り役が、勤務者の所属・勤務枠の日付など<b>後から変わりうる
     * 業務条件を検査する前</b>に呼ぶ（登録後に勤務者が退会・勤務枠が移動しても、同じ要求の再送は1回目と同じ結果を返す）。
     * 内容が違えば 409（BUDGET_032）。未登録なら空。
     */
    @Transactional(readOnly = true)
    public Optional<ShiftBudgetCorrectionOutcome> findRecorded(ShiftBudgetCorrectionCommand cmd) {
        if (cmd.commandId() == null) {
            return Optional.empty();
        }
        return correctionRepository.findByCommandId(cmd.commandId()).map(prior -> replay(prior, requestHash(cmd)));
    }

    // ─────────────────────────── 訂正前後の明細 ───────────────────────────

    private record Transition(String kind, UUID reverses, LineState before, LineState after) {
    }

    private Transition transition(ShiftBudgetCorrectionCommand cmd, BudgetMonthlyCloseRecordEntity record) {
        switch (cmd.kind()) {
            case KIND_ADD -> {
                UUID lineId = UuidV7Holder.next();
                LineState before = new LineState(LINE_ADDED, null, lineId, cmd.userId(), cmd.slotId(), cmd.shiftId(),
                        cmd.workDate(), BigDecimal.ZERO.setScale(2), null, BigDecimal.ZERO.setScale(2), STATUS_ABSENT);
                BigDecimal hours = scale2(cmd.hours());
                BigDecimal rate = scale2(cmd.hourlyRate());
                LineState after = new LineState(LINE_ADDED, null, lineId, cmd.userId(), cmd.slotId(), cmd.shiftId(),
                        cmd.workDate(), hours, rate, amountOf(rate, hours), STATUS_CONFIRMED);
                requireNoLiveDuplicate(cmd.slotId(), cmd.userId(), null, lineId, cmd.workDate());
                return new Transition(KIND_ADD, null, before, after);
            }
            case KIND_MODIFY -> {
                // 勤務枠 → 訂正行の順に取る（取消済みの明細の訂正＝復活では、続く重複検査が勤務枠を取る。訂正行を先に取ると、
                // 勤務枠 → 訂正行の順に取る公開・再公開の予定記録とデッドロックする。Codex r5 P1）
                lockSlot(slotOfLine(record, cmd, cmd.lineKind(), cmd.consumptionId(), cmd.addedLineId()));
                LineState cur = currentState(record, cmd, cmd.lineKind(), cmd.consumptionId(), cmd.addedLineId());
                if (LINE_ADDED.equals(cmd.lineKind())) {
                    requireTargetSlot(cmd, cur.slotId());
                }
                BigDecimal hours = scale2(cmd.hours());
                BigDecimal rate = scale2(cmd.hourlyRate());
                if (cur.live() && cur.hours().compareTo(hours) == 0
                        && cur.hourlyRate() != null && cur.hourlyRate().compareTo(rate) == 0) {
                    throw new BusinessException(BudgetErrorCode.BUDGET_034);
                }
                if (!cur.live()) {
                    requireNoLiveDuplicate(cur.slotId(), cur.userId(), cur.consumptionId(), cur.addedLineId(), null);
                }
                LineState after = withValues(cur, hours, rate, amountOf(rate, hours), STATUS_CONFIRMED);
                return new Transition(KIND_MODIFY, null, cur, after);
            }
            case KIND_CANCEL -> {
                // 取消は勤務枠×人の計上を増やさないが、全経路で「勤務枠 → 訂正行」の順にそろえる（Codex r5 P1）
                lockSlot(slotOfLine(record, cmd, cmd.lineKind(), cmd.consumptionId(), cmd.addedLineId()));
                LineState cur = currentState(record, cmd, cmd.lineKind(), cmd.consumptionId(), cmd.addedLineId());
                if (LINE_ADDED.equals(cmd.lineKind())) {
                    requireTargetSlot(cmd, cur.slotId());
                }
                if (!cur.live()) {
                    throw new BusinessException(BudgetErrorCode.BUDGET_034);
                }
                LineState after = withValues(cur, cur.hours(), cur.hourlyRate(), BigDecimal.ZERO.setScale(2),
                        STATUS_CANCELLED);
                return new Transition(KIND_CANCEL, null, cur, after);
            }
            case KIND_REVERSAL -> {
                // 復活対象の勤務枠を先に特定してロックし、その後で訂正行をロックして最新状態を再検証する（Codex r5 P1）。
                // 対象の訂正行の勤務枠は作成後に変わらない（訂正行は追記のみ）ので、書込み TX の前に段取り役が読んだ値
                // （{@link #withTargetSlot}）でロックし、ロック付きで読んだ訂正行の勤務枠と一致するかを再検証する（Codex r7 P2）。
                lockSlot(cmd.targetSlotId());
                BudgetMonthlyCloseCorrectionEntity target = correctionRepository
                        .findByIdAndCloseRecordIdForUpdate(cmd.reversesCorrectionId(), record.getId())
                        .orElseThrow(() -> new BusinessException(BudgetErrorCode.BUDGET_028));
                requireTargetSlot(cmd, target.getSlotId());
                BudgetMonthlyCloseCorrectionEntity latest = latestOf(record, target.getLineKind(),
                        target.getConsumptionId(), target.getAddedLineId());
                if (latest == null || !latest.getId().equals(target.getId())) {
                    throw new BusinessException(BudgetErrorCode.BUDGET_029);
                }
                LineState cur = fromAfter(target);
                LineState after = new LineState(target.getLineKind(), target.getConsumptionId(), target.getAddedLineId(),
                        target.getUserId(), target.getSlotId(), target.getShiftId(), target.getWorkDate(),
                        target.getBeforeHours(), target.getBeforeHourlyRate(), target.getBeforeAmount(),
                        target.getBeforeLineStatus());
                if (!cur.live() && after.live()) {
                    requireNoLiveDuplicate(after.slotId(), after.userId(), after.consumptionId(), after.addedLineId(),
                            null);
                }
                return new Transition(KIND_REVERSAL, target.getId(), cur, after);
            }
            default -> throw new BusinessException(BudgetErrorCode.BUDGET_035);
        }
    }

    /** 勤務枠の行ロック（勤務枠の無い明細は何もしない）。同じ TX での再取得は待たない。 */
    private void lockSlot(Long slotId) {
        if (slotId != null) {
            correctionRepository.lockShiftSlot(slotId);
        }
    }

    /**
     * 明細の勤務枠（行ロックを取らない読取。勤務枠は明細の作成後に変わらない: 元の明細は締めた時点の消化行の勤務枠、
     * 追加明細は ADD 行の勤務枠を以後の訂正行も引き継ぐ）。訂正行をロックする前に勤務枠をロックするために使う。
     * 特定できなければ null（続く現在値の取得が 404 にする）。
     */
    private Long slotOfLine(BudgetMonthlyCloseRecordEntity record, ShiftBudgetCorrectionCommand cmd, String lineKind,
                            Long consumptionId, UUID addedLineId) {
        if (LINE_ORIGINAL.equals(lineKind) && consumptionId != null) {
            return cmd.snapshot().lines().stream()
                    .filter(l -> Objects.equals(l.consumptionId(), consumptionId))
                    .map(ClosedLine::slotId)
                    .filter(Objects::nonNull)
                    .findFirst()
                    .orElse(null);
        }
        if (LINE_ADDED.equals(lineKind) && addedLineId != null) {
            // ADD 行の ID が追加明細ID。書込み TX の前に段取り役が読んだ勤務枠（{@link #withTargetSlot}。この TX の
            // スナップショットではロック待ちの間に確定した ADD が見えないため）。ロック後に訂正行の勤務枠と照合する（Codex r7 P2）
            return cmd.targetSlotId();
        }
        return null;
    }

    private static LineState withValues(LineState base, BigDecimal hours, BigDecimal rate, BigDecimal amount,
                                        String status) {
        return new LineState(base.lineKind(), base.consumptionId(), base.addedLineId(), base.userId(), base.slotId(),
                base.shiftId(), base.workDate(), hours, rate, amount, status);
    }

    private static LineState fromAfter(BudgetMonthlyCloseCorrectionEntity c) {
        return new LineState(c.getLineKind(), c.getConsumptionId(), c.getAddedLineId(), c.getUserId(), c.getSlotId(),
                c.getShiftId(), c.getWorkDate(), c.getAfterHours(), c.getAfterHourlyRate(), c.getAfterAmount(),
                c.getAfterLineStatus());
    }

    /** 明細の現在値（最新の訂正の訂正後。訂正が無い元の明細は締めた時点の値）。無ければ 404。 */
    private LineState currentState(BudgetMonthlyCloseRecordEntity record, ShiftBudgetCorrectionCommand cmd,
                                   String lineKind, Long consumptionId, UUID addedLineId) {
        BudgetMonthlyCloseCorrectionEntity latest = latestOf(record, lineKind, consumptionId, addedLineId);
        if (latest != null) {
            return fromAfter(latest);
        }
        if (LINE_ORIGINAL.equals(lineKind) && consumptionId != null) {
            return cmd.snapshot().lines().stream()
                    .filter(l -> Objects.equals(l.consumptionId(), consumptionId))
                    .findFirst()
                    .map(ShiftBudgetCorrectionCommandService::fromClosedLine)
                    .orElseThrow(() -> new BusinessException(BudgetErrorCode.BUDGET_027));
        }
        throw new BusinessException(BudgetErrorCode.BUDGET_027);
    }

    private static LineState fromClosedLine(ClosedLine l) {
        // 勤務日は元の消化行の勤務日を引き継ぐ（勤務枠が後から移動しても、履歴に締めた時点の勤務日を残す。Codex r4 P2）
        return new LineState(LINE_ORIGINAL, l.consumptionId(), null, l.userId(), l.slotId(), l.shiftId(), l.workDate(),
                scale2(l.hours()), scale2(l.hourlyRate()), l.amount().setScale(2, RoundingMode.HALF_UP),
                STATUS_CONFIRMED);
    }

    /**
     * 明細の最新の訂正行。ロック付き読み取り（最新のコミット済み行）で読む（Codex r4 P1）: この TX のスナップショットは
     * 年度行・締め記録の行ロックより前の通常 SELECT で決まるため、通常 SELECT ではロック待ちの間に確定した先行の訂正を
     * 見落とし、古い明細を基準に差額を作ってしまう。
     */
    private BudgetMonthlyCloseCorrectionEntity latestOf(BudgetMonthlyCloseRecordEntity record, String lineKind,
                                                        Long consumptionId, UUID addedLineId) {
        List<BudgetMonthlyCloseCorrectionEntity> rows;
        if (LINE_ORIGINAL.equals(lineKind) && consumptionId != null) {
            rows = correctionRepository.findAllOfOriginalLineForUpdate(record.getId(), consumptionId);
        } else if (LINE_ADDED.equals(lineKind) && addedLineId != null) {
            rows = correctionRepository.findAllOfAddedLineForUpdate(record.getId(), addedLineId);
        } else {
            return null;
        }
        return rows.stream().max(java.util.Comparator.comparingLong(BudgetMonthlyCloseCorrectionEntity::getRevision))
                .orElse(null);
    }

    /**
     * 非生存→生存になる操作（ADD・取消の取消・取消済み明細の訂正）の重複検査。
     * 同じ勤務枠・同じ人の実質生存明細と、予定（PLANNED）の消化が無いこと。<b>割当・締め期間を問わず</b>勤務枠×人で見る
     * （勤務枠の日付が別の締め期間・別の割当の期間へ移った後に、同じ枠×人を別の締めへ追加して二重計上しないため。
     * Codex r3 P1-B）。元の確定明細の生死は最新の訂正行で判定する。勤務枠の無い追加は検査しない。
     *
     * <p>最初に勤務枠の行ロックを取る（Codex r3 P1-C）。公開・再公開の予定記録（shiftbudget の記録 TX）も自分の検査より前に
     * 同じ行を取るので、両経路の「勤務枠×人の計上」はここで直列化される。以降の読取はすべてロック付き読み取りで、
     * この TX の REPEATABLE READ のスナップショット（年度行ロックより前の通常 SELECT で決まる）ではなく、ロック待ちの間に
     * 確定した予定・追加・復活まで含む最新のコミット済み行を読む。明細数・締め記録数に依らず4クエリ。</p>
     */
    /** shiftbudget の消化行の「予定」状態（{@code shift_budget_consumptions.status}。重複検査のロック付き読取で使う）。 */
    private static final String CONSUMPTION_PLANNED = "PLANNED";

    private void requireNoLiveDuplicate(Long slotId, Long userId, Long selfConsumptionId, UUID selfAddedLineId,
                                        LocalDate newAddWorkDate) {
        if (slotId == null || userId == null) {
            return;
        }
        List<Object[]> slot = correctionRepository.lockShiftSlot(slotId);
        if (newAddWorkDate != null) {
            // 新規の締め後追加は、勤務枠のロック後の値で勤務日・削除状態を再検証する（書込み TX より前の検証の後に勤務枠が
            // 別の日付へ移動・削除されていたら、古い勤務日で追加を確定させない。Codex r4 P2）。シフトのチーム（計上先の
            // 判定の元）は変わらないため、勤務日が同じなら計上先も同じ。不一致は競合として 409（一覧を取り直して再操作）。
            if (slot.isEmpty() || isTruthy(slot.get(0)[2])
                    || !newAddWorkDate.toString().equals(String.valueOf(slot.get(0)[1]))) {
                throw new BusinessException(BudgetErrorCode.BUDGET_026);
            }
        }
        List<Long> confirmedIds = new ArrayList<>();
        for (Object[] row : correctionRepository.findLiveConsumptionsOfSlotUserForShare(slotId, userId)) {
            Long consumptionId = ((Number) row[0]).longValue();
            if (CONSUMPTION_PLANNED.equals(String.valueOf(row[1]))) {
                throw new BusinessException(BudgetErrorCode.BUDGET_031);
            }
            if (!consumptionId.equals(selfConsumptionId)) {
                confirmedIds.add(consumptionId);
            }
        }
        if (!confirmedIds.isEmpty()) {
            Map<Long, BudgetMonthlyCloseCorrectionEntity> latestOriginal =
                    latestOriginals(correctionRepository.findAllByConsumptionIdsForUpdate(confirmedIds));
            for (Long consumptionId : confirmedIds) {
                if (originalLive(latestOriginal.get(consumptionId))) {
                    throw new BusinessException(BudgetErrorCode.BUDGET_030);
                }
            }
        }
        for (BudgetMonthlyCloseCorrectionEntity c : latestPerLine(correctionRepository.findAddedBySlotIdForUpdate(slotId))) {
            if (c.isAfterLive() && Objects.equals(c.getUserId(), userId)
                    && !Objects.equals(c.getAddedLineId(), selfAddedLineId)) {
                throw new BusinessException(BudgetErrorCode.BUDGET_030);
            }
        }
    }

    private static boolean isTruthy(Object v) {
        if (v instanceof Boolean b) {
            return b;
        }
        if (v instanceof Number n) {
            return n.intValue() != 0;
        }
        return v != null && "1".equals(String.valueOf(v));
    }

    /** 各明細（締め記録×元の消化行ID／追加明細ID）の最新 revision の訂正行。 */
    static List<BudgetMonthlyCloseCorrectionEntity> latestPerLine(List<BudgetMonthlyCloseCorrectionEntity> rows) {
        Map<String, BudgetMonthlyCloseCorrectionEntity> latest = new HashMap<>();
        for (BudgetMonthlyCloseCorrectionEntity c : rows) {
            String line = c.getCloseRecordId() + ":" + (c.getConsumptionId() != null ? "O" + c.getConsumptionId()
                    : "A" + c.getAddedLineId());
            latest.merge(line, c, (a, b) -> a.getRevision() >= b.getRevision() ? a : b);
        }
        return List.copyOf(latest.values());
    }

    /**
     * 元の確定明細（消化行ID）ごとの最新の訂正行。ADD の重複検査・未計上一覧・公開の予定記録が同じ関数で選ぶ
     * （Codex r6 P1・r7 P1。3か所の規則をそろえる）。
     */
    static Map<Long, BudgetMonthlyCloseCorrectionEntity> latestOriginals(List<BudgetMonthlyCloseCorrectionEntity> rows) {
        Map<Long, BudgetMonthlyCloseCorrectionEntity> latest = new HashMap<>();
        for (BudgetMonthlyCloseCorrectionEntity c : latestPerLine(rows)) {
            if (c.getConsumptionId() != null) {
                latest.merge(c.getConsumptionId(), c, (a, b) -> a.getRevision() >= b.getRevision() ? a : b);
            }
        }
        return latest;
    }

    /**
     * 元の確定明細が生存か（訂正が無ければ締めた時点のまま生存、あれば最新の訂正後の状態）。未計上勤務の一覧
     * （{@link ShiftBudgetCorrectionQueryService#cancelledOriginals}）も同じ規則で判定する（一覧と ADD の重複検査を一致させる。Codex r6 P1）。
     */
    static boolean originalLive(BudgetMonthlyCloseCorrectionEntity latest) {
        return latest == null || latest.isAfterLive();
    }

    // ─────────────────────────── 締め記録・仕訳 ───────────────────────────

    private BudgetMonthlyCloseRecordEntity createRecord(ShiftBudgetCorrectionCommand cmd,
                                                        BudgetTransactionEntity journal) {
        BigDecimal exact = cmd.snapshot().exactTotal();
        if (!cmd.snapshot().matchesJournal(journal.getAmount())) {
            // 複数月を締めた割当など、確定明細の合計が原仕訳と合わないものは月を特定できない。誤った訂正を作らない。
            log.warn("締め後訂正: 確定明細の合計が原仕訳と一致しない: allocId={}, month={}, lines={}, journal={}",
                    cmd.allocationId(), cmd.targetMonth(), exact, journal.getAmount());
            throw new BusinessException(BudgetErrorCode.BUDGET_033);
        }
        Snapshot2 s = new Snapshot2(cmd);
        return recordRepository.save(BudgetMonthlyCloseRecordEntity.builder()
                .originalTransactionId(journal.getId())
                .allocationId(cmd.allocationId())
                .targetMonth(cmd.targetMonth())
                .originalAmount(journal.getAmount())
                .originalLineCount(cmd.snapshot().lines().size())
                .originalExactTotal(exact)
                .closeActorKind(s.kind())
                .closeActorUserId(s.userId())
                .originalRecordedBy(journal.getRecordedBy())
                .closedAt(cmd.snapshot().closedAt() != null ? cmd.snapshot().closedAt()
                        : journal.getCreatedAt().atZone(com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser.SERVER_ZONE).toInstant())
                .revision(0L)
                .postedTotal(journal.getAmount())
                .exactTotal(exact)
                .build());
    }

    /** 締めイベントが無い（旧締め）ときは UNKNOWN。割当作成者・仕訳記録者を操作者として出さない。 */
    private record Snapshot2(ShiftBudgetCorrectionCommand cmd) {
        String kind() {
            String k = cmd.snapshot().closeActorKind();
            return k == null ? "UNKNOWN" : k;
        }

        Long userId() {
            return "MANUAL".equals(kind()) ? cmd.snapshot().closeActorUserId() : null;
        }
    }

    private BudgetTransactionEntity correctionJournal(ShiftBudgetCorrectionCommand cmd, BudgetTransactionEntity original,
                                                      BigDecimal postedDelta, long revision) {
        YearMonth ym = YearMonth.parse(cmd.targetMonth());
        return BudgetTransactionEntity.builder()
                .fiscalYearId(original.getFiscalYearId())
                .categoryId(original.getCategoryId())
                .scopeType(original.getScopeType())
                .scopeId(original.getScopeId())
                .transactionType(BudgetTransactionType.EXPENSE)
                .amount(postedDelta)
                .transactionDate(original.getTransactionDate())
                .title(String.format("%d年%d月 シフト人件費（締め後訂正）", ym.getYear(), ym.getMonthValue()))
                .description("F08.7 月次締め後の訂正による差額仕訳（訂正 revision " + revision + "）")
                .isAutoRecorded(true)
                .sourceType(ShiftBudgetJournalSources.CORRECTION)
                .sourceId(cmd.allocationId())
                .approvalStatus(BudgetApprovalStatus.APPROVED)
                .recordedBy(cmd.actorUserId())
                .build();
    }

    private static BudgetTransactionEntity requireSingle(List<BudgetTransactionEntity> journals) {
        if (journals.isEmpty()) {
            throw new BusinessException(BudgetErrorCode.BUDGET_024);
        }
        if (journals.size() > 1) {
            throw new BusinessException(BudgetErrorCode.BUDGET_025);
        }
        return journals.get(0);
    }

    // ─────────────────────────── 冪等・入力 ───────────────────────────

    private ShiftBudgetCorrectionOutcome replay(BudgetMonthlyCloseCorrectionEntity prior, String hash) {
        if (!prior.getRequestHash().equals(hash)) {
            throw new BusinessException(BudgetErrorCode.BUDGET_032);
        }
        // 1回目の応答と同じ値（その訂正の直後の月合計を円に丸めた値 − 締めた元額）を返す。締め記録の現在値は後続の訂正で
        // 動くうえ、この TX のスナップショットでは古いことがあるため使わない（元額は締め記録の作成後に変わらない）。
        BigDecimal delta = recordRepository.findById(prior.getCloseRecordId())
                .map(r -> prior.getExactMonthTotalAfter().setScale(0, RoundingMode.HALF_UP).subtract(r.getOriginalAmount()))
                .orElse(BigDecimal.ZERO);
        return new ShiftBudgetCorrectionOutcome(ShiftBudgetCorrectionView.from(prior), true, delta);
    }

    private static void validate(ShiftBudgetCorrectionCommand cmd) {
        boolean bad = cmd.commandId() == null || cmd.allocationId() == null || cmd.kind() == null
                || cmd.reason() == null || cmd.reason().isBlank() || cmd.reason().length() > MAX_CONTENT_OR_REASON
                || (cmd.content() != null && cmd.content().length() > MAX_CONTENT_OR_REASON)
                || cmd.actorUserId() == null || cmd.snapshot() == null || cmd.originalTransactionDate() == null
                || cmd.expectedRevision() < 0;
        if (!bad && (KIND_MODIFY.equals(cmd.kind()) || KIND_ADD.equals(cmd.kind()))) {
            // 保存精度（小数2桁）に丸めた値で検証する（0.001 は丸めると 0 で、0 時間・0 円の明細を確定させてしまう）。
            // 時給・金額は列幅（DECIMAL(10,2)・DECIMAL(12,2)）に収まること。
            BigDecimal hours = scale2(cmd.hours());
            BigDecimal rate = scale2(cmd.hourlyRate());
            bad = hours == null || hours.signum() <= 0
                    || hours.compareTo(KIND_ADD.equals(cmd.kind()) ? MAX_ADD_HOURS : MAX_LINE_HOURS) > 0
                    || rate == null || rate.signum() < 0 || rate.compareTo(MAX_HOURLY_RATE) > 0
                    || amountOf(rate, hours).compareTo(MAX_LINE_AMOUNT) > 0
                    || (KIND_ADD.equals(cmd.kind()) && (rate.signum() <= 0 || cmd.userId() == null
                    || cmd.workDate() == null));
        }
        if (!bad && (KIND_MODIFY.equals(cmd.kind()) || KIND_CANCEL.equals(cmd.kind()))) {
            bad = !(LINE_ORIGINAL.equals(cmd.lineKind()) && cmd.consumptionId() != null)
                    && !(LINE_ADDED.equals(cmd.lineKind()) && cmd.addedLineId() != null);
        }
        if (!bad && KIND_REVERSAL.equals(cmd.kind())) {
            bad = cmd.reversesCorrectionId() == null;
        }
        if (bad) {
            throw new BusinessException(BudgetErrorCode.BUDGET_035);
        }
    }

    /**
     * 要求の内容のハッシュ（同じ command_id の内容違いを 409 にするため）。各項目を「null は N、値は S＋文字数＋:＋値」で
     * 連結する（区切り文字を含む任意の文字列でも、項目の境目と null／文字列 "null" の区別が一意に復元できる）。
     */
    static String requestHash(ShiftBudgetCorrectionCommand c) {
        StringBuilder canonical = new StringBuilder();
        for (Object v : new Object[] {c.allocationId(), c.targetMonth(), c.expectedRevision(), c.kind(), c.lineKind(),
                c.consumptionId(), c.addedLineId(), c.reversesCorrectionId(), c.userId(), c.workDate(), c.slotId(),
                c.shiftId(), plain(c.hours()), plain(c.hourlyRate()), c.content(), c.reason(), c.actorUserId()}) {
            if (v == null) {
                canonical.append('N');
            } else {
                String s = v.toString();
                canonical.append('S').append(s.length()).append(':').append(s);
            }
        }
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(canonical.toString().getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 が使えない", e);
        }
    }

    private static String plain(BigDecimal v) {
        return v == null ? null : v.stripTrailingZeros().toPlainString();
    }

    private static BigDecimal scale2(BigDecimal v) {
        return v == null ? null : v.setScale(2, RoundingMode.HALF_UP);
    }

    /** 消化の金額と同じ式・同じ丸め（時給 × 時間、小数2桁 HALF_UP）。 */
    private static BigDecimal amountOf(BigDecimal rate, BigDecimal hours) {
        return rate.multiply(hours).setScale(2, RoundingMode.HALF_UP);
    }

    /** UUIDv7 の採番（追加明細ID は ADD 行自身の ID と同じ値にする）。 */
    private static final class UuidV7Holder {
        static UUID next() {
            return com.mannschaft.app.common.UuidV7.generate();
        }
    }
}
