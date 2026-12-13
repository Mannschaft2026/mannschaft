package com.mannschaft.app.circulation;

import com.mannschaft.app.circulation.entity.CirculationDocumentEntity;
import com.mannschaft.app.circulation.entity.CirculationRecipientEntity;
import com.mannschaft.app.circulation.repository.CirculationDocumentRepository;
import com.mannschaft.app.circulation.repository.CirculationRecipientRepository;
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
 * CMP-261124-0159 PR-D3: 回覧（一覧・詳細・集計。受信者に指定されていても権限なしは不可）の閲覧上限 Matrix IT（AC-0159-17）。
 *
 * <p>非公開チーム（MEMBERS_AND_ABOVE）で、権限あり（ADMIN / DEPUTY_ADMIN / MEMBER）は本戦役前どおり、
 * 在籍サポーター（是正前データ）・GUEST・部外者・他チーム・他組織は部外者と同一応答（status・error.code・error.message）。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("V-0159-17-1: 回覧（一覧・詳細・集計。受信者に指定されていても権限なしは不可）の閲覧上限 Matrix（AC-0159-17）")
class CirculationScopeContentAccessMatrixIT extends AbstractScopeContentAccessMatrixIT {

    @Autowired private PlatformTransactionManager d3TransactionManager;
    @Autowired private CirculationDocumentRepository documentRepository;
    @Autowired private CirculationRecipientRepository recipientRepository;
    private Long documentId;

    @Override
    protected Path matrixFile() {
        return Paths.get("src", "test", "resources", "scope_content_matrix", "circulation.yaml");
    }

    @Override
    protected void seed(ScopeContentFixture fx) {
        documentId = documentRepository.save(CirculationDocumentEntity.builder().scopeType("TEAM").scopeId(fx.teamId)
                .createdBy(fx.user(ScopeContentFixture.Actor.ADMIN)).title("PRD3 回覧").body("PRD3 本文（権限なしに見せてはならない）")
                .status(CirculationStatus.ACTIVE).totalRecipientCount(2).build()).getId();
        // 受信者に指定されていても、権限なし（在籍サポーター）は読めてはならない
        for (ScopeContentFixture.Actor actor : new ScopeContentFixture.Actor[]{ScopeContentFixture.Actor.MEMBER, ScopeContentFixture.Actor.SUPPORTER}) {
            recipientRepository.save(CirculationRecipientEntity.builder().documentId(documentId)
                    .userId(fx.user(actor)).sortOrder(0).build());
        }
    }

    @Override
    protected String resolveParam(String name, String value) {
        return switch (value) {
            case "@document" -> String.valueOf(documentId);
            default -> super.resolveParam(name, value);
        };
    }

    @AfterEach
    void deleteD3Rows() {
        if (fixture == null) {
            return;
        }
        new TransactionTemplate(d3TransactionManager).executeWithoutResult(t -> {
            em.createNativeQuery("DELETE FROM circulation_recipients WHERE document_id = :id").setParameter("id", documentId).executeUpdate();
            em.createNativeQuery("DELETE FROM circulation_documents WHERE scope_type = 'TEAM' AND scope_id = :id").setParameter("id", fixture.teamId).executeUpdate();
        });
    }

    @Test
    @DisplayName("V-0159-17-1: 回覧（一覧・詳細・集計。受信者に指定されていても権限なしは不可）の全読み取り経路（経路台帳 R-circulation-1〜R-circulation-3）が Matrix 表に載っている")
    void 表に全読み取り経路が載っている() {
        assertThat(ScopeContentMatrixTable.load(matrixFile()).ids())
                .containsExactlyInAnyOrderElementsOf(Set.of("R-circulation-1", "R-circulation-2", "R-circulation-3"));
    }

    @TestFactory
    @DisplayName("公開チーム（SUPPORTERS_AND_ABOVE）では在籍サポーターの結果が本戦役前と同一（AC-0159-17）")
    Stream<DynamicTest> 公開チームのサポーターは従来どおり() {
        return publicTeamSupporterKeepsAccess();
    }
}
