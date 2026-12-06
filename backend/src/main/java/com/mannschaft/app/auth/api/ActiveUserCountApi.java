package com.mannschaft.app.auth.api;

import com.mannschaft.app.auth.service.ActiveUserCountService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/** ランディングページ向けの有効ユーザー数公開窓口。 */
@Component
@RequiredArgsConstructor
public final class ActiveUserCountApi {

    private final ActiveUserCountService activeUserCountService;

    public long countActiveUsers() {
        return activeUserCountService.countActiveUsers();
    }
}
