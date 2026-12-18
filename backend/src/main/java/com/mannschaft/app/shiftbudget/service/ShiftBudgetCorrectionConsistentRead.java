package com.mannschaft.app.shiftbudget.service;

import com.mannschaft.app.budget.BudgetErrorCode;
import com.mannschaft.app.budget.service.ShiftBudgetCorrectionQueryService;
import com.mannschaft.app.common.BusinessException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * CMP-260909-2152 月次締め後の訂正（budget）と、割当・消化（shiftbudget）を<b>同じ時点で整合した値</b>として読む部品
 * （Codex r8 P1／r9 P2）。{@code @Transactional} を付けない。
 *
 * <p>訂正の値と基準額・消化明細は別ドメインの別 TX で読むため、その間に締め・訂正・取消と再公開が確定すると、
 * 「締め前の基準額＋締め後の差額」「取消前の訂正情報＋再公開後の予定」のように、どの時点にも無い値ができる。
 * 締め記録の訂正番号は訂正が1件確定するたびに必ず増えるので、読む前と読んだ後の訂正番号（割当ごとの合計）が一致すれば、
 * その間の訂正の状態は一定で、間に読んだ訂正の値と基準額は同じ時点で整合している。一致しなければ読み直す。</p>
 *
 * <p>閾値判定・消化サマリ・割当の一覧・詳細・更新応答はすべてこの部品を通す（差額と基準額の世代ずれの型をここで断つ）。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ShiftBudgetCorrectionConsistentRead {

    /** 訂正番号が揃わないときに読み直す上限。 */
    static final int MAX_ATTEMPTS = 3;

    private final ShiftBudgetCorrectionQueryService correctionQueryService;

    /**
     * 割当が先に決まっている読取（詳細・閾値判定・サマリ）。
     *
     * @param read 基準額と訂正の値を読み、合成した結果を返す（何度呼ばれてもよい読取だけ）
     */
    public <T> T read(Collection<Long> allocationIds, Supplier<T> read) {
        return read(allocationIds, null, read, ignored -> allocationIds, Function.identity());
    }

    /**
     * 読取の結果から割当が決まるもの（一覧）や、1回目だけ別の手段で基準額を得るもの（更新応答）を含む一般形。
     *
     * @param knownIds  読む前に分かっている割当（一覧の初回など分からなければ空）
     * @param firstBase 1回目に使う基準額（更新応答の書込み結果。無ければ null で {@code readBase} を使う）
     * @param readBase  基準額の読取（何度呼ばれてもよい読取だけ）
     * @param idsOf     基準額に含まれる割当
     * @param combine   基準額に訂正の値を重ねる（訂正の値の読取はここで行う）
     * @throws BusinessException 訂正が続いて揃わないとき 409 {@code BUDGET_026}（誤った値を返さない）
     */
    public <B, T> T read(Collection<Long> knownIds, Supplier<B> firstBase, Supplier<B> readBase,
                         Function<B, Collection<Long>> idsOf, Function<B, T> combine) {
        Collection<Long> ids = knownIds == null ? List.of() : knownIds;
        Supplier<B> next = firstBase != null ? firstBase : readBase;
        int versionMisses = 0;
        int idMisses = 0;
        while (true) {
            Map<Long, Long> before = correctionQueryService.correctionVersions(ids);
            B base = next.get();
            next = readBase;
            Collection<Long> actual = idsOf.apply(base);
            if (!new HashSet<>(actual).equals(new HashSet<>(ids))) {
                // 読む前の訂正番号を、実際に読んだ割当について取り直す（一覧の初回・ページの中身が変わったとき）
                ids = List.copyOf(actual);
                if (++idMisses > MAX_ATTEMPTS) {
                    throw new BusinessException(BudgetErrorCode.BUDGET_026);
                }
                continue;
            }
            T result = combine.apply(base);
            Map<Long, Long> after = correctionQueryService.correctionVersions(ids);
            if (before.equals(after)) {
                return result;
            }
            log.info("CMP-260909-2152 読取中に訂正が確定したため読み直す: allocationIds={}, attempt={}", ids, versionMisses + 1);
            if (++versionMisses >= MAX_ATTEMPTS) {
                throw new BusinessException(BudgetErrorCode.BUDGET_026);
            }
        }
    }
}
