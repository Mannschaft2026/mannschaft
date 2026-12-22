package com.mannschaft.app.websocket.access;

import com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode;
import com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy;
import com.mannschaft.app.common.websocket.StompDestinationAuthorizer;
import org.springframework.context.event.EventListener;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageChannel;
import org.springframework.messaging.simp.SimpMessageHeaderAccessor;
import org.springframework.messaging.simp.SimpMessageType;
import org.springframework.messaging.support.ChannelInterceptor;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.messaging.SessionDisconnectEvent;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * チームに帰属しうる宛先の購読の台帳と、送出判定のメモ（CMP-261124-0159 PR-WS・F00 §20.5.5）。
 *
 * <p>inbound の<b>最後段</b>に置き、それより前の購読認可をすべて通った SUBSCRIBE を「セッション × 購読 ID × 宛先」で記録する
 * （購読した利用者・宛先の判定器・失効キーを持つ）。UNSUBSCRIBE と切断で消す。送出ガードは、台帳に無い購読への
 * 配送を送らない（再認可で解除した購読・記録前の購読）。</p>
 *
 * <p>メモは「セッション × 宛先」ごとに、判定結果・判定前に読んだ失効キーの世代・有効期限（60 秒）を持つ。</p>
 */
@Component
public class StompSubscriptionLedger implements ChannelInterceptor {

    /** CONNECT 時に {@code WebSocketAuthChannelInterceptor} が格納する session 属性キー。 */
    private static final String SESSION_USER_ID = "userId";

    private final List<StompDestinationAuthorizer> authorizers;
    private final ConcurrentMap<String, SessionState> sessions = new ConcurrentHashMap<>();

    public StompSubscriptionLedger(List<StompDestinationAuthorizer> authorizers) {
        this.authorizers = List.copyOf(authorizers);
    }

    /**
     * 成立した購読 1 件。
     *
     * @param sessionId      セッション ID
     * @param subscriptionId 購読 ID
     * @param destination    宛先
     * @param userId         購読した利用者（未ログインは {@code null}）
     * @param authorizer     宛先の判定器
     * @param keys           失効キー（整列済み）
     */
    public record Binding(String sessionId, String subscriptionId, String destination, Long userId,
                          StompDestinationAuthorizer authorizer, List<String> keys) {
    }

    /**
     * 送出判定のメモ。
     *
     * @param allowed        受信してよいか
     * @param generations    判定の前に読んだ失効キーの世代（{@link Binding#keys()} と同じ順）
     * @param expiresAtNanos 有効期限（{@link System#nanoTime()} 基準）
     */
    public record Memo(boolean allowed, List<String> generations, long expiresAtNanos) {
    }

    private static final class SessionState {
        private final ConcurrentMap<String, Binding> bindings = new ConcurrentHashMap<>();
        private final ConcurrentMap<String, Memo> memos = new ConcurrentHashMap<>();
        /** 外した直後の購読（終了通知だけを届けるため。{@link #REVOKED_RETENTION_NANOS} で忘れる）。 */
        private final ConcurrentMap<String, Revoked> revoked = new ConcurrentHashMap<>();
    }

    private record Revoked(Binding binding, long expiresAtNanos) {
    }

    /** 外した購読を、終了通知（タブを閉じる合図）のために覚えておく時間。 */
    static final long REVOKED_RETENTION_NANOS = java.util.concurrent.TimeUnit.SECONDS.toNanos(30);

    /** 宛先を受け持つ判定器（無ければ空。チームに帰属しない宛先）。 */
    public Optional<StompDestinationAuthorizer> authorizerFor(String destination) {
        if (destination == null) {
            return Optional.empty();
        }
        for (StompDestinationAuthorizer authorizer : authorizers) {
            if (authorizer.handles(destination)) {
                return Optional.of(authorizer);
            }
        }
        return Optional.empty();
    }

    @Override
    public Message<?> preSend(Message<?> message, MessageChannel channel) {
        SimpMessageHeaderAccessor accessor = SimpMessageHeaderAccessor.wrap(message);
        SimpMessageType type = accessor.getMessageType();
        String sessionId = accessor.getSessionId();
        String subscriptionId = accessor.getSubscriptionId();
        if (type == SimpMessageType.SUBSCRIBE) {
            String destination = accessor.getDestination();
            Optional<StompDestinationAuthorizer> authorizer = authorizerFor(destination);
            if (authorizer.isPresent() && sessionId != null && subscriptionId != null) {
                // 前段の購読認可を通った購読だけがここへ来る。失効キーを引けなければ例外で購読を不成立にする（fail-closed）
                List<String> keys = authorizer.get().invalidationKeys(destination).stream().sorted().toList();
                Binding binding = new Binding(sessionId, subscriptionId, destination,
                        userIdOf(accessor.getSessionAttributes()), authorizer.get(), keys);
                sessions.computeIfAbsent(sessionId, id -> new SessionState()).bindings.put(subscriptionId, binding);
            }
        } else if (type == SimpMessageType.UNSUBSCRIBE && sessionId != null && subscriptionId != null) {
            SessionState state = sessions.get(sessionId);
            if (state != null) {
                state.bindings.remove(subscriptionId);
                state.revoked.remove(subscriptionId);
            }
        }
        return message;
    }

    /** 配送先（セッション × 購読 ID）に記録された、同じ宛先の購読。 */
    public Optional<Binding> binding(String sessionId, String subscriptionId, String destination) {
        if (sessionId == null || subscriptionId == null || destination == null) {
            return Optional.empty();
        }
        SessionState state = sessions.get(sessionId);
        Binding binding = state == null ? null : state.bindings.get(subscriptionId);
        return binding != null && binding.destination().equals(destination) ? Optional.of(binding) : Optional.empty();
    }

    /** セッション × 宛先のメモ。 */
    public Optional<Memo> memo(String sessionId, String destination) {
        SessionState state = sessions.get(sessionId);
        return state == null ? Optional.empty() : Optional.ofNullable(state.memos.get(destination));
    }

    /** メモを置く（セッションが既に無ければ置かない）。 */
    public void putMemo(String sessionId, String destination, Memo memo) {
        SessionState state = sessions.get(sessionId);
        if (state != null) {
            state.memos.put(destination, memo);
        }
    }

    /** セッション × 宛先のメモを捨てる。 */
    public void evictMemo(String sessionId, String destination) {
        SessionState state = sessions.get(sessionId);
        if (state != null) {
            state.memos.remove(destination);
        }
    }

    /** 全メモを捨てる（世代番号を上げられなかったときの、このノードでの安全側の後始末）。 */
    public void evictAllMemos() {
        sessions.values().forEach(state -> state.memos.clear());
    }

    /** 失効キーのいずれかに依存する購読。 */
    public List<Binding> bindingsFor(Set<String> keys) {
        List<Binding> result = new ArrayList<>();
        for (SessionState state : sessions.values()) {
            for (Binding binding : state.bindings.values()) {
                if (binding.keys().stream().anyMatch(keys::contains)) {
                    result.add(binding);
                }
            }
        }
        return result;
    }

    /**
     * 購読を台帳から外し、そのセッション × 宛先のメモを捨てる。
     *
     * @return 外したなら {@code true}（既に無ければ {@code false}）
     */
    public boolean remove(Binding binding) {
        SessionState state = sessions.get(binding.sessionId());
        if (state == null) {
            return false;
        }
        state.memos.remove(binding.destination());
        boolean removed = state.bindings.remove(binding.subscriptionId(), binding);
        if (removed) {
            long now = System.nanoTime();
            state.revoked.values().removeIf(r -> now - r.expiresAtNanos() >= 0);
            state.revoked.put(binding.subscriptionId(), new Revoked(binding, now + REVOKED_RETENTION_NANOS));
        }
        return removed;
    }

    /**
     * 外した直後の購読（終了通知を届けてよいかの判定にだけ使う。本文の配送には使わない）。
     */
    public Optional<Binding> revokedBinding(String sessionId, String subscriptionId, String destination) {
        if (sessionId == null || subscriptionId == null || destination == null) {
            return Optional.empty();
        }
        SessionState state = sessions.get(sessionId);
        Revoked revoked = state == null ? null : state.revoked.get(subscriptionId);
        if (revoked == null || System.nanoTime() - revoked.expiresAtNanos() >= 0
                || !revoked.binding().destination().equals(destination)) {
            return Optional.empty();
        }
        return Optional.of(revoked.binding());
    }

    /**
     * 購読の失効キーを置き換える（宛先の帰属が変わったとき。台帳の購読が同じものであるときだけ）。
     */
    public void replaceKeys(Binding binding, List<String> keys) {
        SessionState state = sessions.get(binding.sessionId());
        if (state != null) {
            state.bindings.replace(binding.subscriptionId(), binding, new Binding(binding.sessionId(),
                    binding.subscriptionId(), binding.destination(), binding.userId(), binding.authorizer(), keys));
        }
    }

    /** 記録している購読の数（試験・観測用）。 */
    public int bindingCount() {
        return sessions.values().stream().mapToInt(state -> state.bindings.size()).sum();
    }

    /** 切断（明示・異常の両方）でセッションの購読とメモを捨てる。 */
    @EventListener
    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "切断済みセッションの購読台帳と送出判定のメモを破棄し、資格情報をメモリに残さないため")
    public void disconnected(SessionDisconnectEvent event) {
        if (event.getSessionId() != null) {
            sessions.remove(event.getSessionId());
        }
    }

    private static Long userIdOf(Map<String, Object> sessionAttributes) {
        if (sessionAttributes == null) {
            return null;
        }
        Object value = sessionAttributes.get(SESSION_USER_ID);
        return value instanceof Long longValue ? longValue : null;
    }
}
