package com.mannschaft.app.search;

import com.fasterxml.jackson.databind.JsonNode;
import com.mannschaft.app.auth.service.UserStatusLookupService;
import com.mannschaft.app.cms.PostStatus;
import com.mannschaft.app.cms.PostType;
import com.mannschaft.app.cms.Visibility;
import com.mannschaft.app.cms.entity.BlogPostEntity;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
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
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261218-1621 PR3 AC-9（試練・red 先行）: 横断検索 ARTICLE で、退会判定の照会そのものが例外になったら握りつぶさずに伝播し、
 * 旧 ID も本文も返さない。
 *
 * <p><b>伝播の現れ方</b>: 検索は種別単位で故障を隔離する設計（AC-C10・{@link GlobalSearchContributorFailureIT}）なので、
 * 例外は ARTICLE 種別の失敗（{@code timedOutTypes} に ARTICLE が入り、ARTICLE の結果を 1 件も返さない）として現れる。
 * 照会の失敗を「作者は有効」「作者は退会者」のどちらかに読み替えて記事を返すのは握りつぶし（禁止）。</p>
 *
 * <p><b>故障の差し込み方</b>: 陣立て書が退会判定の窓口に定める {@link UserStatusLookupService} を
 * {@link BeanPostProcessor} で Mockito の spy に包み、{@link #FAIL} が立っている間だけ全メソッドが例外を投げるようにする
 * （それ以外は実処理へ委譲）。外部境界ではない自前 Bean への差し込みだが、照会失敗は実 DB では安定して起こせないため、
 * 先例 {@link GlobalSearchContributorFailureIT} と同じく故障注入に限って包む。DB・認可・Security フィルタは実物のまま。
 * Bean 構成を変えるため本クラスだけ ApplicationContext が分かれる。</p>
 */
@Import(GlobalSearchArticleWithdrawnAuthorLookupFailureIT.FaultInjection.class)
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261218-1621 PR3 横断検索 退会判定の照会失敗は伝播する（AC-9 試練）")
class GlobalSearchArticleWithdrawnAuthorLookupFailureIT extends AbstractGlobalSearchIT {

    private static final String CONSONANTS = "bcdfghjklmnpqrstvwxz";
    private static final String ARTICLE = "ARTICLE";

    /** 立っている間、{@link UserStatusLookupService} の全メソッドが例外を投げる。 */
    static volatile boolean FAIL = false;

    @TestConfiguration
    static class FaultInjection {

        @Bean
        static BeanPostProcessor userStatusLookupFaultInjector() {
            return new BeanPostProcessor() {
                @Override
                public Object postProcessAfterInitialization(Object bean, String beanName) {
                    if (bean instanceof UserStatusLookupService real) {
                        return Mockito.mock(UserStatusLookupService.class, Mockito.withSettings()
                                .spiedInstance(real)
                                .defaultAnswer(invocation -> {
                                    if (FAIL) {
                                        throw new IllegalStateException("AC-9 試練: 差し込んだ照会失敗");
                                    }
                                    return invocation.callRealMethod();
                                }));
                    }
                    return bean;
                }
            };
        }
    }

    @Autowired private JdbcTemplate jdbc;

    private final List<Long> createdArticleIds = new ArrayList<>();

    @BeforeEach
    void prepare() {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM information_schema.STATISTICS WHERE table_schema = DATABASE() "
                        + "AND table_name = 'blog_posts' AND index_name = 'ft_bp_title_body'", Integer.class);
        if (count == null || count == 0) {
            jdbc.execute("ALTER TABLE blog_posts ADD FULLTEXT INDEX ft_bp_title_body (title, body) WITH PARSER ngram");
        }
        StringBuilder sb = new StringBuilder("zq");
        for (int i = 0; i < 8; i++) {
            sb.append(CONSONANTS.charAt(ThreadLocalRandom.current().nextInt(CONSONANTS.length())));
        }
        kw = sb.toString();
    }

    @AfterEach
    void cleanUpArticles() {
        FAIL = false;
        inTx(() -> {
            for (Long id : createdArticleIds) {
                em.createNativeQuery("DELETE FROM blog_posts WHERE id = :id").setParameter("id", id).executeUpdate();
            }
            return null;
        });
        createdArticleIds.clear();
    }

    @Test
    @DisplayName("AC-9: 退会判定の照会が例外なら ARTICLE は失敗扱い（timedOutTypes に ARTICLE）で、退会者・有効作者いずれの記事も結果に出さない（照会が戻れば従来どおり出る）")
    void AC9_照会例外は伝播し旧IDも本文も返さない() throws Exception {
        Long team = privateTeam("F1-" + kw);
        Long me = viewer("f1-me");
        teamMember(me, team);
        Long active = user("故障有効-" + kw, null, false);
        Long pending = user("故障受付-" + kw, null, false);
        Long aActive = article(team, active, kw + " 有効作者");
        Long aPending = article(team, pending, kw + " 受付中作者");
        nativeUpdate("UPDATE users SET deleted_at = NOW() WHERE id = :id", pending);

        JsonNode failed;
        FAIL = true;
        try {
            failed = search(me, kw, ARTICLE);
        } finally {
            FAIL = false;
        }
        List<String> timedOut = new ArrayList<>();
        failed.path("data").path("timedOutTypes").forEach(n -> timedOut.add(n.asText()));
        assertThat(timedOut).as("照会失敗を握りつぶさず ARTICLE の失敗として返す（応答: %s）", failed).contains(ARTICLE);
        assertThat(resultIds(failed, ARTICLE)).as("旧 ID も本文も返さない").isEmpty();
        assertThat(failed.toString()).as("記事の題名・本文由来の snippet も返さない")
                .doesNotContain(kw + " 有効作者").doesNotContain(kw + " 受付中作者");

        JsonNode recovered = search(me, kw, ARTICLE);
        assertThat(resultIds(recovered, ARTICLE)).containsExactlyInAnyOrder(aActive, aPending);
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
