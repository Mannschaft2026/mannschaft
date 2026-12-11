package com.mannschaft.app.websocket.access;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.LongSupplier;

/**
 * 単一ノード（relay 無効）の世代番号。ノード内の表に置く（CMP-261124-0159 PR-WS）。
 *
 * <p>キーはチーム・組織・チャンネル・試合の数までしか増えない（購読者の数には比例しない）。失効処理中の印は処理ごとに
 * 作成時刻つきで持ち、{@link #PENDING_TTL_MILLIS} を過ぎた印は数えない（読むときに取り除く）。</p>
 */
public class LocalStompAccessGenerationStore implements StompAccessGenerationStore {

    private final Map<String, String> generations = new HashMap<>();
    private final Map<String, Map<String, Long>> pending = new HashMap<>();
    private final LongSupplier clockMillis;

    public LocalStompAccessGenerationStore() {
        this(System::currentTimeMillis);
    }

    LocalStompAccessGenerationStore(LongSupplier clockMillis) {
        this.clockMillis = clockMillis;
    }

    @Override
    public synchronized List<String> current(List<String> keys) {
        long now = clockMillis.getAsLong();
        List<String> result = new ArrayList<>(keys.size());
        for (String key : keys) {
            int active = activePending(key, now);
            result.add(active > 0 ? PENDING_PREFIX + active : generations.getOrDefault(key, INITIAL));
        }
        return result;
    }

    @Override
    public synchronized void bump(Collection<String> keys) {
        for (String key : keys) {
            generations.put(key, UUID.randomUUID().toString());
        }
    }

    @Override
    public synchronized void beginPending(Collection<String> keys, String token) {
        long now = clockMillis.getAsLong();
        for (String key : keys) {
            // 印が失われても旧世代のメモに一致しないよう、世代も上げる
            generations.put(key, UUID.randomUUID().toString());
            pending.computeIfAbsent(key, k -> new HashMap<>()).put(token, now);
        }
    }

    @Override
    public synchronized void endPending(Collection<String> keys, String token) {
        for (String key : keys) {
            // 世代を先に上げてから自分の印だけを外す（同じ同期区間の中で原子的）
            generations.put(key, UUID.randomUUID().toString());
            Map<String, Long> tokens = pending.get(key);
            if (tokens != null) {
                tokens.remove(token);
                if (tokens.isEmpty()) {
                    pending.remove(key);
                }
            }
        }
    }

    private int activePending(String key, long now) {
        Map<String, Long> tokens = pending.get(key);
        if (tokens == null) {
            return 0;
        }
        tokens.values().removeIf(createdAt -> now - createdAt >= PENDING_TTL_MILLIS);
        if (tokens.isEmpty()) {
            pending.remove(key);
            return 0;
        }
        return tokens.size();
    }
}
