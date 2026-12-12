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
 * （印 → <b>有効期限</b>ミリ秒のソート済み集合。処理ごとに 1 要素。期限の判定は Lua の中で Valkey の時計 {@code TIME} を使い、
 * ノードの時計のずれに左右されない）。後続の失効処理が来ないキーの期限切れの印は、定期の回収で取り除く。<b>どのキーにも TTL を付けない</b>（{@code volatile-*} の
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

    /** KEYS = 世代キー n 個＋印キー n 個。期限の判定は Valkey の時計（TIME）で行う。 */
    @SuppressWarnings("rawtypes")
    private static final RedisScript<List> CURRENT = new DefaultRedisScript<>("""
            local t = redis.call('TIME')
            local now = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)
            local n = #KEYS / 2
            local result = {}
            for i = 1, n do
              local active = redis.call('ZCOUNT', KEYS[n + i], '(' .. now, '+inf')
              if active > 0 then
                result[i] = '%s' .. active
              else
                result[i] = redis.call('GET', KEYS[i]) or '%s'
              end
            end
            return result
            """.formatted(PENDING_PREFIX, INITIAL), List.class);

    /** KEYS = 世代キー n 個＋印キー n 個、ARGV[1] = 印、ARGV[2] = 印の有効時間（ミリ秒）、ARGV[3..n+2] = 新しい世代。 */
    @SuppressWarnings("rawtypes")
    private static final RedisScript<List> BEGIN = new DefaultRedisScript<>("""
            local t = redis.call('TIME')
            local now = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)
            local n = #KEYS / 2
            for i = 1, n do
              redis.call('SET', KEYS[i], ARGV[i + 2])
              redis.call('ZREMRANGEBYSCORE', KEYS[n + i], '-inf', now)
              redis.call('ZADD', KEYS[n + i], now + tonumber(ARGV[2]), ARGV[1])
            end
            return {}
            """, List.class);

    /** KEYS = 世代キー n 個＋印キー n 個、ARGV[1] = 印、ARGV[2..n+1] = 新しい世代。 */
    @SuppressWarnings("rawtypes")
    private static final RedisScript<List> END = new DefaultRedisScript<>("""
            local t = redis.call('TIME')
            local now = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)
            local n = #KEYS / 2
            for i = 1, n do
              redis.call('SET', KEYS[i], ARGV[i + 1])
              redis.call('ZREM', KEYS[n + i], ARGV[1])
              redis.call('ZREMRANGEBYSCORE', KEYS[n + i], '-inf', now)
            end
            return {}
            """, List.class);

    /** KEYS[1] = 印キー。期限切れの印を取り除き、取り除いた数を返す（Valkey の時計で判定）。 */
    private static final RedisScript<Long> SWEEP = new DefaultRedisScript<>("""
            local t = redis.call('TIME')
            local now = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)
            return redis.call('ZREMRANGEBYSCORE', KEYS[1], '-inf', now)
            """, Long.class);

    private final StringRedisTemplate redisTemplate;

    public ValkeyStompAccessGenerationStore(StringRedisTemplate redisTemplate) {
        this.redisTemplate = redisTemplate;
    }

    @Override
    public List<String> current(List<String> keys) {
        if (keys.isEmpty()) {
            return List.of();
        }
        List<?> values = redisTemplate.execute(CURRENT, genAndPendingKeys(keys));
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
        Object[] args = new Object[list.size() + 2];
        args[0] = token;
        args[1] = Long.toString(PENDING_TTL_MILLIS);
        for (int i = 0; i < list.size(); i++) {
            args[i + 2] = UUID.randomUUID().toString();
        }
        redisTemplate.execute(BEGIN, genAndPendingKeys(list), args);
    }

    @Override
    public void endPending(Collection<String> keys, String token) {
        if (keys.isEmpty()) {
            return;
        }
        List<String> list = List.copyOf(keys);
        Object[] args = new Object[list.size() + 1];
        args[0] = token;
        for (int i = 0; i < list.size(); i++) {
            args[i + 1] = UUID.randomUUID().toString();
        }
        redisTemplate.execute(END, genAndPendingKeys(list), args);
    }

    /**
     * 後続の失効処理が来ないキーに残った期限切れの印を回収する（SCAN で小分けに走査。複数ノードで重なっても安全）。
     *
     * @param scanCount 1 回の SCAN で返させる目安の件数
     * @param maxKeys   1 回の回収で走査する印キーの上限
     * @return 取り除いた印の数
     */
    public long sweepExpiredPending(int scanCount, int maxKeys) {
        long removed = 0;
        int scanned = 0;
        org.springframework.data.redis.core.ScanOptions options = org.springframework.data.redis.core.ScanOptions.scanOptions()
                .match(PENDING_KEY_PREFIX + "*").count(scanCount).build();
        try (org.springframework.data.redis.core.Cursor<String> cursor = redisTemplate.scan(options)) {
            while (cursor.hasNext() && scanned < maxKeys) {
                Long n = redisTemplate.execute(SWEEP, List.of(cursor.next()));
                removed += n == null ? 0 : n;
                scanned++;
            }
        }
        return removed;
    }

    /** 接続できずに失敗した（コマンドが Valkey へ届いていない）ときだけ「実行されなかった」と確定する。 */
    @Override
    public boolean isDefinitelyNotWritten(RuntimeException failure) {
        return failure instanceof org.springframework.data.redis.RedisConnectionFailureException;
    }

    private static List<String> genAndPendingKeys(List<String> keys) {
        List<String> all = new ArrayList<>(keys.size() * 2);
        keys.forEach(key -> all.add(KEY_PREFIX + key));
        keys.forEach(key -> all.add(PENDING_KEY_PREFIX + key));
        return all;
    }
}
