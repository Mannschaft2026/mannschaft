package com.mannschaft.app.common.authzpatrol;

import java.util.Map;
import java.util.TreeMap;

/**
 * 巡回の所要をフェーズ別に数える（戦役 CMP-261216-0851 第2段・短縮隊。AC-23 の計測）。報告の {@code timing} 行に出す。
 *
 * <p>巡回は 1 スレッドで直列に走るので、実行中の 1 組を {@link #current} に置いて各所から足す（並行実行はしない）。
 * 値はフェーズ名 → [回数, 合計ナノ秒]。数えるだけで、判定には使わない。</p>
 */
final class PatrolTimings {

    private static volatile PatrolTimings current = new PatrolTimings();

    private final Map<String, long[]> phases = new TreeMap<>();

    /** 実行中の組の計測（無ければ捨て用）。 */
    static PatrolTimings current() {
        return current;
    }

    /** 新しい組の計測を始め、それを返す。 */
    static PatrolTimings start() {
        PatrolTimings t = new PatrolTimings();
        current = t;
        return t;
    }

    synchronized void add(String phase, long nanos) {
        long[] a = phases.computeIfAbsent(phase, k -> new long[2]);
        a[0]++;
        a[1] += nanos;
    }

    /** {@code body} の所要を {@code phase} に足す。 */
    <T> T time(String phase, java.util.function.Supplier<T> body) {
        long t0 = System.nanoTime();
        try {
            return body.get();
        } finally {
            add(phase, System.nanoTime() - t0);
        }
    }

    /** フェーズ名 → [回数, 合計ミリ秒]。 */
    synchronized Map<String, long[]> snapshotMillis() {
        Map<String, long[]> out = new TreeMap<>();
        phases.forEach((k, a) -> out.put(k, new long[] {a[0], a[1] / 1_000_000L}));
        return out;
    }
}
