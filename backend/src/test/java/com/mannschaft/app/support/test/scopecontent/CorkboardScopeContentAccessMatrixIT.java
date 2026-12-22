package com.mannschaft.app.support.test.scopecontent;

import com.mannschaft.app.cms.PostStatus;
import com.mannschaft.app.cms.Visibility;
import com.mannschaft.app.cms.entity.BlogPostEntity;
import com.mannschaft.app.cms.repository.BlogPostRepository;
import com.mannschaft.app.corkboard.entity.CorkboardEntity;
import com.mannschaft.app.corkboard.repository.CorkboardRepository;
import com.mannschaft.app.support.test.scopecontent.ScopeContentFixture.Actor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261124-0159 PR-D4: コルクボード（チーム）とブログ記事本体の親チーム上限の回帰 IT（F00 §20.9 AC-0159-24）。
 *
 * <p>コルクボードのボードは「上限が無ければメンバー全員が編集もできる」設定（{@code ALL_MEMBERS}）で作り、
 * 拒否の原因がボード個別の設定ではなく親チーム上限であることを示す。ブログ記事本体は PUBLIC・公開済みで作り、
 * 非公開チームでは権限なしが部外者と同一応答であること（既存の拒否の維持）を固定する。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261124-0159 PR-D4 corkboard・ブログ記事本体の親チーム上限 回帰 IT（AC-0159-24）")
class CorkboardScopeContentAccessMatrixIT extends AbstractScopeContentAccessMatrixIT {

    @Autowired private CorkboardRepository corkboardRepository;
    @Autowired private BlogPostRepository blogPostRepository;
    @Autowired private PlatformTransactionManager tm;

    private Long boardId;
    private Long postId;
    private String postSlug;

    @Override
    protected Path matrixFile() {
        return Paths.get("src", "test", "resources", "scope_content_matrix", "corkboard.yaml");
    }

    @Override
    protected String resolveParam(String name, String value) {
        if ("@board".equals(value)) {
            return String.valueOf(boardId);
        }
        return super.resolveParam(name, value);
    }

    @Override
    protected void seed(ScopeContentFixture fx) {
        Long admin = fx.user(Actor.ADMIN);
        boardId = corkboardRepository.save(CorkboardEntity.builder()
                .scopeType("TEAM").scopeId(fx.teamId).ownerId(admin).name("上限試練のボード")
                .editPolicy("ALL_MEMBERS").build()).getId();
        postSlug = "c59-cork-" + fx.teamSlug;
        postId = blogPostRepository.save(BlogPostEntity.builder()
                .teamId(fx.teamId).authorId(admin).slug(postSlug).title("上限試練の記事").body("上限試練の本文")
                .readingTimeMinutes((short) 1).visibility(Visibility.PUBLIC).status(PostStatus.PUBLISHED)
                .publishedAt(LocalDateTime.now().minusDays(1)).build()).getId();
    }

    /** 作成したテストデータだけを消す（フィクスチャ本体の後始末は基底クラス）。 */
    @AfterEach
    void deleteSeededRows() {
        if (fixture == null) {
            return;
        }
        new TransactionTemplate(tm).executeWithoutResult(t -> {
            em.createNativeQuery("DELETE FROM corkboards WHERE scope_type = 'TEAM' AND scope_id = :id")
                    .setParameter("id", fixture.teamId).executeUpdate();
            em.createNativeQuery("DELETE FROM blog_posts WHERE id = :id").setParameter("id", postId).executeUpdate();
        });
    }

    @TestFactory
    @DisplayName("公開チーム（SUPPORTERS_AND_ABOVE）では在籍サポーターの結果が本戦役前と同一（AC-0159-24 回帰）")
    Stream<DynamicTest> 公開チームのサポーターは従来どおり() {
        return publicTeamSupporterKeepsAccess();
    }

    @Test
    @DisplayName("AC-0159-24: ブログ記事本体は権限ありには返り、権限なし・他テナントには部外者と同一応答（本文を返さない）")
    void ブログ記事本体は権限なしに部外者と同一応答() throws Exception {
        ScopeContentMatrixTable.Route route = new ScopeContentMatrixTable.Route("blog-body", "GET",
                "/api/v1/blog/posts/" + postSlug + "?teamId={teamId}", Map.of(), Map.of());
        for (Actor actor : List.of(Actor.ADMIN, Actor.DEPUTY_ADMIN, Actor.MEMBER)) {
            Response allowed = perform(route, actor);
            assertThat(allowed.status()).as("権限あり %s は本戦役前どおり 200", actor).isEqualTo(200);
            assertThat(allowed.body()).as("権限あり %s には本文が返る", actor).contains("上限試練の本文");
        }
        Response outsider = perform(route, Actor.OUTSIDER);
        assertThat(isRejection(outsider)).as("部外者は拒否: %s", outsider).isTrue();
        for (Actor actor : List.of(Actor.SUPPORTER, Actor.GUEST, Actor.OTHER_TEAM_MEMBER, Actor.OTHER_ORG_MEMBER)) {
            Response denied = perform(route, actor);
            assertThat(sameAsOutsider(denied, outsider))
                    .as("権限なし %s は部外者と同一応答: actual=%s outsider=%s", actor, denied, outsider).isTrue();
            assertThat(denied.body()).as("権限なし %s には本文を返さない", actor).doesNotContain("上限試練の本文");
        }
    }
}
