package com.mannschaft.app.shiftbudget.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.UuidV7;
import com.mannschaft.app.shiftbudget.ShiftBudgetErrorCode;
import com.mannschaft.app.shiftbudget.UuidBytes;
import com.mannschaft.app.shiftbudget.entity.ShiftBudgetClosePeriodEntity;
import com.mannschaft.app.shiftbudget.entity.ShiftBudgetClosingDayChangeEntity;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetClosePeriodRepository;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetClosingDayChangeRepository;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetClosingSettingRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 組織の締め期間の解決（期間解決器。CMP-260909-2152 確定設計 r12 §2）。
 *
 * <p>期間キー M の期間は、確定済みの期間行があればその値（境界は固定）、無ければ締め日履歴から算出する
 * （{@link ShiftBudgetClosePeriodCalculator}）。仕訳日から期間を引くときは月キーではなく固定済み期間の範囲で引く。
 * 履歴・期間行は組織単位で1回の読取で取り、期間数に比例して文を増やさない（N+1 なし）。</p>
 *
 * <p>期間行の確定（{@link #ensureFixed}）は締め処理の前に独立 TX で行う。先頭行を {@code FOR UPDATE} で取って締め日変更と直列化し、
 * 以後の失敗でも期間行は残る（安全側）。</p>
 */
@Service
@RequiredArgsConstructor
public class ShiftBudgetClosePeriodResolver {

    private final ShiftBudgetClosingSettingRepository settingRepository;
    private final ShiftBudgetClosingDayChangeRepository changeRepository;
    private final ShiftBudgetClosePeriodRepository periodRepository;

    /**
     * 解決した締め期間。
     *
     * @param periodKey  期間キー
     * @param start      期間開始日
     * @param end        期間終了日（締め日）
     * @param closingDay 締め日（0＝末日）
     * @param fixed      期間行として確定済みか
     */
    public record ResolvedPeriod(YearMonth periodKey, LocalDate start, LocalDate end, int closingDay, boolean fixed) {
    }

    /**
     * 手動締めで利用者が確認した期間の境界（確認ダイアログが表示した開始日・終了日。CMP-260909-2152 r18 P2-2）。
     *
     * @param start 確認した開始日
     * @param end   確認した終了日
     */
    public record ExpectedBoundary(LocalDate start, LocalDate end) {

        public ExpectedBoundary {
            java.util.Objects.requireNonNull(start, "start");
            java.util.Objects.requireNonNull(end, "end");
        }

        /** 解決した期間の境界が確認した境界と一致するか。 */
        public boolean matches(ResolvedPeriod period) {
            return start.equals(period.start()) && end.equals(period.end());
        }
    }

    /** 確認した境界が null でなく、解決した期間と食い違えば 409 SHIFT_BUDGET_034（書き込みの前に呼ぶ）。 */
    public static ResolvedPeriod requireBoundary(ResolvedPeriod period, ExpectedBoundary expected) {
        if (expected != null && !expected.matches(period)) {
            throw new BusinessException(ShiftBudgetErrorCode.CLOSE_PERIOD_BOUNDARY_CHANGED);
        }
        return period;
    }

    /** 組織の締め日履歴から、期間キー M に有効な締め日を返す関数（effective_period_key &lt;= M のうち revision 最大、無ければ0）。 */
    @Transactional(readOnly = true)
    public Function<YearMonth, Integer> closingDayFunction(Long organizationId) {
        return closingDayFunction(changeRepository.findByOrganizationIdOrderByRevisionAsc(organizationId));
    }

    static Function<YearMonth, Integer> closingDayFunction(List<ShiftBudgetClosingDayChangeEntity> changes) {
        List<Change> snapshot = new ArrayList<>(changes.size());
        for (ShiftBudgetClosingDayChangeEntity c : changes) {
            snapshot.add(new Change(YearMonth.parse(c.getEffectivePeriodKey()), c.getRevision(), c.getClosingDay()));
        }
        return key -> {
            Change best = null;
            for (Change c : snapshot) {
                if (!c.effective().isAfter(key) && (best == null || c.revision() > best.revision())) {
                    best = c;
                }
            }
            return best == null ? 0 : best.closingDay();
        };
    }

    private record Change(YearMonth effective, int revision, int closingDay) {
    }

    /** 期間キー M の締め期間（確定済みならその値）。 */
    @Transactional(readOnly = true)
    public ResolvedPeriod resolve(Long organizationId, YearMonth periodKey) {
        return periodRepository.findByOrganizationIdAndPeriodKey(organizationId, periodKey.toString())
                .map(ShiftBudgetClosePeriodResolver::fromRow)
                .orElseGet(() -> compute(periodKey, closingDayFunction(organizationId)));
    }

    /** 期間キーの範囲 [from, to] の期間一覧（確定済みはその値、未確定は算出）。履歴と期間行を1回ずつ読む。 */
    @Transactional(readOnly = true)
    public List<ResolvedPeriod> list(Long organizationId, YearMonth from, YearMonth to) {
        Function<YearMonth, Integer> fn = closingDayFunction(organizationId);
        Map<String, ShiftBudgetClosePeriodEntity> fixed = periodRepository
                .findByOrganizationIdAndPeriodKeyBetweenOrderByPeriodKeyAsc(organizationId, from.toString(), to.toString())
                .stream().collect(Collectors.toMap(ShiftBudgetClosePeriodEntity::getPeriodKey, p -> p));
        List<ResolvedPeriod> out = new ArrayList<>();
        for (YearMonth m = from; !m.isAfter(to); m = m.plusMonths(1)) {
            ShiftBudgetClosePeriodEntity row = fixed.get(m.toString());
            out.add(row != null ? fromRow(row) : compute(m, fn));
        }
        return out;
    }

    /** 組織の確定済み期間の最大期間キー（旧締めの取り込み行を含む）。無ければ null。 */
    @Transactional(readOnly = true)
    public YearMonth maxFixedKey(Long organizationId) {
        String key = periodRepository.findMaxPeriodKey(organizationId);
        return key == null ? null : YearMonth.parse(key);
    }

    /**
     * 期間行を確定する（無ければ作る）。独立 TX: 先頭行を {@code FOR UPDATE}（INSERT IGNORE の後）で取り、既存を読み、無ければ INSERT する。
     * 以後の失敗でも期間行は残る。
     *
     * <p>先頭行ロックの下で、実際に確定した（または既に確定済みの）期間の終了日が {@code latestEnd} 以前であることを再検証する。
     * 呼び出し側の終了判定の後に締め日変更が割り込んで期間が未終了になっていた場合は、この TX をロールバックして
     * 409 SHIFT_BUDGET_032 で中断する（期間行も作らない）。</p>
     *
     * <p>{@code expected}（手動締めの指定期間 M だけが渡す）があれば、同じロックの下で確定する（または確定済みの）境界と照合し、
     * 食い違えば TX をロールバックして 409 SHIFT_BUDGET_034 で中断する（期間行も作らない。r18 P2-2）。終了の判定を先に行う。</p>
     *
     * @param latestEnd 期間の終了日として許す最新日（手動締めは今日、日次バッチは昨日）
     * @param expected  利用者が確認した境界（照合しないときは null）
     * @throws BusinessException 期間が未終了（SHIFT_BUDGET_032）、確認した境界と食い違う（SHIFT_BUDGET_034）
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public ResolvedPeriod ensureFixed(Long organizationId, YearMonth periodKey, LocalDate latestEnd,
                                      ExpectedBoundary expected) {
        // 先頭行は FOR UPDATE を先に取る（既にあれば INSERT IGNORE の共有ロックを経由しないので、並行する確定同士が
        // 共有ロック→排他ロックの昇格でデッドロックしない）。無ければ作ってからロックし直す
        if (settingRepository.findByOrganizationIdForUpdate(organizationId).isEmpty()) {
            settingRepository.insertIgnore(UuidBytes.toBytes(UuidV7.generate()), organizationId);
            settingRepository.findByOrganizationIdForUpdate(organizationId);
        }
        var existing = periodRepository.findByOrganizationIdAndPeriodKey(organizationId, periodKey.toString());
        if (existing.isPresent()) {
            return requireBoundary(requireEnded(fromRow(existing.get()), latestEnd), expected);
        }
        ResolvedPeriod computed = requireBoundary(
                requireEnded(compute(periodKey, closingDayFunction(organizationId)), latestEnd), expected);
        ShiftBudgetClosePeriodEntity saved = periodRepository.saveAndFlush(ShiftBudgetClosePeriodEntity.builder()
                .organizationId(organizationId)
                .periodKey(periodKey.toString())
                .periodStart(computed.start())
                .periodEnd(computed.end())
                .closingDay(computed.closingDay())
                .build());
        return fromRow(saved);
    }

    private static ResolvedPeriod requireEnded(ResolvedPeriod period, LocalDate latestEnd) {
        if (period.end().isAfter(latestEnd)) {
            throw new BusinessException(ShiftBudgetErrorCode.CLOSE_PERIOD_NOT_ENDED);
        }
        return period;
    }

    private static ResolvedPeriod compute(YearMonth key, Function<YearMonth, Integer> fn) {
        ShiftBudgetClosePeriodCalculator.ClosePeriod p = ShiftBudgetClosePeriodCalculator.period(key, fn);
        return new ResolvedPeriod(p.periodKey(), p.start(), p.end(), p.closingDay(), false);
    }

    private static ResolvedPeriod fromRow(ShiftBudgetClosePeriodEntity row) {
        return new ResolvedPeriod(YearMonth.parse(row.getPeriodKey()), row.getPeriodStart(), row.getPeriodEnd(),
                row.getClosingDay(), true);
    }
}
