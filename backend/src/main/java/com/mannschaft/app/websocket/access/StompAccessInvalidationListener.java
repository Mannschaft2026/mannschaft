package com.mannschaft.app.websocket.access;

import com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode;
import com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy;
import com.mannschaft.app.common.websocket.StompAccessInvalidatedEvent;
import com.mannschaft.app.common.websocket.StompAccessKeys;
import com.mannschaft.app.membership.event.MembershipsBulkEndedEvent;
import com.mannschaft.app.role.event.MembershipChangedEvent;
import com.mannschaft.app.team.event.TeamMembersOnlyTransitionedEvent;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.Set;

/**
 * 受信資格が変わる変更を受けて、失効キーの世代を上げ、既存購読を再認可する（CMP-261124-0159 PR-WS・F00 §20.5.5・§0 #3）。
 *
 * <p>契機は (1) チームの公開範囲の変更（{@link TeamMembersOnlyTransitionedEvent}。外した人が 0 人でも発行される）、
 * (2) 在籍の終了とロール変更（{@link MembershipChangedEvent}・{@link MembershipsBulkEndedEvent}）、
 * (3) 関連 ACL の変更（{@link StompAccessInvalidatedEvent}。チャンネルメンバー行の削除など）。</p>
 *
 * <p>世代は<b>コミット前と AFTER_COMMIT の 2 回</b>上げる。コミット前の世代で旧状態を読んで作ったメモは、コミット後の
 * 世代で必ず失効する。AFTER_COMMIT では自ノードの既存購読を再認可し（非同期）、relay 有効時は他ノードへ配る。
 * トランザクションの外で発行されたイベント（一括退出の再発行）もそのまま処理する。</p>
 *
 * <p>世代を上げられない（Valkey 不通）ときは発行元の処理を止めず、このノードのメモを全部捨てて ERROR を残す。
 * Valkey 不通の間は全ノードの送出ガードが世代を読めず送らない（fail-closed）。</p>
 */
@Slf4j
@Component
public class StompAccessInvalidationListener {


    private final StompAccessGenerationStore generationStore;
    private final StompSubscriptionLedger ledger;
    private final StompAccessRevoker revoker;
    private final ObjectProvider<StompAccessRevocationRelay> relay;

    public StompAccessInvalidationListener(StompAccessGenerationStore generationStore, StompSubscriptionLedger ledger,
                                           StompAccessRevoker revoker, ObjectProvider<StompAccessRevocationRelay> relay) {
        this.generationStore = generationStore;
        this.ledger = ledger;
        this.revoker = revoker;
        this.relay = relay;
    }

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "WebSocket の既存購読へ、受信資格を失った利用者向けの本文を送らないため（F00 §20.5.5）")
    @TransactionalEventListener(phase = TransactionPhase.BEFORE_COMMIT, fallbackExecution = true)
    public void beforeCommit(TeamMembersOnlyTransitionedEvent event) {
        bump(Set.of(StompAccessKeys.team(event.teamId())));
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
        bump(Set.of(StompAccessKeys.scope(event.scopeType(), event.scopeId())));
    }

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "WebSocket の既存購読へ、受信資格を失った利用者向けの本文を送らないため（F00 §20.5.5）")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void afterCommit(MembershipChangedEvent event) {
        invalidate(Set.of(StompAccessKeys.scope(event.scopeType(), event.scopeId())));
    }

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "WebSocket の既存購読へ、受信資格を失った利用者向けの本文を送らないため（F00 §20.5.5）")
    @TransactionalEventListener(phase = TransactionPhase.BEFORE_COMMIT, fallbackExecution = true)
    public void beforeCommit(MembershipsBulkEndedEvent event) {
        bump(Set.of(StompAccessKeys.scope(event.scopeType(), event.scopeId())));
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
        bump(event.keys());
    }

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "WebSocket の既存購読へ、受信資格を失った利用者向けの本文を送らないため（F00 §20.5.5）")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void afterCommit(StompAccessInvalidatedEvent event) {
        invalidate(event.keys());
    }

    private void invalidate(Set<String> keys) {
        bump(keys);
        revoker.revokeAsync(keys);
        StompAccessRevocationRelay revocationRelay = relay.getIfAvailable();
        if (revocationRelay != null) {
            revocationRelay.publish(keys);
        }
    }

    private void bump(Set<String> keys) {
        try {
            generationStore.bump(keys);
        } catch (RuntimeException failure) {
            ledger.evictAllMemos();
            log.error("WebSocket 受信資格の世代番号を上げられない（このノードのメモを全て破棄。Valkey 不通の間は送出ガードが送らない）: keys={}",
                    keys, failure);
        }
    }
}
