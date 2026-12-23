package com.mannschaft.app.common.storage.quota;

import com.mannschaft.app.common.storage.quota.entity.StorageSubscriptionEntity;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * CMP-261217-0206 試練（第 1 陣・Service）: 契約の使用量の増減（{@link StorageSubscriptionEntity#applyDelta}）の桁あふれ（S-3）。
 *
 * <p>正の加算が {@code long} をあふれると負になり、従来の「0 を下回れば 0 に丸める」で既存の使用量まで消えていた
 * （Codex 重大③）。正の加算のあふれは例外で止め、正当な減算の下限 0 の丸めとは区別する。</p>
 */
@DisplayName("CMP-261217-0206 StorageSubscriptionEntity.applyDelta の桁あふれと下限 0")
class StorageSubscriptionEntityTest {

    private static StorageSubscriptionEntity subscription(long usedBytes, int fileCount) {
        return StorageSubscriptionEntity.builder()
                .id(1L).scopeType("PERSONAL").scopeId(100L).planId(1L)
                .usedBytes(usedBytes).fileCount(fileCount).build();
    }

    @Test
    @DisplayName("AC-38c ★ 正の加算が long をあふれたら ArithmeticException で止まり、使用量は 0 に丸められず元のまま")
    void AC38c_正の加算があふれたら例外で止まり0に丸めない() {
        StorageSubscriptionEntity sub = subscription(100L, 1);

        assertThatThrownBy(() -> sub.applyDelta(Long.MAX_VALUE, 1)).isInstanceOf(ArithmeticException.class);
        assertThat(sub.getUsedBytes()).isEqualTo(100L);
        assertThat(sub.getFileCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("正当な減算は従来どおり下限 0 に丸める（使用量・件数とも）")
    void 減算は下限0に丸める() {
        StorageSubscriptionEntity sub = subscription(100L, 1);

        sub.applyDelta(-1_000L, -5);

        assertThat(sub.getUsedBytes()).isZero();
        assertThat(sub.getFileCount()).isZero();
    }

    @Test
    @DisplayName("あふれない正の加算はそのまま足す")
    void あふれない加算はそのまま足す() {
        StorageSubscriptionEntity sub = subscription(Long.MAX_VALUE - 10L, 1);

        sub.applyDelta(10L, 1);

        assertThat(sub.getUsedBytes()).isEqualTo(Long.MAX_VALUE);
        assertThat(sub.getFileCount()).isEqualTo(2);
    }
}
