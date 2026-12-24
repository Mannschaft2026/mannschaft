package com.mannschaft.app.social.announcement;

import com.mannschaft.app.auth.service.UserStatusLookupService;
import com.mannschaft.app.common.visibility.perf.SqlIntentCounter;
import org.aopalliance.intercept.MethodInterceptor;
import org.springframework.aop.framework.Advised;
import org.springframework.aop.support.DefaultPointcutAdvisor;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.Callable;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261218-1643 試練の共通部品: 退会者照会（{@link UserStatusLookupService#filterExisting}）の観測と障害の注入。
 *
 * <p><b>照会回数の数え方</b>: 退会判定の SELECT（{@code UserRepository#findMemberSummariesByIds} の
 * {@code ... FROM users u WHERE u.id IN (...) AND u.deleted_at IS NULL}）だけを数える。認証・認可の既存照会
 * （{@code select count(*) from users ...}、Hibernate の {@code findAllById} が出す {@code users ue1_0} 別名の照会、
 * 掲示板の表示名照会）は形が違うので数えない（BlogSeriesUpdateCommitBoundaryIT の除外方法に倣う）。
 * IN の差し込み口（{@code ?}）の数は照会した ID の個数（Hibernate の IN パディングは無効）。</p>
 *
 * <p><b>障害の注入</b>: {@link UserStatusLookupService} は全テストコンテキストで委譲 proxy に包まれている
 * （{@code ObservableBeanProxies}）。そこへ一時的に advisor を足し、テストスレッドの {@code filterExisting} だけを
 * 失敗させる（他のメソッド・他スレッドは実処理）。構成キーを増やさない（規約 31）。</p>
 */
final class WithdrawnAuthorProbe {

    /** 退会判定の SELECT（filterExisting が発行する）。 */
    static final Pattern WITHDRAWN_LOOKUP = Pattern.compile(
            "^\\s*select\\b.*\\bfrom\\s+users\\s+u\\s+where\\s+u\\.id\\s+in\\s*\\(.*\\bdeleted_at\\s+is\\s+null",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

    private WithdrawnAuthorProbe() {
    }

    /** 観測結果（HTTP 応答等の値・退会判定 SELECT・filterExisting の呼び出し引数）。 */
    record Observed<T>(T value, List<String> lookupSqls, List<Set<Long>> filterExistingArgs) {

        int lookupCount() {
            return lookupSqls.size();
        }

        /** 1回目の退会判定 SELECT の IN の差し込み口の数（照会した ID の個数）。 */
        int firstLookupIdCount() {
            assertThat(lookupSqls).as("退会判定 SELECT が発行されていること").isNotEmpty();
            String sql = lookupSqls.get(0);
            int open = sql.toLowerCase(java.util.Locale.ROOT).indexOf(" in");
            int start = sql.indexOf('(', open);
            int end = sql.indexOf(')', start);
            return (int) sql.substring(start, end).chars().filter(c -> c == '?').count();
        }
    }

    /** 退会判定 SELECT と filterExisting の引数を記録しながら body を実行する（障害は注入しない）。 */
    static <T> Observed<T> observe(UserStatusLookupService lookup, Callable<T> body) throws Exception {
        return run(lookup, body, false);
    }

    /** テストスレッドの filterExisting を失敗させて body を実行する（呼び出し引数は記録する）。 */
    static <T> Observed<T> withFailingLookup(UserStatusLookupService lookup, Callable<T> body) throws Exception {
        return run(lookup, body, true);
    }

    private static <T> Observed<T> run(UserStatusLookupService lookup, Callable<T> body, boolean fail)
            throws Exception {
        assertThat(lookup).as("前提: UserStatusLookupService が委譲 proxy で包まれていること").isInstanceOf(Advised.class);
        Advised advised = (Advised) lookup;
        long testThread = Thread.currentThread().threadId();
        List<Set<Long>> args = new ArrayList<>();
        DefaultPointcutAdvisor advisor = new DefaultPointcutAdvisor((MethodInterceptor) invocation -> {
            if (Thread.currentThread().threadId() == testThread
                    && "filterExisting".equals(invocation.getMethod().getName())) {
                @SuppressWarnings("unchecked")
                Collection<Long> ids = (Collection<Long>) invocation.getArguments()[0];
                Set<Long> recorded = new TreeSet<>();
                ids.stream().filter(id -> id != null && id > 0).forEach(recorded::add);
                args.add(recorded);
                if (fail) {
                    throw new IllegalStateException("CMP-261218-1643 試練: 差し込んだ退会者照会の失敗");
                }
            }
            return invocation.proceed();
        });
        advised.addAdvisor(0, advisor);
        List<String> lookups = new ArrayList<>();
        T value;
        try (var capture = SqlIntentCounter.captureCurrentThread()) {
            value = body.call();
            for (String sql : capture.capturedSqls()) {
                if (WITHDRAWN_LOOKUP.matcher(sql).find()) {
                    lookups.add(sql);
                }
            }
        } finally {
            assertThat(advised.removeAdvisor(advisor)).isTrue();
        }
        return new Observed<>(value, List.copyOf(lookups), List.copyOf(args));
    }
}
