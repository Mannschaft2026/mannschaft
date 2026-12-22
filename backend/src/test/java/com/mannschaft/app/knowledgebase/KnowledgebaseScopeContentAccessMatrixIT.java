package com.mannschaft.app.knowledgebase;

import com.mannschaft.app.knowledgebase.entity.KbPageEntity;
import com.mannschaft.app.knowledgebase.entity.KbPageRevisionEntity;
import com.mannschaft.app.knowledgebase.repository.KbPageRepository;
import com.mannschaft.app.knowledgebase.repository.KbPageRevisionRepository;
import java.time.LocalDateTime;
import com.mannschaft.app.support.test.scopecontent.AbstractScopeContentAccessMatrixIT;
import com.mannschaft.app.support.test.scopecontent.ScopeContentFixture;
import com.mannschaft.app.support.test.scopecontent.ScopeContentMatrixTable;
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
import java.util.Set;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261124-0159 PR-D3: ナレッジベース（ページ一覧・詳細・版・検索・テンプレート）の閲覧上限 Matrix IT（AC-0159-19）。
 *
 * <p>非公開チーム（MEMBERS_AND_ABOVE）で、権限あり（ADMIN / DEPUTY_ADMIN / MEMBER）は本戦役前どおり、
 * 在籍サポーター（是正前データ）・GUEST・部外者・他チーム・他組織は部外者と同一応答（status・error.code・error.message）。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("V-0159-19-1: ナレッジベース（ページ一覧・詳細・版・検索・テンプレート）の閲覧上限 Matrix（AC-0159-19）")
class KnowledgebaseScopeContentAccessMatrixIT extends AbstractScopeContentAccessMatrixIT {

    @Autowired private PlatformTransactionManager d3TransactionManager;
    @Autowired private KbPageRepository pageRepository;
    @Autowired private KbPageRevisionRepository revisionRepository;
    private Long pageId;
    private Long revisionId;

    @Override
    protected Path matrixFile() {
        return Paths.get("src", "test", "resources", "scope_content_matrix", "knowledgebase.yaml");
    }

    @Override
    protected void seed(ScopeContentFixture fx) {
        pageId = pageRepository.save(KbPageEntity.builder().scopeType("TEAM").scopeId(fx.teamId).path("/prd3")
                .title("PRD3 ページ").slug("prd3").body("PRD3 本文（権限なしに見せてはならない）")
                .accessLevel(PageAccessLevel.ALL_MEMBERS).status(PageStatus.PUBLISHED)
                .createdBy(fx.user(ScopeContentFixture.Actor.ADMIN)).version(0L).build()).getId();
        revisionId = revisionRepository.save(KbPageRevisionEntity.builder().kbPageId(pageId).revisionNumber(1)
                .title("PRD3 ページ").body("PRD3 版本文").editorId(fx.user(ScopeContentFixture.Actor.ADMIN))
                .createdAt(LocalDateTime.now()).build()).getId();
    }

    @Override
    protected String resolveParam(String name, String value) {
        return switch (value) {
            case "@page" -> String.valueOf(pageId);
            case "@revision" -> String.valueOf(revisionId);
            default -> super.resolveParam(name, value);
        };
    }

    /**
     * テスト DB には FULLTEXT 索引（本番の migration V11.130 の ft_kbp_search）が無いことがあり、全文検索（R-knowledgebase-8）が
     * 索引不在で 500 になる。本番と同じ索引を（無ければ）作る（EffortTimelineGuardIT の ensureFulltextIndex と同じ作法）。
     */
    @org.junit.jupiter.api.BeforeEach
    void ensureKbFulltextIndex() {
        new TransactionTemplate(d3TransactionManager).executeWithoutResult(t -> {
            Number index = (Number) em.createNativeQuery("SELECT COUNT(*) FROM information_schema.STATISTICS"
                    + " WHERE table_schema = DATABASE() AND table_name = 'kb_pages' AND index_name = 'ft_kbp_search'")
                    .getSingleResult();
            if (index.longValue() == 0) {
                em.createNativeQuery("ALTER TABLE kb_pages ADD FULLTEXT INDEX ft_kbp_search (title, body) WITH PARSER ngram")
                        .executeUpdate();
            }
        });
    }

    @AfterEach
    void deleteD3Rows() {
        if (fixture == null) {
            return;
        }
        new TransactionTemplate(d3TransactionManager).executeWithoutResult(t -> {
            em.createNativeQuery("DELETE FROM kb_page_revisions WHERE kb_page_id = :id").setParameter("id", pageId).executeUpdate();
            em.createNativeQuery("DELETE FROM kb_pages WHERE scope_type = 'TEAM' AND scope_id = :id").setParameter("id", fixture.teamId).executeUpdate();
        });
    }

    @Test
    @DisplayName("V-0159-19-1: ナレッジベース（ページ一覧・詳細・版・検索・テンプレート）の全読み取り経路（経路台帳 R-knowledgebase-1〜R-knowledgebase-9）が Matrix 表に載っている")
    void 表に全読み取り経路が載っている() {
        assertThat(ScopeContentMatrixTable.load(matrixFile()).ids())
                .containsExactlyInAnyOrderElementsOf(Set.of("R-knowledgebase-1", "R-knowledgebase-2", "R-knowledgebase-3", "R-knowledgebase-4", "R-knowledgebase-5", "R-knowledgebase-6", "R-knowledgebase-7", "R-knowledgebase-8", "R-knowledgebase-9"));
    }

    @TestFactory
    @DisplayName("公開チーム（SUPPORTERS_AND_ABOVE）では在籍サポーターの結果が本戦役前と同一（AC-0159-19）")
    Stream<DynamicTest> 公開チームのサポーターは従来どおり() {
        return publicTeamSupporterKeepsAccess();
    }
}
