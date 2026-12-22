package com.mannschaft.app.payment.service;

import com.mannschaft.app.admin.batch.BatchEndpoint;
import com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode;
import com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.UUID;

/**
 * 適格喪失の取りこぼしを日次で整合する夜次バッチ（CMP-261203-1520）。
 *
 * <p>退会・降格・スコープの削除などのイベントは永続化されない Spring のインメモリイベントで、commit 後・非同期処理の前の
 * プロセス停止や投入拒否で失われうる。さらに、{@code TeamOrgMembershipRemovalCommandService} のようにイベントを出さない
 * 経路や直接の DB 更新で所属が失われることもある。本バッチが、期末解約が未予約（または払い手退会由来）の ACTIVE/PAST_DUE
 * 契約を全件再判定してそれらを補う。1 回の非適格判定で予約する（猶予・連続判定はしない）。</p>
 *
 * <p>CMP-261203-2043: 利用者の解約の意図（{@code user_cancel_intent_id}）が残る契約も予約中の走査に含め、適格の再判定より
 * 先に {@link MembershipUserCancelRunner#reconcileIntent} が Stripe の実状態で収束させる（Stripe=予約中なら USER で確定、
 * 予約しないまま期限を過ぎた意図は消す）。</p>
 *
 * <p><b>{@code @Transactional} は付けない。</b>契約ごとの処理は {@link MembershipEligibilityLossRunner} が
 * 独立トランザクションに分解する（バッチ全体を 1 tx で包むと、1 件の DB 失敗で成功済みの契約の DB 変更が巻き戻る一方、
 * 先に成功した Stripe の {@code cancel_at_period_end=true} は戻らない）。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MembershipEligibilityReconcileBatchService {

    private final MembershipEligibilityLossService eligibilityLossService;

    /**
     * 予約中の契約は毎回すべて Stripe の実状態と突き合わせ、未予約の契約は適格を再判定する（安全網）。
     * 毎日 03:40 JST（払い手退会の再試行バッチ 03:20 の後）。
     *
     * <p>未予約の契約の評価件数には上限があり（{@code mannschaft.payment.eligibility-reconcile.max-per-run}・既定 5,000）、
     * 超えた分は翌回へ回す。前回の終了位置は永続化したカーソルで引き継ぐため、繰り返せば全契約が順に巡る。
     * 全体には経過時間の期限（{@code max-duration}・既定 30 分）と Stripe の連続失敗の閾値があり、超えたら位置を
     * カーソルへ残して打ち切る。ロックの最大保持（40 分）は、この期限に実行中の 1 件の完了を足しても余る長さ。</p>
     */
    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "止めると所属を失った会員への継続課金が期末解約されないまま続き、DB と Stripe の予約状態のずれも"
                    + "翌日以降へ残る。送る Stripe 操作は期末解約の予約（true）と、適格に戻った契約の予約取り消し（false）の"
                    + "2 つだけで、どちらも状態として冪等。決済の閉栓中に止めても得るものがなく、再判定は毎回状態から導出する")
    @BatchEndpoint(name = "membership-eligibility-reconcile",
            description = "受益者の適格喪失に伴う会費契約の期末解約を全件再判定する（CMP-261203-1520・日次）")
    @Scheduled(cron = "${mannschaft.payment.eligibility-reconcile.cron:0 40 3 * * *}", zone = "Asia/Tokyo")
    @SchedulerLock(name = "membership_eligibility_reconcile", lockAtMostFor = "PT40M", lockAtLeastFor = "PT1M")
    public void reconcile() {
        List<UUID> scheduled = eligibilityLossService.reconcileAll();
        log.info("適格喪失の日次整合バッチ完了: 新たに期末解約を予約={}件", scheduled.size());
    }
}
