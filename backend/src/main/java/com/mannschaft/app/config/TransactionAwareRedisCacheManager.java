package com.mannschaft.app.config;

import org.springframework.cache.Cache;
import org.springframework.cache.interceptor.CacheErrorHandler;
import org.springframework.data.redis.cache.RedisCache;
import org.springframework.data.redis.cache.RedisCacheConfiguration;
import org.springframework.data.redis.cache.RedisCacheManager;
import org.springframework.data.redis.cache.RedisCacheWriter;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** transaction-aware 装飾後もキャッシュ設定を安全に参照できる RedisCacheManager。 */
final class TransactionAwareRedisCacheManager extends RedisCacheManager {

    private final CacheErrorHandler errorHandler;
    private final RedisCacheWriter generationWriter;
    private final Map<String, VersionedDetailRedisCache> detailCaches = new ConcurrentHashMap<>();

    TransactionAwareRedisCacheManager(
            RedisCacheWriter cacheWriter,
            RedisCacheConfiguration defaultCacheConfiguration,
            Map<String, RedisCacheConfiguration> initialCacheConfigurations,
            CacheErrorHandler errorHandler,
            RedisCacheWriter generationWriter) {
        super(cacheWriter, defaultCacheConfiguration, true, initialCacheConfigurations);
        this.errorHandler = errorHandler;
        this.generationWriter = generationWriter;
        setTransactionAware(true);
    }

    @Override
    protected RedisCache createRedisCache(String name, RedisCacheConfiguration configuration) {
        if (!VersionedDetailRedisCache.supports(name)) {
            return super.createRedisCache(name, configuration);
        }
        var cache = new VersionedDetailRedisCache(name, getCacheWriter(), configuration, generationWriter);
        detailCaches.put(name, cache);
        return cache;
    }

    Object captureDetailKey(String name, String slug) {
        VersionedDetailRedisCache cache = detailCaches.get(name);
        if (cache == null) {
            return VersionedDetailRedisCache.uncachedKey();
        }
        try {
            return cache.captureKey(slug);
        } catch (RuntimeException ex) {
            errorHandler.handleCacheGetError(ex, cache, slug);
            return VersionedDetailRedisCache.uncachedKey();
        }
    }

    @Override
    protected Cache decorateCache(Cache cache) {
        return super.decorateCache(new FailOpenWriteCache(cache, errorHandler));
    }

    /**
     * Spring Data Redis 3.5.10 の実装は装飾済み Cache を RedisCache へ直接 cast するため、
     * transaction-aware 時に ClassCastException となる。保有設定から同じ結果を構築する。
     */
    @Override
    public Map<String, RedisCacheConfiguration> getCacheConfigurations() {
        Map<String, RedisCacheConfiguration> configurations =
                new LinkedHashMap<>(getInitialCacheConfiguration());
        getCacheNames().forEach(name -> configurations.putIfAbsent(
                name, getDefaultCacheConfiguration()));
        return Map.copyOf(configurations);
    }
}
