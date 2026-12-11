package com.mannschaft.app.websocket.access;

import java.util.Collection;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * 単一ノード（relay 無効）の世代番号。ノード内の表に置く（CMP-261124-0159 PR-WS）。
 *
 * <p>キーはチーム・組織・チャンネルの数までしか増えない（購読者の数には比例しない）。</p>
 */
public class LocalStompAccessGenerationStore implements StompAccessGenerationStore {

    private final ConcurrentMap<String, String> generations = new ConcurrentHashMap<>();

    @Override
    public List<String> current(List<String> keys) {
        return keys.stream().map(key -> generations.getOrDefault(key, INITIAL)).toList();
    }

    @Override
    public void bump(Collection<String> keys) {
        for (String key : keys) {
            generations.put(key, UUID.randomUUID().toString());
        }
    }

    @Override
    public void bumpTo(Collection<String> keys, String generation) {
        for (String key : keys) {
            generations.put(key, generation);
        }
    }
}
