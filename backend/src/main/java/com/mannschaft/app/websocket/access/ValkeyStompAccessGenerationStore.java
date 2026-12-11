package com.mannschaft.app.websocket.access;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 複数ノード（relay 有効）の世代番号。Valkey に置き、全ノードの送出ガードが同じ世代を見る（CMP-261124-0159 PR-WS・§0 #3）。
 *
 * <p>世代は {@code mannschaft:ws:access-gen:{key}}（文字列）、失効処理中の印は {@code mannschaft:ws:access-pending:{key}}
 * （印 → <b>有効期限</b>ミリ秒のソート済み集合。処理ごとに 1 要素）。<b>どのキーにも TTL を付けない</b>（{@code volatile-*} の
 * 退避方針で印だけが消えて旧世代に戻ることを避ける。期限は要素の score で持ち、読むときと Lua の中で期限切れの要素だけを
 * 数えない・掃除する）。印を足すときは世代も上げるので、印が失われても旧世代の許可メモには一致しない。Valkey は
 * {@code noeviction} を前提とする（websocket_external_broker_valkey.md §2.8）。読み取りは Lua 1 回（世代と、有効時間内の印の数を同時に読む）、
 * 印の追加と「世代の更新＋自分の印の取り外し」もそれぞれ Lua 1 回で原子的に行う。Valkey 不通は例外のまま呼び出し側へ返す
 * （送出ガードは送らない。fail-closed）。世代に有効期限は付けない（キーはチーム・組織・チャンネル・試合の数まで）。
 * 値を失っても新しい乱数値と古いメモが一致することはないため、再判定が 1 回増えるだけで安全側に倒れる。</p>
 */
public class ValkeyStompAccessGenerationStore implements StompAccessGenerationStore {

    /** 世代のキーの接頭辞。 */
    static final String KEY_PREFIX = "mannschaft:ws:access-gen:";

    /** 失効処理中の印のキーの接頭辞。 */
    static final String PENDING_KEY_PREFIX = "mannschaft:ws:access-pending:";

    /** KEYS = 世代キー n 個＋印キー n 個、ARGV[1] = 現在時刻（これより後に期限が来る印だけを数える）。 */
    @SuppressWarnings("rawtypes")
    private static final RedisScript<List> CURRENT = new DefaultRedisScript<>("""
            local n = #KEYS / 2
            local result = {}
            for i = 1, n do
              local active = redis.call('ZCOUNT', KEYS[n + i], '(' .. ARGV[1], '+inf')
              if active > 0 then
                result[i] = '%s' .. active
              else
                result[i] = redis.call('GET', KEYS[i]) or '%s'
              end
            end
            return result
            """.formatted(PENDING_PREFIX, INITIAL), List.class);

    /** KEYS = 世代キー n 個＋印キー n 個、ARGV[1] = 印、ARGV[2] = 現在時刻、ARGV[3] = 印の有効期限、ARGV[4..n+3] = 新しい世代。 */
    @SuppressWarnings("rawtypes")
    private static final RedisScript<List> BEGIN = new DefaultRedisScript<>("""
            local n = #KEYS / 2
            for i = 1, n do
              redis.call('SET', KEYS[i], ARGV[i + 3])
              redis.call('ZREMRANGEBYSCORE', KEYS[n + i], '-inf', ARGV[2])
              redis.call('ZADD', KEYS[n + i], ARGV[3], ARGV[1])
            end
            return {}
            """, List.class);

    /** KEYS = 世代キー n 個＋印キー n 個、ARGV[1] = 印、ARGV[2..n+1] = 新しい世代、ARGV[n+2] = 現在時刻（期限切れの印を掃除する）。 */
    @SuppressWarnings("rawtypes")
    private static final RedisScript<List> END = new DefaultRedisScript<>("""
            local n = #KEYS / 2
            for i = 1, n do
              redis.call('SET', KEYS[i], ARGV[i + 1])
              redis.call('ZREM', KEYS[n + i], ARGV[1])
              redis.call('ZREMRANGEBYSCORE', KEYS[n + i], '-inf', ARGV[n + 2])
            end
            return {}
            """, List.class);

    private final StringRedisTemplate redisTemplate;

    public ValkeyStompAccessGenerationStore(StringRedisTemplate redisTemplate) {
        this.redisTemplate = redisTemplate;
    }

    @Override
    public List<String> current(List<String> keys) {
        if (keys.isEmpty()) {
            return List.of();
        }
        List<?> values = redisTemplate.execute(CURRENT, genAndPendingKeys(keys), Long.toString(System.currentTimeMillis()));
        if (values == null || values.size() != keys.size()) {
            throw new IllegalStateException("世代番号を取得できません");
        }
        List<String> result = new ArrayList<>(values.size());
        for (Object value : values) {
            result.add(value == null ? INITIAL : value.toString());
        }
        return result;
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
    public void beginPending(Collection<String> keys, String token) {
        if (keys.isEmpty()) {
            return;
        }
        List<String> list = List.copyOf(keys);
        long now = System.currentTimeMillis();
        Object[] args = new Object[list.size() + 3];
        args[0] = token;
        args[1] = Long.toString(now);
        args[2] = Long.toString(now + PENDING_TTL_MILLIS);
        for (int i = 0; i < list.size(); i++) {
            args[i + 3] = UUID.randomUUID().toString();
        }
        redisTemplate.execute(BEGIN, genAndPendingKeys(list), args);
    }

    @Override
    public void endPending(Collection<String> keys, String token) {
        if (keys.isEmpty()) {
            return;
        }
        List<String> list = List.copyOf(keys);
        Object[] args = new Object[list.size() + 2];
        args[0] = token;
        for (int i = 0; i < list.size(); i++) {
            args[i + 1] = UUID.randomUUID().toString();
        }
        args[list.size() + 1] = Long.toString(System.currentTimeMillis());
        redisTemplate.execute(END, genAndPendingKeys(list), args);
    }

    private static List<String> genAndPendingKeys(List<String> keys) {
        List<String> all = new ArrayList<>(keys.size() * 2);
        keys.forEach(key -> all.add(KEY_PREFIX + key));
        keys.forEach(key -> all.add(PENDING_KEY_PREFIX + key));
        return all;
    }
}
