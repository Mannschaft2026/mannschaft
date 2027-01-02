package com.mannschaft.app.common.timezone;

import com.mannschaft.app.auth.api.UserTimezoneCacheApi;
import com.mannschaft.app.common.annotation.TransitionalBridge;
import org.springframework.stereotype.Service;

import java.util.Collection;
import java.util.Map;

/** 利用者のタイムゾーンキャッシュへの既存呼び出しを維持する。 */
@Service
@TransitionalBridge(reason = "既存の利用者タイムゾーンキャッシュの呼び出し元との互換性を維持するため", removalLane = "L5")
public class UserTimezoneCache {

    private final UserTimezoneCacheApi cache;

    public UserTimezoneCache(UserTimezoneCacheApi cache) {
        this.cache = cache;
    }

    public String getTimezone(Long userId) {
        return cache.getTimezone(userId);
    }

    public Map<Long, String> getTimezones(Collection<Long> userIds) {
        return cache.getTimezones(userIds);
    }

    public void evict(Long userId) {
        cache.evict(userId);
    }

    public int size() {
        return cache.size();
    }
}
