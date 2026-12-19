package com.mannschaft.app.common.authzpatrol;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 巡回の試験データ（チーム・組織・利用者）の ID と slug の払い出し（戦役 CMP-261216-0851 第2段、AC-3）。
 *
 * <p><b>なぜ要るか</b>: 以前は「DB の最大 ID + 1000 + shard×10」で決めていた。先に走った組が後始末で行を消すと最大 ID が戻り、
 * 次の組が<b>同じ ID を再利用</b>する。ID をキーに持つキャッシュ（利用者 locale・権限・機能ゲートなど）が前の組の値を返す温床になり、
 * 実行順で結果が変わる恐れがあった。</p>
 *
 * <p><b>規則</b>: 系列（{@code tenants}・{@code users} など）ごとに「この JVM で払い出した最大値」を持ち、次の払い出しは
 * {@code max(DB の最大 ID, 払い出し済みの最大値)} より先の帯から始める。後始末で行が消えても払い出し済みの帯は戻らないので、
 * 同じ JVM で先に走った組の ID（後始末済みを含む）と重ならない。slug も払い出し済みの集合と照合して重複させない。
 * 別 JVM が同じ DB を同時に使う構成では、DB の最大 ID を払い出しの直前に読むことで既存の行と重ならない（同時の取り合いは主キー重複で
 * 失敗して表に出る。黙って別の行を壊すことはない）。</p>
 */
final class PatrolIds {

    /** この JVM の全組で共有する払い出し（static。後始末で巻き戻らない）。 */
    static final PatrolIds JVM = new PatrolIds();

    /** 帯の間に空ける間隔（既存の行・並行の別 JVM の行との余白）。 */
    static final long GAP = 100L;

    private final Map<String, Long> highWater = new HashMap<>();
    private final Set<String> issuedSlugs = new HashSet<>();
    private long slugSerial;

    /**
     * {@code width} 個連続した ID の帯を払い出し、先頭の ID を返す（帯は {@code [戻り値, 戻り値 + width)}）。
     *
     * @param series  系列名（{@code tenants}・{@code users} など。別系列は独立）
     * @param dbMax   その系列の対象テーブルの現在の最大 ID（空なら 0）
     * @param floor   最低でもこの値より先から払い出す（利用者の既定の帯など）
     * @param width   帯の幅
     */
    synchronized long allocate(String series, long dbMax, long floor, int width) {
        long used = Math.max(highWater.getOrDefault(series, 0L), Math.max(dbMax, floor));
        long base = used + GAP + 1;
        highWater.put(series, base + width - 1);
        return base;
    }

    /** この系列で払い出した最大値（試験用）。 */
    synchronized long highWater(String series) {
        return highWater.getOrDefault(series, 0L);
    }

    /** {@code prefix-<通番(36進)>-<乱数6桁>}。この JVM で払い出し済みの slug とは重ならない。 */
    synchronized String slug(String prefix) {
        while (true) {
            String candidate = prefix + "-" + Long.toString(++slugSerial, 36) + "-" + UUID.randomUUID().toString().substring(0, 6);
            if (issuedSlugs.add(candidate)) {
                return candidate;
            }
        }
    }
}
