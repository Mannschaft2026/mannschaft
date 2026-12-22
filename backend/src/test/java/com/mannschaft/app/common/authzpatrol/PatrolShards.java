package com.mannschaft.app.common.authzpatrol;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.CRC32;

/**
 * 巡回の対象行を 4 つの shard に重複・欠落なく割る（受け入れ条件 AC-12）。
 *
 * <p>行 {@code method\tpath} の CRC32 を shard 数で割った余りで決める。クラスの列挙順や行の追加・削除に依存せず、
 * 1 行はちょうど 1 つの shard に入る（空き shard が出ても割り方は変わらない）。重み付けはしない
 * （巡回の 1 行は数リクエストで、行どうしの重さの差が小さいため）。</p>
 */
public final class PatrolShards {

    public static final int TOTAL = 4;

    private PatrolShards() {
    }

    public static int shardOf(String method, String path) {
        CRC32 crc = new CRC32();
        crc.update((method + "\t" + path).getBytes(StandardCharsets.UTF_8));
        return (int) (crc.getValue() % TOTAL);
    }

    public static int shardOf(PatrolRow row) {
        return shardOf(row.method(), row.path());
    }

    public static List<PatrolRow> rowsOf(List<PatrolRow> all, int shard) {
        List<PatrolRow> result = new ArrayList<>();
        for (PatrolRow row : all) {
            if (shardOf(row) == shard) {
                result.add(row);
            }
        }
        return result;
    }
}
