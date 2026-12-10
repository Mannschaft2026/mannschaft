package com.mannschaft.app.websocket.access;

import com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode;
import com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy;
import com.mannschaft.app.common.websocket.StompAccessInvalidatedEvent;
import com.mannschaft.app.common.websocket.StompAccessKeys;
import com.mannschaft.app.membership.event.MembershipsBulkEndedEvent;
import com.mannschaft.app.role.event.MembershipChangedEvent;
import com.mannschaft.app.team.event.TeamMembersOnlyTransitionedEvent;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.time.Duration;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 受信資格が変わる変更を受けて、失効キーの世代を上げ、既存購読を再認可する（CMP-261124-0159 PR-WS・F00 §20.5.5・§0 #3）。
 *
 * <p>契機は (1) チームの公開範囲の変更（{@link TeamMembersOnlyTransitionedEvent}。外した人が 0 人でも発行される）、
 * (2) 在籍の終了とロール変更（{@link MembershipChangedEvent}・{@link MembershipsBulkEndedEvent}）、
 * (3) 関連 ACL の変更（{@link StompAccessInvalidatedEvent}。チャンネルメンバー行の削除など）。</p>
 *
 * <p>世代は<b>コミット前と AFTER_COMMIT の 2 回</b>上げる。コミット前の世代で旧状態を読んで作ったメモは、コミット後の
 * 世代で必ず失効する。AFTER_COMMIT では自ノードの既存購読を再認可し（非同期）、relay 有効時は他ノードへ配る。
 * 一括退出をコミット後に 1 人ずつ再発行する {@code MembershipChangedEvent}（{@code appliedInIssuingTransaction}）は、
 * 一括イベントで失効済みのため処理しない（人数分の世代更新・再認可を重ねない）。</p>
 *
 * <p><b>共有ストア（Valkey）に書けないとき</b>: コミット前の更新に失敗したら例外で発行元のトランザクションを巻き戻す
 * （DB だけがコミットされ、他ノードに旧世代と許可メモが残る状態を作らない）。コミット後の更新に失敗したら、このノードの
 * メモを全て捨て、届くまで 1 秒ごとに再送する（届いたら他ノードへ配り再認可する）。Valkey 不通の間は全ノードの
 * 送出ガードが世代を読めず送らず、読めなかったノードはメモを全て捨てる（復旧直後に旧許可を再利用しない）。</p>
 */
@Slf4j
@Component
public class StompAccessInvalidationListener implements DisposableBean {

    /** 共有ストアへ反映できなかった失効を再送する間隔。 */
    static final Duration RETRY_INTERVAL = Duration.ofSeconds(1);

    private final StompAccessGenerationStore generationStore;
    private final StompSubscriptionLedger ledger;
    private final StompAccessRevoker revoker;
    private final ObjectProvider<StompAccessRevocationRelay> relay;
    /** コミット後の世代更新が共有ストア（Valkey）に届かなかった失効キー。届くまで再送する。 */
    private final Set<String> pending = ConcurrentHashMap.newKeySet();
    private final ScheduledExecutorService retryExecutor = Executors.newSingleThreadScheduledExecutor(runnable -> {
        Thread thread = new Thread(runnable, "stomp-access-invalidation-retry");
        thread.setDaemon(true);
        return thread;
    });

    public StompAccessInvalidationListener(StompAccessGenerationStore generationStore, StompSubscriptionLedger ledger,
                                           StompAccessRevoker revoker, ObjectProvider<StompAccessRevocationRelay> relay) {
        this.generationStore = generationStore;
        this.ledger = ledger;
        this.revoker = revoker;
        this.relay = relay;
        retryExecutor.scheduleWithFixedDelay(this::retrySafely, RETRY_INTERVAL.toMillis(), RETRY_INTERVAL.toMillis(),
                TimeUnit.MILLISECONDS);
    }

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "WebSocket の既存購読へ、受信資格を失った利用者向けの本文を送らないため（F00 §20.5.5）")
    @TransactionalEventListener(phase = TransactionPhase.BEFORE_COMMIT, fallbackExecution = true)
    public void beforeCommit(TeamMembersOnlyTransitionedEvent event) {
        bumpBeforeCommit(Set.of(StompAccessKeys.team(event.teamId())));
    }

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "WebSocket の既存購読へ、受信資格を失った利用者向けの本文を送らないため（F00 §20.5.5）")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void afterCommit(TeamMembersOnlyTransitionedEvent event) {
        invalidate(Set.of(StompAccessKeys.team(event.teamId())));
    }

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "WebSocket の既存購読へ、受信資格を失った利用者向けの本文を送らないため（F00 §20.5.5）")
    @TransactionalEventListener(phase = TransactionPhase.BEFORE_COMMIT, fallbackExecution = true)
    public void beforeCommit(MembershipChangedEvent event) {
        if (event.appliedInIssuingTransaction()) {
            // 一括退出の再発行（コミット後に 1 人ずつ届く）は、発行元の MembershipsBulkEndedEvent で失効済み。人数分重ねない
            return;
        }
        bumpBeforeCommit(Set.of(StompAccessKeys.scope(event.scopeType(), event.scopeId())));
    }

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "WebSocket の既存購読へ、受信資格を失った利用者向けの本文を送らないため（F00 §20.5.5）")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void afterCommit(MembershipChangedEvent event) {
        if (event.appliedInIssuingTransaction()) {
            return;
        }
        invalidate(Set.of(StompAccessKeys.scope(event.scopeType(), event.scopeId())));
    }

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "WebSocket の既存購読へ、受信資格を失った利用者向けの本文を送らないため（F00 §20.5.5）")
    @TransactionalEventListener(phase = TransactionPhase.BEFORE_COMMIT, fallbackExecution = true)
    public void beforeCommit(MembershipsBulkEndedEvent event) {
        bumpBeforeCommit(Set.of(StompAccessKeys.scope(event.scopeType(), event.scopeId())));
    }

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "WebSocket の既存購読へ、受信資格を失った利用者向けの本文を送らないため（F00 §20.5.5）")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void afterCommit(MembershipsBulkEndedEvent event) {
        invalidate(Set.of(StompAccessKeys.scope(event.scopeType(), event.scopeId())));
    }

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "WebSocket の既存購読へ、受信資格を失った利用者向けの本文を送らないため（F00 §20.5.5）")
    @TransactionalEventListener(phase = TransactionPhase.BEFORE_COMMIT, fallbackExecution = true)
    public void beforeCommit(StompAccessInvalidatedEvent event) {
        bumpBeforeCommit(event.keys());
    }

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "WebSocket の既存購読へ、受信資格を失った利用者向けの本文を送らないため（F00 §20.5.5）")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void afterCommit(StompAccessInvalidatedEvent event) {
        invalidate(event.keys());
    }

    /**
     * コミット前の世代更新。共有ストアへ書けなければ例外で発行元のトランザクションを巻き戻す
     * （失効を他ノードへ反映できないまま、受信資格を減らす変更だけをコミットしない。fail-closed）。
     */
    private void bumpBeforeCommit(Set<String> keys) {
        try {
            generationStore.bump(keys);
        } catch (RuntimeException failure) {
            ledger.evictAllMemos();
            throw new IllegalStateException("WebSocket 受信資格の世代番号を共有ストアへ書けないため、変更をコミットしない", failure);
        }
    }

    private void invalidate(Set<String> keys) {
        // 自ノードの購読は共有ストアの成否によらず DB で再認可する
        revoker.revokeAsync(keys);
        try {
            generationStore.bump(keys);
        } catch (RuntimeException failure) {
            // コミット後の更新が届かなかった。旧許可を再利用させないよう、このノードのメモを捨て、届くまで再送する
            ledger.evictAllMemos();
            pending.addAll(keys);
            log.error("WebSocket 受信資格の世代番号を上げられない（このノードのメモを全て破棄し、共有ストアへ届くまで再送する）: keys={}",
                    keys, failure);
            return;
        }
        publish(keys);
    }

    /**
     * 共有ストアへ届かなかった失効を再送する（届いたら他ノードへ配り、自ノードを再認可する）。
     *
     * @return 再送できたキーの数（未送が無い・まだ届かないときは 0）
     */
    int retryPending() {
        if (pending.isEmpty()) {
            return 0;
        }
        Set<String> keys = Set.copyOf(pending);
        generationStore.bump(keys);
        pending.removeAll(keys);
        ledger.evictAllMemos();
        revoker.revokeAsync(keys);
        publish(keys);
        log.info("WebSocket 受信資格の世代番号を共有ストアへ再送した: keys={}", keys);
        return keys.size();
    }

    /** 未送の失効キー（観測・試験用）。 */
    Set<String> pendingKeys() {
        return Set.copyOf(pending);
    }

    private void retrySafely() {
        try {
            retryPending();
        } catch (RuntimeException failure) {
            log.warn("WebSocket 受信資格の世代番号の再送に失敗（次の周期で再送する）: {}", failure.getClass().getSimpleName());
        }
    }

    private void publish(Set<String> keys) {
        StompAccessRevocationRelay revocationRelay = relay.getIfAvailable();
        if (revocationRelay != null) {
            revocationRelay.publish(keys);
        }
    }

    @Override
    public void destroy() {
        retryExecutor.shutdownNow();
    }
}
