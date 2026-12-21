package com.mannschaft.app.auth.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.mannschaft.app.common.annotation.TransitionalBridge;
import org.junit.jupiter.api.Test;

class SystemUsersTest {
    @Test
    void 固定IDと旧参照の互換性() {
        assertThat(SystemUsers.SYSTEM_USER_ID).isEqualTo(1L);
        assertThat(SystemUsers.WITHDRAWN_SENTINEL_USER_ID).isEqualTo(0L);
        assertThat(com.mannschaft.app.common.SystemUsers.SYSTEM_USER_ID).isSameAs(SystemUsers.SYSTEM_USER_ID);
        assertThat(com.mannschaft.app.common.SystemUsers.WITHDRAWN_SENTINEL_USER_ID)
                .isSameAs(SystemUsers.WITHDRAWN_SENTINEL_USER_ID);
        assertThat(com.mannschaft.app.common.SystemUsers.class.getAnnotation(TransitionalBridge.class).removalLane())
                .isEqualTo("L5");
    }
}
