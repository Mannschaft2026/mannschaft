package com.mannschaft.app.membership.event;

import com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode;
import com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.membership.repository.MembershipRepository;
import com.mannschaft.app.role.event.MembershipChangedEvent;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 一括退出イベントを既存の後始末リスナーへ渡すアダプタ（CMP-261124-0159・F01.2 03「非公開化フロー」手順 5・精査 M-4）。
 *
 * <p>{@link MembershipsBulkEndedEvent} を発行元のコミット後（{@code AFTER_COMMIT}）に非同期（{@code event-pool}）で受け、
 * 1,000 人単位のトランザクションごとに、1 件ずつの退出（{@code MembershipService#leave}）が発行するのと同じイベント
 * （{@link MembershipChangedEvent}（REMOVED）・{@link MembershipEndedEvent}。どちらも一括退出の再発行である印つき）
 * を発行する。既存の後始末リスナー（チャンネルメンバー・権限キャッシュ・サポーター数・ダッシュボードのキャッシュ無効化ほか）は
 * 変更せず、そのまま同じ処理を行う。発行元のトランザクションの中では人数分のイベントを発行しない。</p>
 *
 * <p><b>同期で行う後始末と遅延の扱い（購読者の点検。CMP-261124-0159）</b>: 1 件ずつの退出で同期に行う後始末のうち、
 * 遅れて届くと退出後の再加入・再招待と取り違えるものは、発行元（{@code TeamVisibilityTransitionFacade}）が退出と同じ
 * トランザクションで集合演算で確定し、ここで再発行するイベントには {@link MembershipChangedEvent#appliedInIssuingTransaction()}
 * を立てて重ねて処理させない: 認可キャッシュ世代（{@code RolePermissionCacheMembershipListener}）、チーム系チャンネルの参加行
 * （{@code ChatMembershipRevokeListener}。旧在籍由来の招待制チャンネルの参加も必ず消え、再加入後の参加行は残る）、在籍数
 * （{@code TeamMemberCountListener}。再加入の有無にかかわらず旧在籍の終了を反映）。そのほかの購読者（ダッシュボード・
 * チーム詳細のキャッシュ無効化、支払い資格、個人時間割、行事・予定の代理、Google カレンダー連携、確認通知、マイスコープフォルダ。
 * 組織スコープ専用の委員会・組織詳細は対象外）は利用者とスコープの今の状態に対する後始末なので、退出後に再加入した利用者には
 * 渡さない（再加入後の状態を消さない）。非同期（event-pool）の購読側（頑張り記録の共有の失効・会費の受益者適格の見直し）は、
 * 人数分のタスクで待ち行列を溢れさせないよう、一括イベントを 1 件として処理し、再発行分は見送る。</p>
 *
 * <p>閲覧の拒否は後始末の完了を待たない: 外した利用者の在籍はコミットの時点で終わっており、チームの中身は
 * F00 §20 の親チーム上限で既に拒否される。後始末の 1 区切りが失敗しても他の区切りは続け、失敗は ERROR で残す
 * （区切り単位でロールバックされ、日次の補正バッチ・次の操作で収束する既存の後始末と同じ扱い）。</p>
 */
@Slf4j
@Component
public class MembershipsBulkEndedEventAdapter {

    /** 1 トランザクションで既存リスナーへ渡す人数（F01.2 03「1000 人単位」）。 */
    static final int CHUNK_SIZE = 1000;

    private final ApplicationEventPublisher eventPublisher;
    private final TransactionTemplate chunkTx;
    private final MembershipRepository membershipRepository;

    public MembershipsBulkEndedEventAdapter(ApplicationEventPublisher eventPublisher,
                                            PlatformTransactionManager transactionManager,
                                            MembershipRepository membershipRepository) {
        this.eventPublisher = eventPublisher;
        this.membershipRepository = membershipRepository;
        this.chunkTx = new TransactionTemplate(transactionManager);
        this.chunkTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "非公開化で一括に外したサポーターの在籍終了を既存の後始末リスナー（チャット参加行・権限キャッシュ・"
                    + "サポーター数・ダッシュボード等）へ渡す処理であり、止めると 1 件ずつの退出と後始末の結果がずれるため常時実行する")
    @Async("event-pool")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onMembershipsBulkEnded(MembershipsBulkEndedEvent event) {
        List<MembershipsBulkEndedEvent.EndedMembership> ended = event.ended();
        for (int from = 0; from < ended.size(); from += CHUNK_SIZE) {
            List<MembershipsBulkEndedEvent.EndedMembership> chunk =
                    ended.subList(from, Math.min(from + CHUNK_SIZE, ended.size()));
            try {
                chunkTx.executeWithoutResult(status -> publishChunk(event, chunk));
            } catch (RuntimeException e) {
                log.error("一括退出の後始末の区切りに失敗しました: scopeType={}, scopeId={}, reason={}, from={}, size={}",
                        event.scopeType(), event.scopeId(), event.reason(), from, chunk.size(), e);
            }
        }
    }

    /**
     * 1 区切りぶんを発行する。退出から後始末までの間に同じスコープへ再加入した利用者には {@link MembershipChangedEvent}
     * （REMOVED。購読側はユーザー ID とスコープだけで今の状態を消すため、再加入後の状態を消してしまう）を渡さない。
     * {@link MembershipEndedEvent} は終了時刻つきで常に渡す（購読側が終えた加入期間に限る）。再加入の判定は {@code FOR SHARE} で読み、この区切りの
     * トランザクションが終わるまで新しい再加入と直列化する。終えた加入期間に束縛された失効
     * （頑張り記録の共有の失効）は一括イベントの購読側が再加入に関わらず行う。
     */
    private void publishChunk(MembershipsBulkEndedEvent event, List<MembershipsBulkEndedEvent.EndedMembership> chunk) {
        Set<Long> userIds = new HashSet<>();
        chunk.forEach(m -> userIds.add(m.userId()));
        Set<Long> rejoined = new HashSet<>(
                membershipRepository.lockActiveUserIdsInScope(event.scopeType(), event.scopeId(), userIds));
        chunk.forEach(m -> publishLeaveEvents(event, m, rejoined.contains(m.userId())));
    }

    /**
     * {@code MembershipService#leave} が 1 件の退出で発行するのと同じイベントを発行する（監査イベントは SUPPORTER 対象外で発行しない）。
     * 発行元のトランザクションで確定済みの後始末（認可キャッシュ世代 1 回・チーム系チャンネルの参加行・在籍数）は
     * {@link MembershipChangedEvent#appliedInIssuingTransaction()} を立てて重ねて処理させない。
     */
    private void publishLeaveEvents(MembershipsBulkEndedEvent event, MembershipsBulkEndedEvent.EndedMembership m,
                                    boolean rejoined) {
        ScopeType scopeType = ScopeType.valueOf(event.scopeType());
        if (!rejoined) {
            eventPublisher.publishEvent(new MembershipChangedEvent(m.userId(), event.scopeType(), event.scopeId(),
                    MembershipChangedEvent.ChangeType.REMOVED, true));
        }
        // 在籍終了の後始末は再加入しても渡す。購読側は終了時刻（endedAt）で「終えた加入期間に由来するもの」に限るか
        //（確認通知・行事／予定の代理）、自分の書き込みと同じ tx で今の在籍を確かめて再加入済みなら何もしない
        //（マイスコープフォルダ・Google カレンダー連携。期間に依らない今の状態の後始末）。
        eventPublisher.publishEvent(new MembershipEndedEvent(m.userId(), scopeType, event.scopeId(), event.endedAt(), true));
        // 加入期間に束縛された頑張り記録の共有の失効（TeamEffortMembershipRevokedEvent）は、非同期の購読側が人数分の
        // タスクを event-pool に積まないよう、一括イベント（MembershipsBulkEndedEvent）を 1 件として処理する
        // EffortShareEventListener#onMembershipsBulkEnded が行う（ここでは 1 件ずつ再発行しない）
    }
}
