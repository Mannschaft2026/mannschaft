package com.mannschaft.app.support.test;

import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Collections;
import java.util.regex.Pattern;

/**
 * {@code performance_schema.data_locks.LOCK_DATA}（ロックされた行の主キー値）で「どの行のロック待ちか」を絞る並行試験が、
 * 観測の直前に対象行のページをバッファプールへ戻すための読み取り（CMP-261212-0237）。
 *
 * <p><b>なぜ要るか</b>: InnoDB は LOCK_DATA を、その行のページがバッファプールに載っているときにしか作らない。
 * 載っていなければディスクから読まずに NULL を返す（MySQL 8.0 リファレンス「The data_locks Table」の LOCK_DATA 列。
 * 実装は {@code trx0i_s.cc} の {@code p_s_fill_lock_data} で、{@code buf_page_try_get} がページを取れなければ NULL）。
 * ロック待ちの間は待つ側も保持側もページに触れないので、ほかの読み取りでページが追い出されると、待機は続いているのに
 * {@code LOCK_DATA = ?} に一致しなくなり、待機の観測を前提にする試験が「待機が成立しない」で落ちる。
 * 結合試験の MySQL は既定の 128MB のバッファプールで、{@code ddl-auto=create} が文脈の起動ごとに約 1,050 表
 * （空の表でも 1 表 112KB、合計で約 115MB）を作り直すため、追い出しはいつでも起こり得る。
 * mysql:8.0 で、待機中に別の表を読んでページを追い出すと LOCK_DATA が NULL になり、対象行を読み直すと主キー値に戻ることを
 * 確かめた（待機そのものは保持側の解放まで続いていた）。</p>
 *
 * <p>本クラスは対象行を<b>ロックを取らない読み取り</b>（一貫性読み取り）で主キー索引から読み、ページを載せ直す。
 * 一貫性読み取りは行ロックを待たないので、観測側が待機に巻き込まれることはない。自動コミットの接続、または
 * REPEATABLE READ / READ COMMITTED のトランザクションから呼ぶこと（SERIALIZABLE では共有ロックを取るため使わない）。
 * 観測の SQL の直前に毎回呼ぶ（読んだ直後のページは LRU の中ほどに入るので、続く観測の間に追い出されることはない）。</p>
 */
public final class LockDataPageResidency {

    private static final Pattern IDENTIFIER = Pattern.compile("[a-z_][a-z0-9_]*");

    private LockDataPageResidency() {
    }

    /** 観測用の接続（root の DriverManager 接続など）で、対象行の主キー索引のページを読み込む。 */
    public static void touch(Connection connection, String table, Object... ids) throws SQLException {
        try (var statement = connection.prepareStatement(sql(table, ids.length))) {
            for (int i = 0; i < ids.length; i++) {
                statement.setObject(i + 1, ids[i]);
            }
            try (var rows = statement.executeQuery()) {
                while (rows.next()) {
                    // 読むこと自体が目的（ページをバッファプールへ載せる）。値は使わない。
                }
            }
        }
    }

    /** {@link #touch(Connection, String, Object...)} を JdbcTemplate（トランザクション外）で行う。 */
    public static void touch(JdbcTemplate jdbc, String table, Object... ids) {
        jdbc.queryForList(sql(table, ids.length), ids);
    }

    private static String sql(String table, int count) {
        if (!IDENTIFIER.matcher(table).matches()) {
            throw new IllegalArgumentException("表名が不正: " + table);
        }
        if (count == 0) {
            throw new IllegalArgumentException("主キーを 1 つ以上指定する");
        }
        return "SELECT id FROM " + table + " FORCE INDEX (PRIMARY) WHERE id IN ("
                + String.join(",", Collections.nCopies(count, "?")) + ")";
    }
}
