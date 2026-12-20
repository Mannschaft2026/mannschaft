package com.mannschaft.app.auth.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.mannschaft.app.common.EncryptionService;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/** メール専用鍵の初版互換と不完全設定の拒否。 */
class UserEmailKeySetTest {
    @Test
    void currentIsCompatibleAndNextDoesNotReplaceCurrent() {
        byte[] aes = new byte[32];
        byte[] oldKey = new byte[32];
        byte[] nextKey = new byte[32];
        Arrays.fill(oldKey, (byte) 1);
        Arrays.fill(nextKey, (byte) 2);
        UserEmailKeySet keys = new UserEmailKeySet(aes, "v1", oldKey, "v2", nextKey);
        assertThat(keys.current("lookup")).isEqualTo(new EncryptionService(aes, oldKey).hmac("lookup"));
        assertThat(keys.next("lookup")).isEqualTo(new EncryptionService(aes, nextKey).hmac("lookup"));
        assertThat(keys.current("lookup")).isNotEqualTo(keys.next("lookup"));
    }

    @Test
    void incompleteOrAmbiguousKeyConfigurationFails() {
        byte[] key = new byte[32];
        assertThatThrownBy(() -> new UserEmailKeySet(key, "", key, null, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new UserEmailKeySet(key, "v1", key, "v2", null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new UserEmailKeySet(key, "v1", key, "v1", key))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new UserEmailKeySet(key, "v1", key, "v2", key))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new UserEmailKeySet(key, "v1", key, null, null).next("lookup"))
                .isInstanceOf(IllegalStateException.class);
    }
}
