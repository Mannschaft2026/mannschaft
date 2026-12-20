package com.mannschaft.app.auth.service;

import com.mannschaft.app.common.EncryptionService;
import java.util.Objects;
import java.util.Arrays;

/** メール照合専用の current / next 鍵。共有 EncryptionService の状態は変更しない。 */
final class UserEmailKeySet {
    private final String currentId;
    private final EncryptionService current;
    private final String nextId;
    private final EncryptionService next;

    UserEmailKeySet(byte[] encryptionKey, String currentId, byte[] currentKey,
            String nextId, byte[] nextKey) {
        if (currentId == null || currentId.isBlank() || currentKey == null) {
            throw new IllegalArgumentException("メール照合 current 鍵の設定が不完全です");
        }
        boolean hasNextId = nextId != null && !nextId.isBlank();
        if (hasNextId != (nextKey != null)) {
            throw new IllegalArgumentException("メール照合 next 鍵の設定が不完全です");
        }
        if (hasNextId && (Objects.equals(currentId, nextId) || Arrays.equals(currentKey, nextKey))) {
            throw new IllegalArgumentException("メール照合鍵の版または素材が重複しています");
        }
        this.currentId = currentId;
        this.current = new EncryptionService(encryptionKey, currentKey);
        this.nextId = hasNextId ? nextId : null;
        this.next = hasNextId ? new EncryptionService(encryptionKey, nextKey) : null;
    }

    String currentId() {
        return currentId;
    }

    String nextId() {
        return nextId;
    }

    String current(String input) {
        return current.hmac(input);
    }

    String next(String input) {
        if (next == null) throw new IllegalStateException("メール照合 next 鍵がありません");
        return next.hmac(input);
    }
}
