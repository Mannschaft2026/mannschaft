package com.mannschaft.app.support.test;

import com.mysql.cj.MysqlConnection;
import com.mysql.cj.jdbc.JdbcPreparedStatement;
import com.mysql.cj.Query;
import com.mysql.cj.interceptors.QueryInterceptor;
import com.mysql.cj.log.Log;
import com.mysql.cj.protocol.Resultset;
import com.mysql.cj.protocol.ServerSession;

import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.function.Supplier;

/**
 * MySQL ドライバ（Connector/J）が実際にサーバへ送った文を、束縛値が埋まった形で捕捉する試験用の問い合わせ割り込み
 * （CMP-261124-0159 PR-S・F00 AC-0159-90 の EXPLAIN を、実際に束縛された値のまま行うため）。
 *
 * <p><b>登録</b>: {@link AbstractMySqlIntegrationTest} の {@code @DynamicPropertySource} で、ドライバのプロパティ
 * （{@code spring.datasource.hikari.data-source-properties.queryInterceptors}）として渡す（接続 URL は変えない）。
 * 全ての MySQL 結合試験のコンテキストで等価に登録されるため、Spring テストコンテキストの構成キーを増やさない
 * （{@code ContextOverrideCensusGuardTest}）。Hibernate 層の {@code SqlIntentCounter}（StatementInspector）は
 * プレースホルダ入りの SQL しか見られないため、束縛値はドライバ層で捕捉する。</p>
 *
 * <p><b>捕捉の範囲</b>: {@link #open()} で開いた測定窓の間、そのスレッドで実行された文だけを記録する。
 * 窓の外・他スレッドでは何もしない（ThreadLocal の確認だけ）。クライアント側プリペアド文（既定）では
 * ドライバが束縛値を埋めた文を送るため、{@code preProcess} の文字列にはその値が入る。</p>
 */
public class BoundSqlCapture implements QueryInterceptor {

    private static final ThreadLocal<Window> ACTIVE = new ThreadLocal<>();
    private static final ThreadLocal<Pause> PAUSE = new ThreadLocal<>();

    /** 指定スレッドの metadata 検索SQL直後に合成競合を挟む。 */
    public static Pause pauseAfterEmailSnapshot(java.util.concurrent.CountDownLatch reached,
            java.util.concurrent.CountDownLatch release) {
        if (PAUSE.get() != null) throw new IllegalStateException("検索同期は入れ子にできません");
        Pause pause = new Pause(reached, release);
        PAUSE.set(pause);
        return pause;
    }

    public static final class Pause implements AutoCloseable {
        private final java.util.concurrent.CountDownLatch reached;
        private final java.util.concurrent.CountDownLatch release;
        private boolean used;
        private Pause(java.util.concurrent.CountDownLatch reached, java.util.concurrent.CountDownLatch release) {
            this.reached = reached;
            this.release = release;
        }
        @Override public void close() { PAUSE.remove(); }
    }

    /** 現在スレッドの測定窓を開く。入れ子は許可しない。 */
    public static Window open() {
        if (ACTIVE.get() != null) {
            throw new IllegalStateException("束縛値の捕捉は入れ子にできない");
        }
        Window window = new Window();
        ACTIVE.set(window);
        return window;
    }

    /** 測定窓。try-with-resources で閉じる。 */
    public static final class Window implements AutoCloseable {
        private final List<String> statements = new ArrayList<>();
        private final List<BoundStatement> boundStatements = new ArrayList<>();

        private Window() {
        }

        /** 窓の間に現在スレッドで送られた文（束縛値入り・実行順）。 */
        public List<String> statements() {
            return List.copyOf(statements);
        }

        /** ドライバが公開したbind型。単純Statement等で型を取得できない場合はUNKNOWNを記録する。 */
        public List<BoundStatement> boundStatements() {
            return List.copyOf(boundStatements);
        }

        @Override
        public void close() {
            ACTIVE.remove();
        }
    }

    /** 値を展開した実SQLと、Connector/Jが保持するパラメータ型の対応。 */
    public record BoundStatement(String sql, List<String> parameterTypes, String queryClass) {}

    @Override
    public QueryInterceptor init(MysqlConnection conn, Properties props, Log log) {
        return this;
    }

    @Override
    public <T extends Resultset> T preProcess(Supplier<String> sql, Query interceptedQuery) {
        Window window = ACTIVE.get();
        if (window != null) {
            String rendered = sql.get();
            window.statements.add(rendered);
            List<String> types = new ArrayList<>();
            if (interceptedQuery instanceof JdbcPreparedStatement prepared) {
                for (var value : prepared.getQueryBindings().getBindValues()) {
                    types.add(value.getMysqlType() == null ? "UNKNOWN" : value.getMysqlType().name());
                }
            } else {
                types.add("UNKNOWN");
            }
            window.boundStatements.add(new BoundStatement(rendered, List.copyOf(types),
                    interceptedQuery == null ? "null" : interceptedQuery.getClass().getName()));
        }
        return null;
    }

    @Override
    public boolean executeTopLevelOnly() {
        return true;
    }

    @Override
    public void destroy() {
        // 保持する資源は無い
    }

    @Override
    public <T extends Resultset> T postProcess(Supplier<String> sql, Query interceptedQuery, T originalResultSet,
                                               ServerSession serverSession) {
        Pause pause = PAUSE.get();
        if (pause != null && !pause.used && sql.get().toLowerCase(java.util.Locale.ROOT)
                .contains("from user_email_key_metadata m left join users u")) {
            pause.used = true;
            pause.reached.countDown();
            try {
                if (!pause.release.await(30, java.util.concurrent.TimeUnit.SECONDS)) {
                    throw new IllegalStateException("メール照合試練の同期がタイムアウトしました");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("メール照合試練の同期が中断されました", e);
            }
        }
        return null;
    }
}
