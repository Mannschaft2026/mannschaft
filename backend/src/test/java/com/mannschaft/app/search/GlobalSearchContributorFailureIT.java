package com.mannschaft.app.search;

import com.fasterxml.jackson.databind.JsonNode;
import com.mannschaft.app.auth.service.UserStatusLookupService;
import com.mannschaft.app.cms.PostStatus;
import com.mannschaft.app.cms.PostType;
import com.mannschaft.app.cms.Visibility;
import com.mannschaft.app.cms.entity.BlogPostEntity;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * AC-C10: ある種別の取得が例外またはタイムアウト（3秒）しても全体は 200 で、その種別が
 * {@code timedOutTypes} に入り、他種別の結果と件数は欠けない（試練・red 先行）。
 *
 * <p><b>故障の差し込み方</b>: 各ドメインが登録する実物の {@link SearchContributor} Bean を
 * {@link FaultInjection} の {@link BeanPostProcessor} で包み、{@code TEAM} は常に例外、
 * {@code USER} は {@value #STALL_MILLIS} ms 停止させる。{@code ORGANIZATION} は素通しで、
 * 他種別が返ることの対照に使う。実装クラス名に依存しないため、後続 PR で種別が増えても壊れない。</p>
 *
 * <p>Bean 構成を変えるため本クラスだけ ApplicationContext が分かれる（他の検索 IT は共通 context）。
 * DB・認可・Security フィルタは実物のまま。</p>
 */
@Import(GlobalSearchContributorFailureIT.FaultInjection.class)
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("グローバル検索 種別単位の故障隔離（AC-C10 試練）")
class GlobalSearchContributorFailureIT extends AbstractGlobalSearchIT {

    /** USER 種別の停止時間。タイムアウト 3 秒を十分に超える。 */
    static final long STALL_MILLIS = 8_000L;

    /**
     * 立っている間、{@link UserStatusLookupService} の全メソッドが例外を投げる（CMP-261218-1621 PR3 AC-9 の試練が使う。
     * 構成キー（ApplicationContext）を増やさないため、独立した IT クラスにせず本クラスの {@link FaultInjection} に同居させる）。
     */
    static volatile boolean FAIL_USER_STATUS_LOOKUP = false;

    @TestConfiguration
    static class FaultInjection {

        /** {@link UserStatusLookupService} を spy に包み、{@link #FAIL_USER_STATUS_LOOKUP} が立つ間だけ例外にする（それ以外は実処理）。 */
        @Bean
        static BeanPostProcessor userStatusLookupFaultInjector() {
            return new BeanPostProcessor() {
                @Override
                public Object postProcessAfterInitialization(Object bean, String beanName) {
                    if (bean instanceof UserStatusLookupService real) {
                        // 本体が Spring のプロキシ（CGLIB サブクラス）になっていても spy できるよう、実体の型で mock する
                        @SuppressWarnings("unchecked")
                        Class<UserStatusLookupService> type = (Class<UserStatusLookupService>) real.getClass();
                        return Mockito.mock(type, Mockito.withSettings()
                                .spiedInstance(real)
                                .defaultAnswer(invocation -> {
                                    if (FAIL_USER_STATUS_LOOKUP) {
                                        throw new IllegalStateException("AC-9 試練: 差し込んだ照会失敗");
                                    }
                                    return invocation.callRealMethod();
                                }));
                    }
                    return bean;
                }
            };
        }

        @Bean
        static BeanPostProcessor searchContributorFaultInjector() {
            return new BeanPostProcessor() {
                @Override
                public Object postProcessAfterInitialization(Object bean, String beanName) {
                    if (bean instanceof SearchContributor contributor) {
                        if (contributor.type() == SearchType.TEAM) {
                            return new Throwing(contributor.type());
                        }
                        if (contributor.type() == SearchType.USER) {
                            return new Stalling(contributor);
                        }
                    }
                    return bean;
                }
            };
        }
    }

    /** 件数・取得とも例外を投げる Contributor。 */
    record Throwing(SearchType type) implements SearchContributor {
        @Override
        public long count(SearchCriteria criteria, SearchViewer viewer) {
            throw new IllegalStateException("AC-C10 試練: 差し込んだ故障（count）");
        }

        @Override
        public List<SearchHit> find(SearchCriteria criteria, SearchViewer viewer, int offset, int limit) {
            throw new IllegalStateException("AC-C10 試練: 差し込んだ故障（find）");
        }
    }

    /** 実物に委譲する前に長時間停止する Contributor。 */
    record Stalling(SearchContributor delegate) implements SearchContributor {
        @Override
        public SearchType type() {
            return delegate.type();
        }

        @Override
        public long count(SearchCriteria criteria, SearchViewer viewer) {
            stall();
            return delegate.count(criteria, viewer);
        }

        @Override
        public List<SearchHit> find(SearchCriteria criteria, SearchViewer viewer, int offset, int limit) {
            stall();
            return delegate.find(criteria, viewer, offset, limit);
        }

        private static void stall() {
            try {
                Thread.sleep(STALL_MILLIS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    @Test
    @DisplayName("AC-C10: TEAM の例外・USER のタイムアウトでも 200 で timedOutTypes に入り、ORGANIZATION は結果も件数も返る")
    void AC_C10_種別単位でスキップし他種別は返る() throws Exception {
        Long viewer = viewer("fault");
        List<Long> orgIds = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            orgIds.add(publicOrg(kw + " 組織" + i));
        }
        publicTeam(kw + " チーム");
        Long mate = user(kw + " 仲間");
        Long shared = privateTeam("共有-" + kw.substring(2));
        teamMember(viewer, shared);
        teamMember(mate, shared);

        long started = System.nanoTime();
        JsonNode body = search(viewer, kw);
        long elapsedMillis = (System.nanoTime() - started) / 1_000_000;

        List<String> timedOut = new ArrayList<>();
        body.path("data").path("timedOutTypes").forEach(n -> timedOut.add(n.asText()));
        assertThat(timedOut).as("故障した種別だけが timedOutTypes に入る（応答: %s）", body)
                .containsExactlyInAnyOrder("TEAM", "USER");
        assertThat(typeCount(body, "ORGANIZATION")).as("例外で他種別の件数が欠けない").isEqualTo(2);
        assertThat(resultIds(body, "ORGANIZATION")).containsExactlyInAnyOrderElementsOf(orgIds);
        assertThat(resultIds(body, "TEAM")).isEmpty();
        assertThat(resultIds(body, "USER")).isEmpty();
        assertThat(elapsedMillis).as("停止した種別を 3 秒で打ち切り、%d ms 待たない", STALL_MILLIS)
                .isLessThan(STALL_MILLIS - 2_000);
    }

    @Test
    @DisplayName("AC-C10: 詳細ビューで故障種別を指定しても 200（結果0・timedOutTypes にその種別）")
    void AC_C10_詳細ビューの故障() throws Exception {
        Long viewer = viewer("fault-detail");
        publicTeam(kw + " チーム");

        JsonNode body = search(viewer, kw, "TEAM");

        List<String> timedOut = new ArrayList<>();
        body.path("data").path("timedOutTypes").forEach(n -> timedOut.add(n.asText()));
        assertThat(timedOut).containsExactly("TEAM");
        assertThat(body.path("data").path("results")).isEmpty();
        assertThat(body.path("meta").path("viewMode").asText()).isEqualTo("DETAIL");
    }

    // ------------------------------------------------------------------
    // CMP-261218-1621 PR3 AC-9: 横断検索 ARTICLE の退会判定の照会失敗は伝播する
    // ------------------------------------------------------------------

    @Autowired private JdbcTemplate jdbc;

    private final List<Long> createdArticleIds = new ArrayList<>();

    @AfterEach
    void cleanUpArticles() {
        FAIL_USER_STATUS_LOOKUP = false;
        inTx(() -> {
            for (Long id : createdArticleIds) {
                em.createNativeQuery("DELETE FROM blog_posts WHERE id = :id").setParameter("id", id).executeUpdate();
            }
            return null;
        });
        createdArticleIds.clear();
    }

    /**
     * 退会判定の照会そのものが例外になったら握りつぶさずに伝播し、旧 ID も本文も返さない。
     *
     * <p>検索は種別単位で故障を隔離する設計（AC-C10）なので、例外は ARTICLE 種別の失敗（{@code timedOutTypes} に ARTICLE が入り、
     * ARTICLE の結果を 1 件も返さない）として現れる。照会の失敗を「作者は有効」「作者は退会者」のどちらかに読み替えて
     * 記事を返すのは握りつぶし（禁止）。</p>
     */
    @Test
    @DisplayName("AC-9: 退会判定の照会が例外なら ARTICLE は失敗扱い（timedOutTypes に ARTICLE）で、退会者・有効作者いずれの記事も結果に出さない（照会が戻れば従来どおり出る）")
    void AC9_照会例外は伝播し旧IDも本文も返さない() throws Exception {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM information_schema.STATISTICS WHERE table_schema = DATABASE() "
                        + "AND table_name = 'blog_posts' AND index_name = 'ft_bp_title_body'", Integer.class);
        if (count == null || count == 0) {
            jdbc.execute("ALTER TABLE blog_posts ADD FULLTEXT INDEX ft_bp_title_body (title, body) WITH PARSER ngram");
        }
        Long team = privateTeam("F1-" + kw);
        Long me = viewer("f1-me");
        teamMember(me, team);
        Long active = user("故障有効-" + kw, null, false);
        Long pending = user("故障受付-" + kw, null, false);
        Long aActive = article(team, active, kw + " 有効作者");
        Long aPending = article(team, pending, kw + " 受付中作者");
        nativeUpdate("UPDATE users SET deleted_at = NOW() WHERE id = :id", pending);

        JsonNode failed;
        FAIL_USER_STATUS_LOOKUP = true;
        try {
            failed = search(me, kw, "ARTICLE");
        } finally {
            FAIL_USER_STATUS_LOOKUP = false;
        }
        List<String> timedOut = new ArrayList<>();
        failed.path("data").path("timedOutTypes").forEach(n -> timedOut.add(n.asText()));
        assertThat(timedOut).as("照会失敗を握りつぶさず ARTICLE の失敗として返す（応答: %s）", failed).contains("ARTICLE");
        assertThat(resultIds(failed, "ARTICLE")).as("旧 ID も本文も返さない").isEmpty();
        assertThat(failed.toString()).as("記事の題名・本文由来の snippet も返さない")
                .doesNotContain(kw + " 有効作者").doesNotContain(kw + " 受付中作者");

        JsonNode recovered = search(me, kw, "ARTICLE");
        assertThat(resultIds(recovered, "ARTICLE")).containsExactlyInAnyOrder(aActive, aPending);
    }

    private Long article(Long teamId, Long authorId, String title) {
        Long id = inTx(() -> {
            BlogPostEntity post = BlogPostEntity.builder().teamId(teamId).authorId(authorId).title(title)
                    .slug("gs-" + UUID.randomUUID().toString().substring(0, 12)).body("本文 " + title)
                    .postType(PostType.BLOG).visibility(Visibility.MEMBERS_ONLY).status(PostStatus.PUBLISHED)
                    .publishedAt(LocalDateTime.now(ZoneId.of("Asia/Tokyo")).minusDays(1)).build();
            em.persist(post);
            em.flush();
            return post.getId();
        });
        createdArticleIds.add(id);
        return id;
    }
}
