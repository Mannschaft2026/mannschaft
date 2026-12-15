package com.mannschaft.app.config;

import org.springframework.data.redis.cache.RedisCache;
import org.springframework.data.redis.cache.RedisCacheConfiguration;
import org.springframework.data.redis.cache.RedisCacheWriter;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.UUID;

/**
 * 詳細を読み始めた時点の世代にだけ結果を書き込む Redis キャッシュ。
 * 無効化と競合した読取りが完了しても、後続の読取りには旧世代の値が見えない。
 */
final class VersionedDetailRedisCache extends RedisCache {

    private static final String GENERATION_PREFIX = "mannschaft:cache-generation:";
    private static final Duration GENERATION_TTL = Duration.ofMinutes(10);
    private static final ReadKey UNCACHED = new ReadKey(null);

    private final RedisCacheWriter generationWriter;

    VersionedDetailRedisCache(String name, RedisCacheWriter writer, RedisCacheConfiguration configuration,
                              RedisCacheWriter generationWriter) {
        super(name, writer, configuration);
        this.generationWriter = generationWriter;
    }

    static boolean supports(String name) {
        return "team-detail".equals(name) || "org-detail".equals(name);
    }

    static Object uncachedKey() {
        return UNCACHED;
    }

    Object captureKey(Object slug) {
        String region = generation(regionKey());
        String entry = generation(entryKey(slug));
        return new ReadKey("v1:" + region + ":" + entry + ":" + slug);
    }

    @Override
    public ValueWrapper get(Object key) {
        return key == UNCACHED ? null : super.get(key);
    }

    @Override
    public void put(Object key, Object value) {
        if (key != UNCACHED) {
            super.put(key, value);
        }
    }

    @Override
    protected String createCacheKey(Object key) {
        // @Cacheable は miss と put に同一の ReadKey を渡す。直接 get(slug) した場合は現在世代を参照する。
        ReadKey captured = key instanceof ReadKey readKey ? readKey : (ReadKey) captureKey(key);
        return super.createCacheKey(captured.value());
    }

    @Override
    public void evict(Object slug) {
        generationWriter.remove(getName(), entryKey(slug));
    }

    @Override
    public void clear() {
        generationWriter.remove(getName(), regionKey());
    }

    private String generation(byte[] key) {
        byte[] current = generationWriter.get(getName(), key);
        if (current != null) {
            return new String(current, StandardCharsets.UTF_8);
        }
        // 未作成・期限切れ・無効化のいずれでも新規の乱数を使い、旧キーを再び参照しない。
        String fresh = UUID.randomUUID().toString();
        byte[] prior = generationWriter.putIfAbsent(
                getName(), key, fresh.getBytes(StandardCharsets.UTF_8), GENERATION_TTL);
        return prior == null ? fresh : new String(prior, StandardCharsets.UTF_8);
    }

    private byte[] regionKey() {
        return (GENERATION_PREFIX + "region:" + getName()).getBytes(StandardCharsets.UTF_8);
    }

    private byte[] entryKey(Object slug) {
        return (GENERATION_PREFIX + "entry:" + getName() + ":" + slug).getBytes(StandardCharsets.UTF_8);
    }

    private record ReadKey(String value) {
    }
}
