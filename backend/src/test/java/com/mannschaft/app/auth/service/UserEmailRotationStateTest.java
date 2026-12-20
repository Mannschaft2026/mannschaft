package com.mannschaft.app.auth.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

class UserEmailRotationStateTest {
    @Test
    void singleStateRequiresMatchingKeyAndNoPendingState() {
        var keys = new UserEmailKeySet(new byte[32], "v1", new byte[32], null, null);
        String check = keys.current("users.email.lookup-key-check:v1");
        var good = new UserEmailRotationState.Snapshot("A", "SINGLE", 0, "v1", check, null, null);
        assertThatCode(() -> UserEmailRotationState.requireSingle(good, keys)).doesNotThrowAnyException();
        assertThat(good.toString()).doesNotContain(check).doesNotContain("v1");
        var dual = new UserEmailRotationState.Snapshot("A", "DUAL", 1, "v1", check, "v2", "x");
        assertThatThrownBy(() -> UserEmailRotationState.requireSingle(dual, keys))
                .isInstanceOf(IllegalStateException.class);
        var wrongKey = new UserEmailRotationState.Snapshot("A", "SINGLE", 0, "v1", "x", null, null);
        assertThatThrownBy(() -> UserEmailRotationState.requireSingle(wrongKey, keys))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void writerCannotReadEpochWithoutTransaction() {
        var keys = new UserEmailKeySet(new byte[32], "v1", new byte[32], null, null);
        var state = new UserEmailRotationState(mock(JdbcTemplate.class), keys,
                mock(jakarta.persistence.EntityManager.class), mock(jakarta.persistence.EntityManagerFactory.class),
                mock(UserEmailDualWriteAuthorization.class));
        assertThatThrownBy(state::lockForSingleWriter).isInstanceOf(IllegalStateException.class);
    }
}
