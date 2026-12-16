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
import org.springframework.context.event.EventListener;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Duration;
import java.util.Map;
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
 * <p>発行元のトランザクションの中でイベントを受けたら、<b>コミット直前</b>にキーを「失効処理中」にし（{@link
 * StompAccessGenerationStore#beginPending}。処理ごとの印）、<b>コミットかロールバックが確定した後</b>に自分の印だけを外して世代を上げる
 * （同じキーへの処理が重なっても、未確定の処理の印が残る間は失効処理中のまま）。失効処理中の
 * キーに依存する購読へは、送出ガードが許可メモを使わず送らない（コミット前の DB を読んだ旧資格のメモで、コミット後の
 * 世代更新までの間に本文を届けない）。コミット後は自ノードの既存購読を再認可し（非同期）、relay 有効時は他ノードへ配る。
 * トランザクションの外で発行されたイベントはその場で失効させる。一括退出をコミット後に 1 人ずつ再発行する {@code MembershipChangedEvent}（{@code appliedInIssuingTransaction}）は、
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

    private final java.util.function.LongSupplier clockMillis;
    private final StompAccessGenerationStore generationStore;
    private final StompSubscriptionLedger ledger;
    private final StompAccessRevoker revoker;
    private final ObjectProvider<StompAccessRevocationRelay> relay;
    /** 再送を待つ処理の上限（超えたら古いものから諦める。印を足すときに世代も上げているので、諦めても旧許可には戻らない）。 */
    static final int MAX_RETRY_ENTRIES = 10_000;

    /** 世代更新が共有ストア（Valkey）に届かなかった失効キー（トランザクションの外の失効）。届くまで再送する。 */
    private final Set<String> pending = ConcurrentHashMap.newKeySet();
    /** 確定後に自分の印を外せなかった処理（印 → 再送の内容）。届くまで再送する（それまでキーは失効処理中のまま）。 */
    private final Map<String, Retry> pendingTokens = new ConcurrentHashMap<>();

    /**
     * 再送の内容。
     *
     * @param keys           失効キー
     * @param committed      コミット済みの処理か（復旧時の再認可・他ノードへの配信はコミット済みに限る）
     * @param deadlineMillis これを過ぎたら印は期限切れで数えられない。ロールバック分の再送はここで打ち切る
     */
    record Retry(Set<String> keys, boolean committed, long deadlineMillis) {
    }
    private final ScheduledExecutorService retryExecutor = Executors.newSingleThreadScheduledExecutor(runnable -> {
        Thread thread = new Thread(runnable, "stomp-access-invalidation-retry");
        thread.setDaemon(true);
        return thread;
    });

    @org.springframework.beans.factory.annotation.Autowired
    public StompAccessInvalidationListener(StompAccessGenerationStore generationStore, StompSubscriptionLedger ledger,
                                           StompAccessRevoker revoker, ObjectProvider<StompAccessRevocationRelay> relay) {
        this(generationStore, ledger, revoker, relay, System::currentTimeMillis);
    }

    StompAccessInvalidationListener(StompAccessGenerationStore generationStore, StompSubscriptionLedger ledger,
                                    StompAccessRevoker revoker, ObjectProvider<StompAccessRevocationRelay> relay,
                                    java.util.function.LongSupplier clockMillis) {
        this.clockMillis = clockMillis;
        this.generationStore = generationStore;
        this.ledger = ledger;
        this.revoker = revoker;
        this.relay = relay;
        retryExecutor.scheduleWithFixedDelay(this::retrySafely, RETRY_INTERVAL.toMillis(), RETRY_INTERVAL.toMillis(),
                TimeUnit.MILLISECONDS);
    }

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "WebSocket の既存購読へ、受信資格を失った利用者向けの本文を送らないため（F00 §20.5.5）")
    @EventListener
    public void on(TeamMembersOnlyTransitionedEvent event) {
        handle(Set.of(StompAccessKeys.team(event.teamId())));
    }

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "WebSocket の既存購読へ、受信資格を失った利用者向けの本文を送らないため（F00 §20.5.5）")
    @EventListener
    public void on(MembershipChangedEvent event) {
        if (event.appliedInIssuingTransaction()) {
            // 一括退出の再発行（コミット後に 1 人ずつ届く）は、発行元の MembershipsBulkEndedEvent で失効済み。人数分重ねない
            return;
        }
        handle(Set.of(StompAccessKeys.scope(event.scopeType(), event.scopeId())));
    }

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "WebSocket の既存購読へ、受信資格を失った利用者向けの本文を送らないため（F00 §20.5.5）")
    @EventListener
    public void on(MembershipsBulkEndedEvent event) {
        handle(Set.of(StompAccessKeys.scope(event.scopeType(), event.scopeId())));
    }

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "WebSocket の既存購読へ、受信資格を失った利用者向けの本文を送らないため（F00 §20.5.5）")
    @EventListener
    public void on(StompAccessInvalidatedEvent event) {
        handle(event.keys());
    }

    /** 発行元のトランザクションに合わせて失効させる（トランザクションの外ならその場で失効させる）。 */
    void handle(Set<String> keys) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            invalidate(keys);
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            /**
             * 自分の印。書き込みの<b>前</b>に作って保持する。書き込みが失敗・結果不明（タイムアウト）でも、確定後に同じ印で
             * 後始末（取り外し・再送）する（書けていたかもしれない印を残さない）。コミット直前に至らず巻き戻ったら null。
             */
            private String token;

            @Override
            public void beforeCommit(boolean readOnly) {
                token = java.util.UUID.randomUUID().toString();
                try {
                    StompAccessInvalidationListener.this.beforeCommit(keys, token);
                } catch (PendingNotWrittenException notWritten) {
                    // 印は書かれていないと確定。後始末も再送も要らない
                    token = null;
                    throw notWritten;
                }
            }

            @Override
            public void afterCompletion(int status) {
                if (token != null) {
                    StompAccessInvalidationListener.this.afterCompletion(keys, token, status == STATUS_COMMITTED);
                }
            }
        });
    }

    /**
     * コミット直前: キーを「失効処理中」にする。共有ストアへ書けなければ例外で発行元のトランザクションを巻き戻す
     * （失効を他ノードへ反映できないまま、受信資格を減らす変更だけをコミットしない。fail-closed）。
     */
    void beforeCommit(Set<String> keys, String token) {
        try {
            generationStore.beginPending(keys, token);
        } catch (RuntimeException failure) {
            ledger.evictAllMemos();
            if (generationStore.isDefinitelyNotWritten(failure)) {
                throw new PendingNotWrittenException(failure);
            }
            // 結果が分からない（書けていたかもしれない）。巻き戻した後に同じ印で後始末する
            throw new IllegalStateException("WebSocket 受信資格の世代番号を共有ストアへ書けないため、変更をコミットしない", failure);
        }
    }

    /**
     * コミット・ロールバックの確定後: 自分の印だけを外し、世代を上げる（他の処理の印が残っていれば失効処理中のまま）。
     * コミットなら既存購読を再認可し他ノードへ配る。共有ストアへ書けなければ、自分の印は残ったまま（送出ガードは送らない）で、
     * 届くまで再送する（印の有効時間を過ぎれば、印は数えられなくなる）。
     */
    void afterCompletion(Set<String> keys, String token, boolean committed) {
        if (committed) {
            // 自ノードの購読は共有ストアの成否によらず DB で再認可する
            revoker.revokeAsync(keys);
        }
        try {
            generationStore.endPending(keys, token);
        } catch (RuntimeException failure) {
            ledger.evictAllMemos();
            enqueueRetry(token, new Retry(Set.copyOf(keys), committed,
                    clockMillis.getAsLong() + StompAccessGenerationStore.PENDING_TTL_MILLIS));
            log.error("WebSocket 受信資格の失効処理中の印を外せない（このノードのメモを全て破棄し、届くまで再送する）: keys={}",
                    keys, failure);
            return;
        }
        if (committed) {
            publish(keys);
        }
    }

    private void invalidate(Set<String> keys) {
        // 自ノードの購読は共有ストアの成否によらず DB で再認可する
        revoker.revokeAsync(keys);
        try {
            generationStore.bump(keys);
        } catch (RuntimeException failure) {
            // 更新が届かなかった。旧許可を再利用させないよう、このノードのメモを捨て、届くまで再送する
            ledger.evictAllMemos();
            if (pending.size() < MAX_RETRY_ENTRIES) {
                pending.addAll(keys);
            }
            log.error("WebSocket 受信資格の世代番号を上げられない（このノードのメモを全て破棄し、共有ストアへ届くまで再送する）: keys={}",
                    keys, failure);
            return;
        }
        publish(keys);
    }

    /**
     * 共有ストアへ届かなかった失効を再送する（印の取り外し・世代更新。届いたら他ノードへ配り、自ノードを再認可する）。
     *
     * @return 再送できたキーの数（未送が無い・まだ届かないときは 0）
     */
    int retryPending() {
        int sent = 0;
        long now = clockMillis.getAsLong();
        for (Map.Entry<String, Retry> entry : Map.copyOf(pendingTokens).entrySet()) {
            Retry retry = entry.getValue();
            if (!retry.committed() && now >= retry.deadlineMillis()) {
                // ロールバック分の印は期限切れで数えられない。再送を打ち切る（定期の回収で消える）
                pendingTokens.remove(entry.getKey());
                continue;
            }
            generationStore.endPending(retry.keys(), entry.getKey());
            pendingTokens.remove(entry.getKey());
            ledger.evictAllMemos();
            if (retry.committed()) {
                afterResend(retry.keys());
            }
            sent += retry.keys().size();
        }
        if (!pending.isEmpty()) {
            Set<String> keys = Set.copyOf(pending);
            generationStore.bump(keys);
            pending.removeAll(keys);
            afterResend(keys);
            sent += keys.size();
        }
        return sent;
    }

    private void afterResend(Set<String> keys) {
        ledger.evictAllMemos();
        revoker.revokeAsync(keys);
        publish(keys);
        log.info("WebSocket 受信資格の世代番号を共有ストアへ再送した: keys={}", keys);
    }

    /** 未送の失効キー（観測・試験用）。 */
    Set<String> pendingKeys() {
        Set<String> keys = new java.util.HashSet<>(pending);
        pendingTokens.values().forEach(retry -> keys.addAll(retry.keys()));
        return Set.copyOf(keys);
    }

    /** 再送を待つ処理の数（観測・試験用）。 */
    int retryEntryCount() {
        return pendingTokens.size() + (pending.isEmpty() ? 0 : 1);
    }

    private void enqueueRetry(String token, Retry retry) {
        if (pendingTokens.size() >= MAX_RETRY_ENTRIES) {
            // 上限。諦めても、印を足すときに世代を上げているので旧許可には戻らない（印は期限で数えられなくなる）
            log.error("WebSocket 失効の再送待ちが上限に達したため、この処理の再送を諦める: keys={}", retry.keys());
            return;
        }
        pendingTokens.put(token, retry);
    }

    /** 印の書き込みが実行されなかったと確定している失敗（後始末・再送の対象にしない）。 */
    static final class PendingNotWrittenException extends IllegalStateException {
        PendingNotWrittenException(RuntimeException cause) {
            super("WebSocket 受信資格の世代番号を共有ストアへ書けないため、変更をコミットしない（書き込みは実行されていない）", cause);
        }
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
