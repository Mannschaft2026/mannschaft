package com.mannschaft.app.auth.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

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

    @Test
    void dualSlotBRequiresReversedConfiguredKeysAndAuthorization() {
        byte[] oldKey = new byte[32];
        byte[] newKey = new byte[32];
        newKey[0] = 1;
        var reversed = new UserEmailKeySet(new byte[32], "v2", newKey, "v1", oldKey);
        var oldOrder = new UserEmailKeySet(new byte[32], "v1", oldKey, "v2", newKey);
        var state = new UserEmailRotationState.Snapshot("B", "DUAL", 2, "v2",
                reversed.current("users.email.lookup-key-check:v1"), "v1",
                reversed.next("users.email.lookup-key-check:v1"));
        var authorization = mock(UserEmailDualWriteAuthorization.class);
        when(authorization.allowed()).thenReturn(true);
        assertThatCode(() -> UserEmailRotationState.requireDualAfterSwitch(state, reversed, authorization))
                .doesNotThrowAnyException();
        assertThatThrownBy(() -> UserEmailRotationState.requireDual(state, reversed, authorization))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> UserEmailRotationState.requireDualAfterSwitch(state, oldOrder, authorization))
                .isInstanceOf(IllegalStateException.class);
        when(authorization.allowed()).thenReturn(false);
        assertThatThrownBy(() -> UserEmailRotationState.requireDualAfterSwitch(state, reversed, authorization))
                .isInstanceOf(IllegalStateException.class);
    }
}
