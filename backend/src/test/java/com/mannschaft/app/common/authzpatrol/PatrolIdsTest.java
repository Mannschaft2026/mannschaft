package com.mannschaft.app.common.authzpatrol;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 試験データの ID・slug の払い出し（{@link PatrolIds}）の単体試験（第2段 AC-3）。Docker を要しない。
 */
@Tag("authz-patrol")
@DisplayName("巡回の ID・slug の採番（AC-3）")
class PatrolIdsTest {

    @Test
    @DisplayName("後始末で DB の最大 ID が戻っても、先に払い出した帯（後始末済み）を再利用しない")
    void 後始末後も払い出し済みの帯を再利用しない() {
        PatrolIds ids = new PatrolIds();
        long first = ids.allocate("tenants", 0, 0, 10);
        // 先の組の行が後始末で消え、DB の最大 ID が 0 に戻った
        long second = ids.allocate("tenants", 0, 0, 10);
        assertThat(second).as("2 つ目の帯は 1 つ目の帯 [%d, %d) より後", first, first + 10).isGreaterThanOrEqualTo(first + 10);
    }

    @Test
    @DisplayName("対照: DB に既存の行（払い出しより大きい ID）があれば、その先から払い出す。既存の行と重ならない")
    void 既存の行と衝突させても重ならない() {
        PatrolIds ids = new PatrolIds();
        long existingMax = 5_000_000L;
        long base = ids.allocate("tenants", existingMax, 0, 10);
        assertThat(base).as("既存の最大 ID より先").isGreaterThan(existingMax);
        // 払い出し済みの帯より小さい既存の最大（DB が空に戻った）では、払い出し済みの方を避ける
        assertThat(ids.allocate("tenants", 3, 0, 10)).isGreaterThanOrEqualTo(base + 10);
    }

    @Test
    @DisplayName("下限（利用者の既定の帯）より小さい ID は払い出さない。系列は独立している")
    void 下限と系列() {
        PatrolIds ids = new PatrolIds();
        long users = ids.allocate("users", 12, 926_300_000L, 10);
        assertThat(users).isGreaterThan(926_300_000L);
        long tenants = ids.allocate("tenants", 12, 0, 10);
        assertThat(tenants).as("別系列は利用者の払い出しに引きずられない").isLessThan(1_000_000L);
    }

    @Test
    @DisplayName("多数回の払い出しで帯が互いに重ならず、slug も重複しない")
    void 帯とslugが重複しない() {
        PatrolIds ids = new PatrolIds();
        Set<Long> used = new HashSet<>();
        Set<String> slugs = new HashSet<>();
        for (int i = 0; i < 200; i++) {
            long base = ids.allocate("tenants", i % 7 == 0 ? 0 : 50L, 0, 10);
            for (long id = base; id < base + 10; id++) {
                assertThat(used.add(id)).as("ID %d が重複", id).isTrue();
            }
            assertThat(slugs.add(ids.slug("azp0-ta"))).as("slug の重複").isTrue();
        }
    }
}
