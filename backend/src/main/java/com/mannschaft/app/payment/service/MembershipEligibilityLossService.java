package com.mannschaft.app.payment.service;

import com.mannschaft.app.auth.service.WithdrawalStateQueryService;
import com.mannschaft.app.payment.connect.ScopeKind;
import com.mannschaft.app.payment.entity.MembershipEligibilityReconcileCursorEntity;
import com.mannschaft.app.payment.repository.MembershipEligibilityReconcileCursorRepository;
import com.mannschaft.app.payment.repository.MembershipSubscriptionRepository;
import com.mannschaft.app.payment.service.MembershipEligibilityLossRunner.EvaluationContext;
import com.mannschaft.app.payment.service.MembershipEligibilityLossRunner.Outcome;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;

/**
 * 受益者が項目スコープの適格を失った会費契約を「今の請求期間の終わり」で期末解約する
 * （CMP-261203-1520・マスター裁定 2026-12-03）。
 *
 * <p>受益者が適格を失うとは、スコープの所属（退会・除名・unfollow）、会員区分（MEMBER→SUPPORTER で「会員のみ」ON）、
 * スコープの存続（チーム／組織の論理削除・チームのアーカイブ）のいずれかが失われること。判定は購入時と同じ
 * {@link PaymentBeneficiaryEligibilityGate}。支払い済みの期間はそのまま使え（Stripe の
 * {@code cancel_at_period_end}）、再加入は新規加入し直しになる。</p>
 *
 * <p>イベント（{@code MembershipEligibilityLossListener}）と日次整合バッチ
 * （{@link MembershipEligibilityReconcileBatchService}）の双方から呼ばれる。イベントは「再判定のきっかけ」にすぎず、
 * 取りこぼし（イベントの出ない経路・消失）は日次バッチが補う。</p>
 *
 * <p><b>{@code @Transactional} は付けない。</b>契約ごとの処理は {@link MembershipEligibilityLossRunner} が
 * 独立トランザクションへ分解する（1 件の失敗で他契約を巻き込まない・Stripe をロック保持中の tx に抱えない）。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MembershipEligibilityLossService {

    /** 日次バッチが 1 回に読む候補 ID の件数。 */
    static final int RECONCILE_PAGE_SIZE = 500;

    /** 全ゼロの UUID（キーセットページングの開始位置。UUIDv7 はこれより必ず大きい）。 */
    private static final UUID MIN_UUID = new UUID(0L, 0L);

    /** 全 1 の UUID（キーセットの上端。UUIDv7 はこれ以下）。 */
    private static final UUID MAX_UUID = new UUID(-1L, -1L);

    private final MembershipSubscriptionRepository membershipSubscriptionRepository;
    private final MembershipEligibilityLossRunner runner;
    /** CMP-261203-2043: 利用者解約の意図（user_cancel_intent_id）の日次整合。 */
    private final MembershipUserCancelRunner userCancelRunner;
    private final WithdrawalStateQueryService withdrawalStateQueryService;
    private final MembershipEligibilityReconcileCursorRepository cursorRepository;
    @Qualifier("wallClock")
    private final Clock wallClock;
    /** CMP-261124-0159: 一括退出の再判定のうち、その場で処理する上限を超えた分を引き継ぐ専用ワーカー。 */
    @Qualifier("membership-eligibility-pool")
    private final java.util.concurrent.Executor bulkEligibilityExecutor;

    /**
     * スコープ単位の再判定（削除・アーカイブ・設定切替のイベント）をその場（event-pool）で処理する件数の上限。
     * 超える大きなスコープは event-pool を長時間占有するため、リスナー側では処理せず日次バッチへ委ねる（S5）。
     */
    @Value("${mannschaft.payment.eligibility.scope-inline-limit:200}")
    private int scopeInlineLimit = 200;

    /**
     * 日次バッチが 1 回に評価する<b>未予約</b>の契約数の上限（S4）。超えた分は次回へ回す。前回の終了位置はカーソル
     * （{@code membership_eligibility_reconcile_cursors}・SF3）に永続化し、翌回はその次から始める
     * （先頭固定だと末尾側の契約がいつまでも評価されない）。<b>予約中の契約はこの上限の対象外</b>で、毎回すべて
     * Stripe の実状態と突き合わせる（SF-A。翌日までの収束を保証する）。
     */
    @Value("${mannschaft.payment.eligibility-reconcile.max-per-run:5000}")
    private int reconcileMaxPerRun = 5_000;

    /**
     * 日次バッチ 1 回の経過時間の期限（SF-C）。超えたらその場で打ち切り、位置をカーソルへ残して翌回に続ける。
     * {@code @SchedulerLock} の最大保持（{@code lockAtMostFor}・40 分）は、この期限に実行中の 1 件の完了を足した値より
     * 長く取る。
     *
     * <p><b>期限は 2 つの走査で分ける</b>: 予約中の走査は期限の 2/3（既定 20 分）まで。超えて打ち切っても、未予約の走査は
     * 残り時間（全体の期限まで）で走らせる（予約中の件数が多くても、未予約＝所属を失った契約の予約が飢えない）。
     * Stripe の連続失敗で打ち切ったときは、未予約の走査も止める（Stripe の障害中は未予約の非適格の予約も失敗するため）。</p>
     *
     * <p><b>件数の限界</b>: Stripe の取得を 1 件 300ms 程度と見積もると、予約中の走査は 1 回あたり約 4,000 件
     * （ずれの無い契約は取得だけ・書き込みもロックも無い）。予約中の契約がこれを超える規模になると、1 回では全件に
     * 届かず、カーソルで日をまたいで巡回する（収束の遅れが「翌日」から「数日」になる）。その規模に近づいたら、取得を
     * 並列化するか期限を延ばすこと。</p>
     */
    @Value("${mannschaft.payment.eligibility-reconcile.max-duration:PT30M}")
    private Duration reconcileMaxDuration = Duration.ofMinutes(30);

    /**
     * Stripe 呼び出しがこの回数を超えて連続で失敗したら、その回の突き合わせを打ち切る（SF-C。Stripe の障害時に
     * 全契約ぶんの失敗を待ち続けて期限まで占有しない）。位置はカーソルへ残し、復旧後の翌回が続きから拾う。
     */
    @Value("${mannschaft.payment.eligibility-reconcile.max-consecutive-stripe-failures:20}")
    private int maxConsecutiveStripeFailures = 20;

    /** 受益者の ACTIVE/PAST_DUE 契約をすべて再判定する（所属の変更・終了のきっかけ）。 */
    public List<UUID> reevaluateBeneficiary(Long beneficiaryUserId) {
        if (beneficiaryUserId == null) {
            return List.of();
        }
        return process(membershipSubscriptionRepository.findEligibilityCandidateIdsByBeneficiary(
                beneficiaryUserId, MembershipEligibilityLossTxService.TARGET_STATUSES));
    }

    /**
     * 複数の受益者の契約をまとめて再判定する（CMP-261124-0159: 非公開化の一括退出のきっかけ）。
     *
     * <p>候補は 1,000 人単位で 1 本ずつ引き、<b>期末（{@code current_period_end}）が近い契約から</b>並べる（期末を過ぎると
     * もう 1 期分が請求されるため。期末が分からない契約は先頭）。上限（{@code scope-inline-limit}）以下ならその場で処理する。
     * 超えるときは event-pool を長時間占有しないよう、専用ワーカー（{@code membership-eligibility-pool}）へ引き継ぎ、
     * 1 件のジョブの中で上限件数ずつ区切りながら期末の近い順に予約する（日次整合バッチまで待たせない）。日次バッチは取りこぼしの保険。</p>
     *
     * <p>専用ワーカーへの投入が拒否されたときは握りつぶさず ERROR を残して例外を返す。</p>
     *
     * @return その場で予約した契約の ID（専用ワーカーへ引き継いだときは空）
     */
    public List<UUID> reevaluateBeneficiaries(java.util.Collection<Long> beneficiaryUserIds) {
        if (beneficiaryUserIds == null || beneficiaryUserIds.isEmpty()) {
            return List.of();
        }
        List<Long> ids = new ArrayList<>(new java.util.LinkedHashSet<>(beneficiaryUserIds));
        ids.removeIf(java.util.Objects::isNull);
        List<com.mannschaft.app.payment.repository.MembershipEligibilityCandidate> rows = new ArrayList<>();
        for (int from = 0; from < ids.size(); from += 1000) {
            rows.addAll(membershipSubscriptionRepository.findEligibilityCandidatesByBeneficiaries(
                    ids.subList(from, Math.min(from + 1000, ids.size())), MembershipEligibilityLossTxService.TARGET_STATUSES));
        }
        List<UUID> ordered = rows.stream()
                .sorted(java.util.Comparator.comparing(
                                com.mannschaft.app.payment.repository.MembershipEligibilityCandidate::currentPeriodEnd,
                                java.util.Comparator.nullsFirst(java.util.Comparator.<java.time.LocalDate>naturalOrder()))
                        .thenComparing(com.mannschaft.app.payment.repository.MembershipEligibilityCandidate::id))
                .map(com.mannschaft.app.payment.repository.MembershipEligibilityCandidate::id)
                .distinct()
                .toList();
        if (ordered.size() <= scopeInlineLimit) {
            return process(ordered);
        }
        log.info("適格喪失の再判定: 一括退出の対象が上限を超えるため専用ワーカーへ引き継ぎます 受益者={}, 対象={}, 上限={}",
                ids.size(), ordered.size(), scopeInlineLimit);
        submitBulkJob(ordered);
        return List.of();
    }

    /**
     * 期末の近い順に並べた候補を 1 件のジョブとして専用ワーカーへ投入する。拒否されるのはこの新規ジョブの投入だけで、
     * 拒否は ERROR を残して呼び出し元へ投げる（受付済みのジョブの続きは再投入しないので拒否されない）。
     */
    private void submitBulkJob(List<UUID> ordered) {
        try {
            bulkEligibilityExecutor.execute(() -> runBulkJob(ordered));
        } catch (java.util.concurrent.RejectedExecutionException e) {
            log.error("適格喪失の再判定: 一括退出の専用ワーカーへの投入が拒否されました（未処理は日次整合バッチが拾い直します）"
                    + " 未処理={}", ordered.size(), e);
            throw e;
        }
    }

    /**
     * 受付済みのジョブを同じワーカーの中で最後まで処理する。上限件数ずつ区切って処理し（契約ごとの予約は Runner が
     * 個別にコミットする）、ある範囲が失敗しても ERROR を残して残りの範囲を続ける（受付済みの残りを失わない）。
     */
    private void runBulkJob(List<UUID> ordered) {
        int step = Math.max(scopeInlineLimit, 1);
        for (int from = 0; from < ordered.size(); from += step) {
            int to = Math.min(from + step, ordered.size());
            try {
                process(ordered.subList(from, to));
            } catch (RuntimeException e) {
                // この範囲の失敗は次回の再判定・日次整合バッチが拾い直す。残りの範囲は続けて処理する。
                log.error("適格喪失の再判定: 一括退出の再判定が範囲の途中で失敗しました 範囲={}..{}, 全体={}",
                        from, to, ordered.size(), e);
            }
        }
    }

    /** スコープ全体の ACTIVE/PAST_DUE 契約を再判定する（スコープの削除・アーカイブ・設定変更のきっかけ）。 */
    public List<UUID> reevaluateScope(ScopeKind scopeKind, Long scopeId) {
        if (scopeKind == null || scopeId == null) {
            return List.of();
        }
        List<UUID> candidates = membershipSubscriptionRepository.findEligibilityCandidateIdsByScope(
                scopeKind, scopeId, MembershipEligibilityLossTxService.TARGET_STATUSES);
        if (candidates.size() > scopeInlineLimit) {
            // 大きなスコープをここで処理すると event-pool を長時間占有する（S5）。取りこぼしではなく、
            // 日次整合バッチ（MembershipEligibilityReconcileBatchService）が拾う前提の意図的な委譲。
            log.warn("適格喪失の再判定: 対象が閾値を超えるため日次バッチへ委ねます scopeKind={}, scopeId={}, 対象={}, 閾値={}",
                    scopeKind, scopeId, candidates.size(), scopeInlineLimit);
            return List.of();
        }
        return process(candidates);
    }

    /**
     * 日次整合バッチ（再検分の安全網）。2 つの走査を順に行う。
     *
     * <ol>
     *   <li><b>予約中の契約（SF-A）</b>: 期末解約が予約済み（由来を問わない）、または発行の意図が残っている契約を、
     *       件数の上限と無関係に<b>毎回すべて</b>評価する。Stripe の実状態を取得して突き合わせ、Stripe が予約なしなら
     *       新しい冪等キーで true を送り直す（どの窓が漏れても翌日には揃う）。払い手退会の復旧の最中は対象外。
     *       意図が残った未予約の契約は、適格なら Stripe を false へ揃え、非適格なら発行し直す。</li>
     *   <li><b>未予約の契約</b>: 適格を再判定し、非適格なら期末解約を予約する。件数の上限
     *       （{@code max-per-run}）で打ち切り、前回の終了位置（カーソル）の次から始める。</li>
     * </ol>
     *
     * <p>全体に経過時間の期限があり（{@code max-duration}）、Stripe 呼び出しの連続失敗が閾値を超えても打ち切る（SF-C）。
     * 打ち切った位置はカーソルに残り、翌回が続きから拾う。処理で候補から外れることはないため、オフセットではなく
     * ID のキーセットで進める。</p>
     */
    public List<UUID> reconcileAll() {
        EvaluationContext context = newContext();
        Instant startedAt = Instant.now(wallClock);
        Sweep sweep = new Sweep(startedAt.plus(reconcileMaxDuration.multipliedBy(2).dividedBy(3)),
                startedAt.plus(reconcileMaxDuration));
        Stop stop = sweepReserved(context, sweep);
        // 予約中の走査が期限で打ち切られても、未予約の走査は残り時間で走らせる。Stripe の連続失敗なら止める。
        if (stop != Stop.STRIPE_FAILURES) {
            sweepUnreserved(context, sweep);
        }
        log.info("適格喪失の日次整合: 評価={}, 予約={}, 失敗={}", sweep.evaluated, sweep.scheduled.size(), sweep.failed);
        return List.copyOf(sweep.scheduled);
    }

    /** 1 回の日次整合の集計と期限。 */
    private static final class Sweep {
        /** 予約中の走査の期限（全体の期限の 2/3）。 */
        private final Instant reservedDeadline;
        /** 全体の期限（未予約の走査はこれまで走る）。 */
        private final Instant deadline;
        private final List<UUID> scheduled = new ArrayList<>();
        private int evaluated;
        private int failed;

        private Sweep(Instant reservedDeadline, Instant deadline) {
            this.reservedDeadline = reservedDeadline;
            this.deadline = deadline;
        }
    }

    /**
     * 契約 1 件を評価して集計する。
     *
     * <p>利用者解約の意図が残る契約は、適格の再判定より先に Stripe の実状態で収束させる（CMP-261203-2043）。
     * その収束が失敗し、Stripe の連続失敗が閾値を超えたら、この契約の適格の再判定は見送る（同じ Stripe 障害へ
     * 続けて呼び出さない。走査の打ち切りは次の契約の前の {@link #checkStop} が判断する）。失敗は 1 件として数える。</p>
     *
     * @param hasUserCancelIntent 利用者解約の意図が残っているか（無ければ収束の処理を呼ばない）
     */
    private void evaluate(UUID id, EvaluationContext context, Sweep sweep, boolean hasUserCancelIntent) {
        sweep.evaluated++;
        boolean failed = false;
        if (hasUserCancelIntent) {
            try {
                userCancelRunner.reconcileIntent(id, context);
            } catch (Exception e) {
                log.error("利用者解約の意図の日次整合に失敗しました（次回に拾い直します） subscriptionId={}", id, e);
                failed = true;
                if (context.consecutiveStripeFailures() > maxConsecutiveStripeFailures) {
                    sweep.failed++;
                    return;
                }
            }
        }
        Outcome outcome = runner.process(id, context, true);
        if (outcome == Outcome.SCHEDULED) {
            sweep.scheduled.add(id);
        } else if (outcome == Outcome.FAILED) {
            failed = true;
        }
        if (failed) {
            sweep.failed++;
        }
    }

    /** 走査の打ち切り理由。 */
    private enum Stop {
        /** 打ち切らない（最後まで読み切った）。 */
        NONE,
        /** 経過時間の期限。 */
        DEADLINE,
        /** Stripe 呼び出しの連続失敗。 */
        STRIPE_FAILURES
    }

    /** 期限超過、または Stripe 呼び出しの連続失敗が閾値を超えたら打ち切る（SF-C）。 */
    private Stop checkStop(EvaluationContext context, Sweep sweep, Instant deadline) {
        if (!Instant.now(wallClock).isBefore(deadline)) {
            log.warn("適格喪失の日次整合: 経過時間の期限（{}）に達したため打ち切ります（位置はカーソルに残し翌回に続けます） 評価={}",
                    deadline, sweep.evaluated);
            return Stop.DEADLINE;
        }
        if (context.consecutiveStripeFailures() > maxConsecutiveStripeFailures) {
            log.error("適格喪失の日次整合: Stripe 呼び出しが {} 回を超えて連続で失敗したため打ち切ります"
                    + "（位置はカーソルに残し翌回に続けます） 評価={}", maxConsecutiveStripeFailures, sweep.evaluated);
            return Stop.STRIPE_FAILURES;
        }
        return Stop.NONE;
    }

    /**
     * 予約中の契約をすべて評価する。最後まで読み切ったら {@link Stop#NONE}。期限（予約中の期限）・連続失敗で打ち切ったら、
     * 最後に評価した位置をカーソル（{@code KEY_RESERVED}）へ残してその理由を返す。再開時は残した位置の次から末尾まで、続けて先頭からその位置までを読む
     * （打ち切りが続いても全契約へ届く）。
     */
    private Stop sweepReserved(EvaluationContext context, Sweep sweep) {
        UUID start = loadCursor(MembershipEligibilityReconcileCursorEntity.KEY_RESERVED);
        List<UUID[]> ranges = new ArrayList<>();
        if (start == null) {
            ranges.add(new UUID[] {MIN_UUID, MAX_UUID});
        } else {
            ranges.add(new UUID[] {start, MAX_UUID});
            ranges.add(new UUID[] {MIN_UUID, start});
        }
        UUID lastEvaluated = start;
        for (UUID[] range : ranges) {
            UUID after = range[0];
            while (true) {
                List<UUID> page = membershipSubscriptionRepository.findReservedReconcileCandidateIds(
                        after, range[1], MembershipEligibilityLossTxService.TARGET_STATUSES,
                        PageRequest.of(0, RECONCILE_PAGE_SIZE));
                if (page.isEmpty()) {
                    break;
                }
                // CMP-261203-2043: 利用者解約の意図が残る契約だけを先に絞る（意図の無い契約で読み取りを増やさない）。
                java.util.Set<UUID> withUserCancelIntent =
                        new java.util.HashSet<>(membershipSubscriptionRepository.findIdsWithUserCancelIntent(page));
                for (UUID id : page) {
                    Stop stop = checkStop(context, sweep, sweep.reservedDeadline);
                    if (stop != Stop.NONE) {
                        saveCursor(MembershipEligibilityReconcileCursorEntity.KEY_RESERVED, lastEvaluated);
                        return stop;
                    }
                    lastEvaluated = id;
                    evaluate(id, context, sweep, withUserCancelIntent.contains(id));
                }
                after = page.get(page.size() - 1);
                // ページごとに位置を残す（プロセス停止でも続きから拾える）。
                saveCursor(MembershipEligibilityReconcileCursorEntity.KEY_RESERVED, lastEvaluated);
            }
        }
        saveCursor(MembershipEligibilityReconcileCursorEntity.KEY_RESERVED, null);
        return Stop.NONE;
    }

    /**
     * 未予約の契約を、カーソルの次から上限件数まで評価する。上限・期限・連続失敗で打ち切ったら最後に評価した位置を
     * カーソルへ残し、末尾まで読み切ったら先頭へ戻す。<b>上限ちょうどで末尾に達した</b>ときは、次の 1 件を引いて
     * 残りが無いことを確かめ、カーソルを先頭へ戻す（次回が空振りしない）。
     */
    private void sweepUnreserved(EvaluationContext context, Sweep sweep) {
        final String key = MembershipEligibilityReconcileCursorEntity.KEY_UNRESERVED;
        UUID cursor = loadCursor(key);
        UUID after = cursor != null ? cursor : MIN_UUID;
        UUID lastEvaluated = cursor;
        int evaluated = 0;
        boolean unfinished = false;
        outer:
        while (true) {
            int remaining = reconcileMaxPerRun - evaluated;
            if (remaining <= 0) {
                unfinished = !membershipSubscriptionRepository.findUnreservedReconcileCandidateIdsAfter(
                        after, MembershipEligibilityLossTxService.TARGET_STATUSES, PageRequest.of(0, 1)).isEmpty();
                if (unfinished) {
                    log.warn("適格喪失の日次整合: 1 回あたりの上限に達したため残りは翌回（カーソルの次）から評価します 評価={}, 上限={}",
                            evaluated, reconcileMaxPerRun);
                }
                break;
            }
            List<UUID> page = membershipSubscriptionRepository.findUnreservedReconcileCandidateIdsAfter(
                    after, MembershipEligibilityLossTxService.TARGET_STATUSES,
                    PageRequest.of(0, Math.min(RECONCILE_PAGE_SIZE, remaining)));
            if (page.isEmpty()) {
                break;
            }
            for (UUID id : page) {
                if (checkStop(context, sweep, sweep.deadline) != Stop.NONE) {
                    unfinished = true;
                    break outer;
                }
                evaluated++;
                lastEvaluated = id;
                // 未予約の走査の候補は利用者解約の意図を持たない（findUnreservedReconcileCandidateIdsAfter が除外する）。
                evaluate(id, context, sweep, false);
            }
            after = page.get(page.size() - 1);
            saveCursor(key, lastEvaluated);
        }
        saveCursor(key, unfinished ? lastEvaluated : null);
    }

    private UUID loadCursor(String key) {
        try {
            return cursorRepository.findByCursorKey(key).map(MembershipEligibilityReconcileCursorEntity::getLastId)
                    .orElse(null);
        } catch (Exception e) {
            // カーソルを読めなければ先頭から評価する（評価自体は冪等）。
            log.error("適格喪失の日次整合: カーソルの読み込みに失敗しました（先頭から評価します） key={}", key, e);
            return null;
        }
    }

    private void saveCursor(String key, UUID lastId) {
        try {
            Instant now = Instant.now(wallClock);
            MembershipEligibilityReconcileCursorEntity cursor = cursorRepository.findByCursorKey(key)
                    .orElseGet(() -> MembershipEligibilityReconcileCursorEntity.at(key, null, now));
            cursor.advanceTo(lastId, now);
            cursorRepository.save(cursor);
        } catch (Exception e) {
            // カーソルを残せなくても評価自体は済んでいる。次回は前回の位置（または先頭）から再評価するだけ。
            log.error("適格喪失の日次整合: カーソルの保存に失敗しました（次回は前回の位置から評価し直します） key={}", key, e);
        }
    }

    private List<UUID> process(List<UUID> candidateIds) {
        if (candidateIds.isEmpty()) {
            return List.of();
        }
        EvaluationContext context = newContext();
        List<UUID> scheduled = new ArrayList<>();
        int failed = 0;
        for (UUID id : candidateIds) {
            Outcome outcome = runner.process(id, context, false);
            if (outcome == Outcome.SCHEDULED) {
                scheduled.add(id);
            } else if (outcome == Outcome.FAILED) {
                failed++;
            }
        }
        log.info("適格喪失の再判定: 対象={}, 予約={}, 失敗={}（失敗は次回の再判定・日次バッチが拾い直す）",
                candidateIds.size(), scheduled.size(), failed);
        return List.copyOf(scheduled);
    }

    private EvaluationContext newContext() {
        return new EvaluationContext(new HashSet<>(withdrawalStateQueryService.findUserIdsWithPendingWithdrawal()));
    }
}
