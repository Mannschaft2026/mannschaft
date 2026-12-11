package com.mannschaft.app.websocket.access;

import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 複数ノード（relay 有効）の世代番号。Valkey に置き、全ノードの送出ガードが同じ世代を見る（CMP-261124-0159 PR-WS・§0 #3）。
 *
 * <p>取得は {@code MGET} 1 回、更新は {@code MSET} 1 回。Valkey 不通は例外のまま呼び出し側へ返す
 * （送出ガードは送らない。fail-closed）。キーに有効期限は付けない（キーはチーム・組織・チャンネルの数まで）。
 * 値を失っても新しい乱数値と古いメモが一致することはないため、再判定が 1 回増えるだけで安全側に倒れる。</p>
 */
public class ValkeyStompAccessGenerationStore implements StompAccessGenerationStore {

    /** Valkey のキーの接頭辞。 */
    static final String KEY_PREFIX = "mannschaft:ws:access-gen:";

    private final StringRedisTemplate redisTemplate;

    public ValkeyStompAccessGenerationStore(StringRedisTemplate redisTemplate) {
        this.redisTemplate = redisTemplate;
    }

    @Override
    public List<String> current(List<String> keys) {
        if (keys.isEmpty()) {
            return List.of();
        }
        List<String> values = redisTemplate.opsForValue().multiGet(keys.stream().map(KEY_PREFIX::concat).toList());
        if (values == null || values.size() != keys.size()) {
            throw new IllegalStateException("世代番号を取得できません");
        }
        return values.stream().map(value -> value == null ? INITIAL : value).toList();
    }

    @Override
    public void bump(Collection<String> keys) {
        if (keys.isEmpty()) {
            return;
        }
        Map<String, String> next = new LinkedHashMap<>();
        for (String key : keys) {
            next.put(KEY_PREFIX + key, UUID.randomUUID().toString());
        }
        redisTemplate.opsForValue().multiSet(next);
    }

    @Override
    public void bumpTo(Collection<String> keys, String generation) {
        if (keys.isEmpty()) {
            return;
        }
        Map<String, String> next = new LinkedHashMap<>();
        for (String key : keys) {
            next.put(KEY_PREFIX + key, generation);
        }
        redisTemplate.opsForValue().multiSet(next);
    }
}
