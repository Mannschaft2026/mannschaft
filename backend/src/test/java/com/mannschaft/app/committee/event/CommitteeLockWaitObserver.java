package com.mannschaft.app.committee.event;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.support.test.LockDataPageResidency;
import org.testcontainers.containers.MySQLContainer;

import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * 専用テストコンテナで、対象行（主キー）のロック待ちが実際に発生したことだけを観測する
 * （{@code BirthProfileLockWaitObserver} の型を踏襲）。DB 設定変更・値出力はしない。
 *
 * <p>「一定時間内に終わらなかった」という時間の経過ではなく、{@code performance_schema.data_lock_waits} に
 * 対象行への待ちが現れたことを確かめてから、ロック保持側を解放するために使う。</p>
 */
final class CommitteeLockWaitObserver {

    private CommitteeLockWaitObserver() {
    }

    private static AssertionError completedBeforeWait(String table, Future<?> worker) {
        try {
            worker.get();
        } catch (ExecutionException failure) {
            Throwable cause = failure.getCause();
            String type = cause == null ? "NONE" : cause.getClass().getName();
            String code = cause instanceof BusinessException business
                    ? business.getErrorCode().getCode() : "NONE";
            // 例外message/causeは入力値を含み得るため保持せず、classと業務codeのみ残す。
            return new AssertionError(table + "待機前にworkerが失敗 class=" + type + " code=" + code);
        } catch (CancellationException failure) {
            return new AssertionError(table + "待機前にworkerが取消されました");
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            return new AssertionError(table + "待機前worker原因の回収が中断されました");
        }
        return new AssertionError("対象" + table + "行の待機へ到達する前にworkerが正常終了しました");
    }

    /** users 行（主キー）の実ロック待ちを、上限 5 秒で観測する。worker が先に終わったら失敗にする。 */
    static void awaitUserWait(MySQLContainer<?> mysql, Long userId, Future<?> worker) {
        awaitRowWait(mysql, "users", userId, worker);
    }

    private static void awaitRowWait(MySQLContainer<?> mysql, String table, Long id, Future<?> worker) {
        String url = mysql.getJdbcUrl();
        url += (url.contains("?") ? "&" : "?")
                + "connectTimeout=1000&socketTimeout=1000&useSSL=false&allowPublicKeyRetrieval=true";
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        // この資格情報は MySQL fixture の値のみ。実アプリの DataSource・秘密を参照しない。
        try (var observer = DriverManager.getConnection(url, "root", mysql.getPassword());
             var query = observer.prepareStatement("""
                     SELECT COUNT(*)
                     FROM performance_schema.data_lock_waits waits
                     JOIN performance_schema.data_locks requested
                       ON requested.ENGINE = waits.ENGINE
                      AND requested.ENGINE_LOCK_ID = waits.REQUESTING_ENGINE_LOCK_ID
                     WHERE requested.OBJECT_SCHEMA = ? AND requested.OBJECT_NAME = ?
                       AND requested.INDEX_NAME = 'PRIMARY' AND requested.LOCK_TYPE = 'RECORD'
                       AND requested.LOCK_DATA = ?
                     """)) {
            query.setQueryTimeout(1);
            query.setString(1, mysql.getDatabaseName());
            query.setString(2, table);
            query.setString(3, id.toString());
            while (System.nanoTime() < deadline) {
                // LOCK_DATA はページがバッファプールに無いと NULL になり、続いている待機を数えられない
                // （CMP-261212-0237）。観測の直前に対象行を読み、ページを載せ直す。
                LockDataPageResidency.touch(observer, table, id);
                try (var rows = query.executeQuery()) {
                    if (rows.next() && rows.getLong(1) > 0) {
                        return;
                    }
                }
                if (worker.isDone()) {
                    throw completedBeforeWait(table, worker);
                }
                Thread.sleep(25);
            }
            throw new AssertionError("5秒以内に対象" + table + "行の実ロック待機を観測できませんでした");
        } catch (SQLException failure) {
            // JDBC 例外本文には接続情報が含まれ得るため固定説明だけを出す。
            throw new AssertionError("専用MySQLコンテナのロック観測接続またはSELECTに失敗しました");
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new AssertionError(table + "行のロック観測が中断されました");
        }
    }
}
