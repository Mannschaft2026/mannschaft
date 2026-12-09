package com.mannschaft.app.membership.event;

import com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode;
import com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy;
import com.mannschaft.app.membership.domain.ScopeType;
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

import java.util.List;

/**
 * 一括退出イベントを既存の後始末リスナーへ渡すアダプタ（CMP-261124-0159・F01.2 03「非公開化フロー」手順 5・精査 M-4）。
 *
 * <p>{@link MembershipsBulkEndedEvent} を発行元のコミット後（{@code AFTER_COMMIT}）に非同期（{@code event-pool}）で受け、
 * 1,000 人単位のトランザクションごとに、1 件ずつの退出（{@code MembershipService#leave}）が発行するのと同じイベント
 * （{@link MembershipChangedEvent}（REMOVED）・{@link MembershipEndedEvent}・TEAM なら {@link TeamEffortMembershipRevokedEvent}）
 * を発行する。既存の後始末リスナー（チャンネルメンバー・権限キャッシュ・サポーター数・ダッシュボードのキャッシュ無効化ほか）は
 * 変更せず、そのまま同じ処理を行う。発行元のトランザクションの中では人数分のイベントを発行しない。</p>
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

    public MembershipsBulkEndedEventAdapter(ApplicationEventPublisher eventPublisher,
                                            PlatformTransactionManager transactionManager) {
        this.eventPublisher = eventPublisher;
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
                chunkTx.executeWithoutResult(status -> chunk.forEach(m -> publishLeaveEvents(event, m)));
            } catch (RuntimeException e) {
                log.error("一括退出の後始末の区切りに失敗しました: scopeType={}, scopeId={}, reason={}, from={}, size={}",
                        event.scopeType(), event.scopeId(), event.reason(), from, chunk.size(), e);
            }
        }
    }

    /** {@code MembershipService#leave} が 1 件の退出で発行するのと同じイベントを発行する（監査イベントは SUPPORTER 対象外で発行しない）。 */
    private void publishLeaveEvents(MembershipsBulkEndedEvent event, MembershipsBulkEndedEvent.EndedMembership m) {
        eventPublisher.publishEvent(new MembershipChangedEvent(
                m.userId(), event.scopeType(), event.scopeId(), MembershipChangedEvent.ChangeType.REMOVED));
        ScopeType scopeType = ScopeType.valueOf(event.scopeType());
        eventPublisher.publishEvent(new MembershipEndedEvent(m.userId(), scopeType, event.scopeId()));
        if (scopeType == ScopeType.TEAM) {
            eventPublisher.publishEvent(new TeamEffortMembershipRevokedEvent(event.scopeId(), m.userId(), m.membershipId()));
        }
    }
}
