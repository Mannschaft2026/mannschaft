package com.mannschaft.app.websocket.access;

import com.mannschaft.app.common.websocket.StompDestinationAuthorizer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.messaging.Message;
import org.springframework.messaging.simp.SimpMessageHeaderAccessor;
import org.springframework.messaging.simp.SimpMessageType;
import org.springframework.messaging.simp.broker.SimpleBrokerMessageHandler;
import org.springframework.messaging.support.MessageBuilder;

import java.time.Duration;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 送出ガード {@link TeamContentOutboundGuardInterceptor} の単体試験（CMP-261124-0159 PR-WS・AC-0159-95・AC-0159-96）。
 *
 * <p>判定器・世代番号は数えるだけの偽物にして、メモ命中時の問い合わせ回数（DB に当たる判定の回数・世代の読み出し回数）、
 * 世代不一致時の再判定の回数、世代を読めないときの fail-closed、台帳に無い購読の遮断を確かめる。</p>
 */
@DisplayName("PR-WS 送出ガード（メモ・世代番号・fail-closed）")
class TeamContentOutboundGuardInterceptorTest {

    private static final String DEST = "/topic/channels/10";
    private static final String OTHER_DEST = "/topic/channels/20";

    private final CountingAuthorizer authorizer = new CountingAuthorizer();
    private final CountingStore store = new CountingStore();
    private final AtomicLong clock = new AtomicLong(1_000_000_000L);
    private StompSubscriptionLedger ledger;
    private TeamContentOutboundGuardInterceptor guard;

    @BeforeEach
    void setUp() {
        ledger = new StompSubscriptionLedger(List.of(authorizer));
        ObjectProvider<SimpleBrokerMessageHandler> noBroker =
                new StaticListableBeanFactory().getBeanProvider(SimpleBrokerMessageHandler.class);
        ObjectProvider<StompRevocationDelayHook> noHook =
                new StaticListableBeanFactory().getBeanProvider(StompRevocationDelayHook.class);
        StompAccessRevoker revoker = new StompAccessRevoker(ledger, noBroker, noHook);
        guard = new TeamContentOutboundGuardInterceptor(ledger, store, revoker,
                new StaticListableBeanFactory().getBeanProvider(io.micrometer.core.instrument.MeterRegistry.class),
                clock::get, Duration.ofSeconds(60));
    }

    @Test
    @DisplayName("V-0159-96-1: メモ命中時はフレーム 1,000 回で判定（DB）0 回・世代の照合は 1 フレーム 1 回")
    void メモ命中時は判定を引かない() {
        authorizer.allowed.add(1L);
        subscribe("s1", "sub-1", DEST, 1L);

        int delivered = 0;
        for (int i = 0; i < 1000; i++) {
            if (guard.preSend(frame("s1", "sub-1", DEST), null) != null) {
                delivered++;
            }
        }

        assertThat(delivered).isEqualTo(1000);
        assertThat(authorizer.permitsCalls.get()).as("最初の 1 回だけ判定し、以後はメモ").isEqualTo(1);
        assertThat(store.currentCalls.get()).as("世代の照合は 1 フレーム 1 回以内").isEqualTo(1000);
    }

    @Test
    @DisplayName("V-0159-96-2: 世代不一致時の再判定は 1 セッション × 宛先あたり 1 回")
    void 世代不一致の再判定は購読ごとに1回() {
        authorizer.allowed.addAll(Set.of(1L, 2L));
        subscribe("s1", "sub-1", DEST, 1L);
        subscribe("s2", "sub-2", DEST, 2L);
        guard.preSend(frame("s1", "sub-1", DEST), null);
        guard.preSend(frame("s2", "sub-2", DEST), null);
        assertThat(authorizer.permitsCalls.get()).isEqualTo(2);

        store.bump(Set.of("TEAM:1"));
        for (int i = 0; i < 100; i++) {
            guard.preSend(frame("s1", "sub-1", DEST), null);
            guard.preSend(frame("s2", "sub-2", DEST), null);
        }

        assertThat(authorizer.permitsCalls.get()).as("世代が変わった後は各セッション × 宛先で 1 回だけ再判定").isEqualTo(4);
    }

    @Test
    @DisplayName("V-0159-95-3: 世代を読めない（Valkey 不通）ときは送らない（fail-closed）")
    void 世代を読めなければ送らない() {
        authorizer.allowed.add(1L);
        subscribe("s1", "sub-1", DEST, 1L);
        assertThat(guard.preSend(frame("s1", "sub-1", DEST), null)).isNotNull();

        store.unavailable = true;

        assertThat(guard.preSend(frame("s1", "sub-1", DEST), null)).isNull();
    }

    @Test
    @DisplayName("V-0159-37-5: 受信資格を失った購読者には、世代が上がった直後のフレームから送らず、その購読を外す。資格のある購読者には送る")
    void 資格を失った購読者には送らない() {
        authorizer.allowed.addAll(Set.of(1L, 2L));
        subscribe("s1", "sub-1", DEST, 1L);
        subscribe("s2", "sub-2", DEST, 2L);
        guard.preSend(frame("s1", "sub-1", DEST), null);
        guard.preSend(frame("s2", "sub-2", DEST), null);

        authorizer.allowed.remove(2L);
        store.bump(Set.of("TEAM:1"));

        assertThat(guard.preSend(frame("s2", "sub-2", DEST), null)).isNull();
        assertThat(guard.preSend(frame("s1", "sub-1", DEST), null)).isNotNull();
        assertThat(ledger.binding("s2", "sub-2", DEST)).as("外した購読は台帳から消える").isEmpty();
        assertThat(guard.preSend(frame("s2", "sub-2", DEST), null)).as("外した後の配送も落とす").isNull();
    }

    @Test
    @DisplayName("V-0159-37-6: 台帳に無い購読（記録前・解除済み・購読 ID の取り違え）への配送は落とす")
    void 台帳に無い購読には送らない() {
        authorizer.allowed.add(1L);
        subscribe("s1", "sub-1", DEST, 1L);

        assertThat(guard.preSend(frame("s1", "sub-x", DEST), null)).isNull();
        assertThat(guard.preSend(frame("s1", "sub-1", OTHER_DEST), null)).isNull();
        assertThat(authorizer.permitsCalls.get()).isZero();
    }

    @Test
    @DisplayName("V-0159-37-7: メモの有効期限（60 秒）を過ぎたら再判定する")
    void 有効期限で再判定する() {
        authorizer.allowed.add(1L);
        subscribe("s1", "sub-1", DEST, 1L);
        guard.preSend(frame("s1", "sub-1", DEST), null);
        clock.addAndGet(Duration.ofSeconds(59).toNanos());
        guard.preSend(frame("s1", "sub-1", DEST), null);
        assertThat(authorizer.permitsCalls.get()).isEqualTo(1);

        clock.addAndGet(Duration.ofSeconds(2).toNanos());
        guard.preSend(frame("s1", "sub-1", DEST), null);

        assertThat(authorizer.permitsCalls.get()).isEqualTo(2);
    }

    @Test
    @DisplayName("V-0159-37-9: 受信資格を失った・外した直後の購読へは、本人宛ての終了通知だけを届け、本文と他人宛ての通知は落とす")
    void 終了通知だけは本人へ届く() {
        authorizer.allowed.addAll(Set.of(1L, 2L, 3L));
        subscribe("s2", "sub-2", DEST, 2L);
        subscribe("s3", "sub-3", DEST, 3L);
        guard.preSend(frame("s2", "sub-2", DEST), null);
        guard.preSend(frame("s3", "sub-3", DEST), null);
        authorizer.allowed.removeAll(Set.of(2L, 3L));
        store.bump(Set.of("TEAM:1"));

        // 資格を失った最初のフレームが終了通知なら、本人には届く（購読はこの時点で外れる）
        assertThat(guard.preSend(frame("s2", "sub-2", DEST, "NOTICE:2"), null)).isNotNull();
        assertThat(ledger.binding("s2", "sub-2", DEST)).isEmpty();
        // 外した直後の購読にも、本人宛ての終了通知だけは届く
        assertThat(guard.preSend(frame("s2", "sub-2", DEST, "NOTICE:2"), null)).isNotNull();
        assertThat(guard.preSend(frame("s2", "sub-2", DEST), null)).as("本文は届かない").isNull();
        assertThat(guard.preSend(frame("s3", "sub-3", DEST, "NOTICE:2"), null)).as("他人宛ての通知は届かない").isNull();
        assertThat(guard.preSend(frame("s3", "sub-3", DEST), null)).isNull();
    }

    @Test
    @DisplayName("V-0159-95-5: 世代を読めなかったノードはメモを全て捨て、復旧直後は旧許可を使わず DB で再判定する")
    void 不通の後は再判定する() {
        authorizer.allowed.add(1L);
        subscribe("s1", "sub-1", DEST, 1L);
        subscribe("s1", "sub-o", OTHER_DEST, 1L);
        guard.preSend(frame("s1", "sub-1", DEST), null);
        guard.preSend(frame("s1", "sub-o", OTHER_DEST), null);
        assertThat(authorizer.permitsCalls.get()).isEqualTo(2);

        store.unavailable = true;
        assertThat(guard.preSend(frame("s1", "sub-1", DEST), null)).isNull();
        store.unavailable = false;
        // 不通を観測していない宛先のメモも捨てている（世代は変わっていなくても再判定する）
        guard.preSend(frame("s1", "sub-o", OTHER_DEST), null);

        assertThat(authorizer.permitsCalls.get()).isEqualTo(3);
    }

    @Test
    @DisplayName("V-0159-37-11: 失効処理中のキーに依存する購読へは、許可メモがあっても送らず購読も外さない。確定後は再判定する")
    void 失効処理中は送らない() {
        authorizer.allowed.add(1L);
        subscribe("s1", "sub-1", DEST, 1L);
        assertThat(guard.preSend(frame("s1", "sub-1", DEST), null)).isNotNull();

        String token = "t-1";
        store.beginPending(Set.of("TEAM:1"), token);

        assertThat(guard.preSend(frame("s1", "sub-1", DEST), null)).as("失効処理中は送らない").isNull();
        assertThat(ledger.binding("s1", "sub-1", DEST)).as("不許可は確定していないので外さない").isPresent();
        store.endPending(Set.of("TEAM:1"), token);
        assertThat(guard.preSend(frame("s1", "sub-1", DEST), null)).as("確定後は再判定して送る").isNotNull();
        assertThat(authorizer.permitsCalls.get()).isEqualTo(2);
    }

    @Test
    @DisplayName("V-0159-37-12: 判定が一時的に失敗したフレームは送らないが購読は外さず、次のフレームで再判定する")
    void 判定失敗では購読を外さない() {
        authorizer.allowed.add(1L);
        subscribe("s1", "sub-1", DEST, 1L);
        authorizer.failing = true;

        assertThat(guard.preSend(frame("s1", "sub-1", DEST), null)).isNull();
        assertThat(ledger.binding("s1", "sub-1", DEST)).isPresent();

        authorizer.failing = false;
        assertThat(guard.preSend(frame("s1", "sub-1", DEST), null)).isNotNull();
    }

    @Test
    @DisplayName("V-0159-100-5: 送出時の再判定でも現在の帰属から失効キーを引き直し、新しい帰属の失効で再判定する")
    void 送出時に失効キーを引き直す() {
        authorizer.allowed.add(1L);
        subscribe("s1", "sub-1", DEST, 1L);
        guard.preSend(frame("s1", "sub-1", DEST), null);
        // 帰属が変わった（試合の対戦相手の変更など）。旧帰属のキーの失効で再判定が走る
        authorizer.extraKey = "TEAM:9";
        store.bump(Set.of("TEAM:1"));
        guard.preSend(frame("s1", "sub-1", DEST), null);
        assertThat(ledger.binding("s1", "sub-1", DEST).orElseThrow().keys()).contains("TEAM:9");
        int before = authorizer.permitsCalls.get();

        store.bump(Set.of("TEAM:9"));
        guard.preSend(frame("s1", "sub-1", DEST), null);

        assertThat(authorizer.permitsCalls.get()).as("新しい帰属のキーの失効で再判定する").isEqualTo(before + 1);
    }

    @Test
    @DisplayName("V-0159-37-15: 帰属が変わった購読を再判定で拒否したら、元の購読をブローカーと台帳から外す（失効キーを置き換えない）")
    void 帰属変更と拒否が重なっても外す() {
        authorizer.allowed.add(1L);
        subscribe("s1", "sub-1", DEST, 1L);
        guard.preSend(frame("s1", "sub-1", DEST), null);
        authorizer.extraKey = "TEAM:9";
        authorizer.allowed.remove(1L);
        store.bump(Set.of("TEAM:1"));

        assertThat(guard.preSend(frame("s1", "sub-1", DEST), null)).isNull();

        assertThat(ledger.binding("s1", "sub-1", DEST)).as("拒否した購読は外れる").isEmpty();
        assertThat(guard.preSend(frame("s1", "sub-1", DEST), null)).isNull();
    }

    @Test
    @DisplayName("チームに帰属しない宛先（本人宛て通知など）は判定しない")
    void 対象外の宛先は素通し() {
        Message<?> message = frame("s1", "sub-1", "/user/queue/notifications-user1");
        assertThat(guard.preSend(message, null)).isSameAs(message);
        assertThat(store.currentCalls.get()).isZero();
    }

    private void subscribe(String sessionId, String subscriptionId, String destination, Long userId) {
        SimpMessageHeaderAccessor accessor = SimpMessageHeaderAccessor.create(SimpMessageType.SUBSCRIBE);
        accessor.setSessionId(sessionId);
        accessor.setSubscriptionId(subscriptionId);
        accessor.setDestination(destination);
        Map<String, Object> attributes = new HashMap<>();
        if (userId != null) {
            attributes.put("userId", userId);
        }
        accessor.setSessionAttributes(attributes);
        ledger.preSend(MessageBuilder.createMessage(new byte[0], accessor.getMessageHeaders()), null);
    }

    private static Message<?> frame(String sessionId, String subscriptionId, String destination) {
        return frame(sessionId, subscriptionId, destination, "body");
    }

    private static Message<?> frame(String sessionId, String subscriptionId, String destination, String body) {
        SimpMessageHeaderAccessor accessor = SimpMessageHeaderAccessor.create(SimpMessageType.MESSAGE);
        accessor.setSessionId(sessionId);
        accessor.setSubscriptionId(subscriptionId);
        accessor.setDestination(destination);
        return MessageBuilder.createMessage(body.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                accessor.getMessageHeaders());
    }

    /** 宛先 /topic/channels/{n} を受け持ち、許可した利用者だけを通す数える判定器。 */
    static final class CountingAuthorizer implements StompDestinationAuthorizer {
        final Set<Long> allowed = ConcurrentHashMap.newKeySet();
        final AtomicInteger permitsCalls = new AtomicInteger();
        final AtomicInteger filterCalls = new AtomicInteger();

        @Override
        public boolean handles(String destination) {
            return destination != null && destination.matches("^/topic/channels/\\d+$");
        }

        /** 帰属の変更を模す追加の失効キー（null なら無し）。 */
        volatile String extraKey;

        @Override
        public Set<String> invalidationKeys(String destination) {
            Set<String> keys = new java.util.HashSet<>(
                    Set.of("TEAM:1", "CHANNEL:" + destination.substring(destination.lastIndexOf('/') + 1)));
            if (extraKey != null) {
                keys.add(extraKey);
            }
            return keys;
        }

        /** 本文 "NOTICE:{userId}" だけを、その利用者への終了通知として通す。 */
        @Override
        public boolean permitsTerminalNotice(Long userId, String destination, byte[] payload) {
            return userId != null && ("NOTICE:" + userId).equals(new String(payload, java.nio.charset.StandardCharsets.UTF_8));
        }

        /** 判定の一時的な失敗（DB 障害）を模す。 */
        volatile boolean failing;

        @Override
        public boolean permits(Long userId, String destination) {
            permitsCalls.incrementAndGet();
            if (failing) {
                throw new IllegalStateException("DB 一時障害");
            }
            return userId != null && allowed.contains(userId);
        }

        @Override
        public Set<Long> filterPermitted(String destination, Collection<Long> userIds) {
            filterCalls.incrementAndGet();
            if (failing) {
                throw new IllegalStateException("DB 一時障害");
            }
            Set<Long> permitted = new java.util.HashSet<>();
            for (Long userId : userIds) {
                if (userId != null && allowed.contains(userId)) {
                    permitted.add(userId);
                }
            }
            return permitted;
        }
    }

    /** 読み出し回数を数え、不通も模せる世代番号。 */
    static final class CountingStore implements StompAccessGenerationStore {
        final LocalStompAccessGenerationStore delegate = new LocalStompAccessGenerationStore();
        final AtomicInteger currentCalls = new AtomicInteger();
        volatile boolean unavailable;

        @Override
        public List<String> current(List<String> keys) {
            currentCalls.incrementAndGet();
            if (unavailable) {
                throw new IllegalStateException("Valkey 不通");
            }
            return delegate.current(keys);
        }

        final AtomicInteger bumpCalls = new AtomicInteger();

        @Override
        public void bump(Collection<String> keys) {
            bumpCalls.incrementAndGet();
            if (unavailable) {
                throw new IllegalStateException("Valkey 不通");
            }
            delegate.bump(keys);
        }

        /** 不通（コマンドが届いていない）は「実行されなかった」と確定する。タイムアウトは結果不明。 */
        @Override
        public boolean isDefinitelyNotWritten(RuntimeException failure) {
            return "Valkey 不通".equals(failure.getMessage());
        }

        /** 書き込みは届いたのに結果が分からない（タイムアウト）ことを模す。 */
        volatile boolean timeoutAfterWrite;

        @Override
        public void beginPending(Collection<String> keys, String token) {
            if (unavailable) {
                throw new IllegalStateException("Valkey 不通");
            }
            delegate.beginPending(keys, token);
            if (timeoutAfterWrite) {
                throw new IllegalStateException("Valkey 応答タイムアウト（書き込みは届いている）");
            }
        }

        @Override
        public void endPending(Collection<String> keys, String token) {
            if (unavailable) {
                throw new IllegalStateException("Valkey 不通");
            }
            delegate.endPending(keys, token);
        }
    }
}
