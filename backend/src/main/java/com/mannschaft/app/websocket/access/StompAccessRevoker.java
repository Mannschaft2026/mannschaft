package com.mannschaft.app.websocket.access;

import com.mannschaft.app.common.websocket.StompDestinationAuthorizer;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.messaging.simp.SimpMessageHeaderAccessor;
import org.springframework.messaging.simp.SimpMessageType;
import org.springframework.messaging.simp.broker.SimpleBrokerMessageHandler;
import org.springframework.messaging.support.MessageBuilder;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 既存購読の再認可と解除（CMP-261124-0159 PR-WS・F00 §20.5.5）。
 *
 * <p>失効キーに依存する<b>このノードの全購読</b>（外した人に限らず、匿名・部外者・他チームを含む）を台帳から列挙し、
 * 宛先ごとに一括で再認可して、受信してよくなくなった購読をブローカーの購読表から外す。再認可は呼び出し元の
 * トランザクション・要求スレッドを止めないよう専用の 1 本のスレッドで行う。再認可が遅れても、送出ガードが失効キーの
 * 世代で送出を止めるため、その間も本文は届かない。</p>
 *
 * <p>解除は購読単位（同じ利用者の別の許可済み宛先は受信を続ける。AC-0159-100）。接続ごと切る ERROR フレームは送らない。</p>
 */
@Slf4j
@Component
public class StompAccessRevoker implements DisposableBean {

    private final StompSubscriptionLedger ledger;
    private final ObjectProvider<SimpleBrokerMessageHandler> broker;
    private final ObjectProvider<StompRevocationDelayHook> delayHook;
    /**
     * 再認可の専用スレッド。待ち行列は有界（実行中 1 件＋待ち 2 件まで）。予約は失効キーの集合
     * {@link #queuedKeys} にまとめて重複を除くため、待ち行列に積むのは「まとめて処理する」1 件だけで足りる。
     * 万一満杯なら呼び出し元のスレッドで処理する（失効を捨てない）。
     */
    private final ThreadPoolExecutor executor = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(2), runnable -> {
                Thread thread = new Thread(runnable, "stomp-access-revoker");
                thread.setDaemon(true);
                return thread;
            }, new ThreadPoolExecutor.CallerRunsPolicy());
    /** 再認可を待つ失効キー（重複を除いてまとめる。キーはチーム・組織・チャンネル・試合の数までしか増えない）。 */
    private final Set<String> queuedKeys = ConcurrentHashMap.newKeySet();
    /** まとめて処理する 1 件が予約済み（または実行中）か。 */
    private final AtomicBoolean drainScheduled = new AtomicBoolean();

    public StompAccessRevoker(StompSubscriptionLedger ledger, ObjectProvider<SimpleBrokerMessageHandler> broker,
                              ObjectProvider<StompRevocationDelayHook> delayHook) {
        this.ledger = ledger;
        this.broker = broker;
        this.delayHook = delayHook;
    }

    /** 失効キーに依存する購読の再認可を予約する（呼び出し元を待たせない）。 */
    public void revokeAsync(Set<String> keys) {
        if (keys.isEmpty()) {
            return;
        }
        queuedKeys.addAll(keys);
        scheduleDrain();
    }

    private void scheduleDrain() {
        if (drainScheduled.compareAndSet(false, true)) {
            executor.execute(this::drain);
        }
    }

    /** 待っている失効キーをまとめて再認可する（処理中に届いたキーは次の周回でまとめる）。 */
    private void drain() {
        try {
            while (!queuedKeys.isEmpty()) {
                Set<String> batch = Set.copyOf(queuedKeys);
                queuedKeys.removeAll(batch);
                try {
                    revokeNow(batch);
                } catch (RuntimeException failure) {
                    // 再認可に失敗しても送出ガードが世代で止めている（メモは捨て済み）。沈黙させず記録する
                    log.error("WebSocket 既存購読の再認可に失敗: keys={}", batch, failure);
                }
            }
        } finally {
            drainScheduled.set(false);
            if (!queuedKeys.isEmpty()) {
                scheduleDrain();
            }
        }
    }

    /** 再認可を待つ失効キーの数（観測・試験用）。 */
    int queuedKeyCount() {
        return queuedKeys.size();
    }

    /**
     * 失効キーに依存する購読を再認可し、受信してよくなくなった購読を外す（呼び出しスレッドで行う）。
     *
     * @param keys 失効キー
     * @return 外した購読の数
     */
    public int revokeNow(Set<String> keys) {
        StompRevocationDelayHook hook = delayHook.getIfAvailable();
        if (hook != null && !hook.beforeRevocation(keys)) {
            return 0;
        }
        List<StompSubscriptionLedger.Binding> affected = ledger.bindingsFor(keys);
        // 宛先ごとにまとめ、利用者の一括判定を 1 回だけ呼ぶ（購読者ごとに問い合わせない）
        Map<Target, List<StompSubscriptionLedger.Binding>> byTarget = new LinkedHashMap<>();
        for (StompSubscriptionLedger.Binding binding : affected) {
            ledger.evictMemo(binding.sessionId(), binding.destination());
            byTarget.computeIfAbsent(new Target(binding.authorizer(), binding.destination()), t -> new ArrayList<>())
                    .add(binding);
        }
        int revoked = 0;
        for (Map.Entry<Target, List<StompSubscriptionLedger.Binding>> entry : byTarget.entrySet()) {
            Target target = entry.getKey();
            Set<Long> permitted;
            try {
                permitted = target.authorizer().filterPermitted(target.destination(),
                        entry.getValue().stream().map(StompSubscriptionLedger.Binding::userId).toList());
            } catch (RuntimeException failure) {
                // 判定できなかった（一時的な DB 障害など）。不許可は確定していないので購読は外さない。
                // メモは捨ててあるため、送出ガードが次のフレームで再判定し、判定できない間は送らない（漏らさない）
                log.warn("WebSocket 再認可の判定に失敗（購読は外さず送出時に再判定）: destination={}", target.destination(), failure);
                continue;
            }
            List<String> refreshedKeys = refreshKeys(target);
            for (StompSubscriptionLedger.Binding binding : entry.getValue()) {
                if (!containsUser(permitted, binding.userId())) {
                    if (revokeBinding(binding)) {
                        revoked++;
                    }
                } else if (refreshedKeys != null && !refreshedKeys.equals(binding.keys())) {
                    // 宛先の帰属が変わった（試合の対戦相手の変更など）。以後の失効を新しい帰属で受けられるようにする
                    ledger.replaceKeys(binding, refreshedKeys);
                }
            }
        }
        return revoked;
    }

    /**
     * 購読 1 件を台帳とブローカーの購読表から外す。
     *
     * @return 外したなら {@code true}（既に外れていれば {@code false}）
     */
    public boolean revokeBinding(StompSubscriptionLedger.Binding binding) {
        if (!ledger.remove(binding)) {
            return false;
        }
        SimpleBrokerMessageHandler handler = broker.getIfAvailable();
        if (handler == null) {
            // 台帳から外したので送出ガードが以後の配送を落とす。ブローカーの購読表は切断で消える
            return true;
        }
        // 宛先を載せない（relay の捕捉は宛先で判定するため、他ノードへ中継されない）
        SimpMessageHeaderAccessor accessor = SimpMessageHeaderAccessor.create(SimpMessageType.UNSUBSCRIBE);
        accessor.setSessionId(binding.sessionId());
        accessor.setSubscriptionId(binding.subscriptionId());
        accessor.setLeaveMutable(true);
        handler.handleMessage(MessageBuilder.createMessage(new byte[0], accessor.getMessageHeaders()));
        log.debug("WebSocket 購読を解除: destination={}", binding.destination());
        return true;
    }

    /** 宛先の失効キーを引き直す（宛先ごとに 1 回。引けなければ null で据え置く）。 */
    private List<String> refreshKeys(Target target) {
        try {
            return target.authorizer().invalidationKeys(target.destination()).stream().sorted().toList();
        } catch (RuntimeException failure) {
            log.warn("WebSocket 失効キーの引き直しに失敗（据え置く）: destination={}", target.destination());
            return null;
        }
    }

    /** 未ログイン（null）を含みうる判定結果に利用者が含まれるか（不変集合の contains(null) は例外のため分ける）。 */
    private static boolean containsUser(Set<Long> permitted, Long userId) {
        return userId == null ? permitted.stream().anyMatch(java.util.Objects::isNull) : permitted.contains(userId);
    }

    @Override
    public void destroy() {
        executor.shutdownNow();
    }

    private record Target(StompDestinationAuthorizer authorizer, String destination) {
    }
}
