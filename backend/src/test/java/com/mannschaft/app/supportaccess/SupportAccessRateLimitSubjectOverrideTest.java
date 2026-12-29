package com.mannschaft.app.supportaccess;

import com.mannschaft.app.supportaccess.context.SupportAccessContext;
import com.mannschaft.app.supportaccess.context.SupportAccessContextHolder;
import com.mannschaft.app.supportaccess.context.SupportAccessRateLimitSubjectOverride;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("サポート閲覧中のレートリミット主体の差し替え")
class SupportAccessRateLimitSubjectOverrideTest {

    private final SupportAccessRateLimitSubjectOverride override = new SupportAccessRateLimitSubjectOverride();

    @AfterEach
    void clear() {
        SupportAccessContextHolder.clear();
    }

    @Test
    @DisplayName("代理中は本人のキーではなく運営者 ID（op:{operatorUserId}）に差し替える（本人の枠を消費しない）")
    void overridesWithOperatorWhileActive() {
        SupportAccessContextHolder.set(new SupportAccessContext(
                UUID.randomUUID(), 7L, 42L, Instant.parse("2030-01-01T00:00:00Z")));

        assertThat(override.overrideKey()).contains("op:7");
    }

    @Test
    @DisplayName("代理中でなければ差し替えない")
    void doesNotOverrideWhenInactive() {
        assertThat(override.overrideKey()).isEmpty();
    }
}
