package com.mannschaft.app.auth.api;

import com.mannschaft.app.auth.cache.UserTimezoneCache;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.Map;

/** 利用者のタイムゾーン参照および更新後のキャッシュ無効化の公開窓口。 */
@Component
public final class UserTimezoneCacheApi {

    private final UserTimezoneCache cache;

    public UserTimezoneCacheApi(UserTimezoneCache cache) {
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
