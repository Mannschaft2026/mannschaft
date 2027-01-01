package com.mannschaft.app.disclosure.service;

import com.mannschaft.app.disclosure.DisclosureOutputFormat;
import com.mannschaft.app.disclosure.dto.DisclosureCirculationStartRequest;
import com.mannschaft.app.disclosure.entity.DisclosureExportEntity;
import com.mannschaft.app.disclosure.repository.DisclosureExportRepository;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * CMP-261227-0758 回帰: 重説書からの回覧開始は、途中で失敗したら回覧の作成・配布開始ごと巻き戻る。
 *
 * <p>回覧の配布開始に行ロックを足すとき、配布開始や作成を独立したトランザクションに分けると、出力履歴に
 * 紐づかない配布中の回覧が残る。DB のトリガーで「配布開始の更新」と「出力履歴への紐づけの更新」をそれぞれ
 * 失敗させ、実際のロールバックを観測する。実装前から成り立つ性質なので、最初から green でよい。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261227-0758 重説書からの回覧開始は途中で失敗したら全部巻き戻る")
class DisclosureCirculationRollbackIT extends AbstractMySqlIntegrationTest {

    @Autowired private DisclosureCirculationService service;
    @Autowired private DisclosureExportRepository exportRepository;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactionManager;
    @PersistenceContext private EntityManager em;

    private final String trigger = "trg_0758_" + UUID.randomUUID().toString().substring(0, 8);
    private Long organizationId;
    private Long adminId;
    private Long recipientId;
    private Long exportId;

    @BeforeEach
    void setUp() {
        long base = 9_227_075_800_000L + ThreadLocalRandom.current().nextLong(1_000_000L) * 10;
        adminId = base;
        recipientId = base + 1;
        organizationId = base + 2;
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            jdbc.update("INSERT INTO organizations (id, name, org_type, visibility, hierarchy_visibility, "
                    + "supporter_enabled, version, slug, created_at, updated_at) "
                    + "VALUES (?, '0758 管理組合', 'OTHER', 'PUBLIC', 'NONE', 1, 0, ?, NOW(), NOW())",
                    organizationId, "d0758-" + UUID.randomUUID().toString().substring(0, 12));
            for (Long userId : List.of(adminId, recipientId)) {
                MembershipTestHelper.insertActiveUser(em, userId);
                MembershipTestHelper.insertMembership(em, userId, ScopeType.ORGANIZATION, organizationId,
                        RoleKind.MEMBER);
            }
            MembershipTestHelper.insertUserRole(em, adminId, "ADMIN", null, organizationId);
            exportId = exportRepository.save(DisclosureExportEntity.builder()
                    .scopeType("ORGANIZATION").scopeId(organizationId).templateId(1L)
                    .templateCodeSnapshot("TPL_0758").templateVersionSnapshot("1.0")
                    .outputFormat(DisclosureOutputFormat.PDF).sharedFileId(1L).requesterUserId(adminId)
                    .dataSnapshot("{}").build()).getId();
        });
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(adminId.toString(), null, List.of()));
    }

    @AfterEach
    void cleanUp() {
        SecurityContextHolder.clearContext();
        jdbc.execute("DROP TRIGGER IF EXISTS " + trigger);
        jdbc.update("DELETE r FROM circulation_recipients r JOIN circulation_documents d ON d.id = r.document_id "
                + "WHERE d.scope_type = 'ORGANIZATION' AND d.scope_id = ?", organizationId);
        jdbc.update("DELETE FROM circulation_documents WHERE scope_type = 'ORGANIZATION' AND scope_id = ?",
                organizationId);
        jdbc.update("DELETE FROM disclosure_exports WHERE id = ?", exportId);
        for (Long userId : List.of(adminId, recipientId)) {
            jdbc.update("DELETE FROM user_roles WHERE user_id = ?", userId);
            jdbc.update("DELETE FROM memberships WHERE user_id = ?", userId);
            jdbc.update("DELETE FROM users WHERE id = ?", userId);
        }
        jdbc.update("DELETE FROM organizations WHERE id = ?", organizationId);
    }

    @Test
    @DisplayName("前提: 失敗させなければ、回覧が配布中になり出力履歴に紐づく")
    void 成功すれば回覧中になり紐づく() {
        start();
        assertThat(jdbc.queryForList("SELECT status FROM circulation_documents WHERE scope_type = 'ORGANIZATION' "
                + "AND scope_id = ?", String.class, organizationId)).containsExactly("ACTIVE");
        assertThat(linkedDocumentId()).isNotNull();
    }

    @Test
    @DisplayName("配布開始の後、出力履歴への紐づけで失敗したら、作成・配布開始ごと巻き戻る")
    void 紐づけの失敗で回覧も残らない() {
        failOnUpdate("disclosure_exports", "NEW.id = " + exportId);
        assertThatThrownBy(this::start).hasStackTraceContaining("0758 forced failure");
        assertNothingLeft();
    }

    @Test
    @DisplayName("配布開始で失敗したら、作成した下書きも残らない")
    void 配布開始の失敗で下書きも残らない() {
        failOnUpdate("circulation_documents", "NEW.scope_id = " + organizationId + " AND NEW.status = 'ACTIVE'");
        assertThatThrownBy(this::start).hasStackTraceContaining("0758 forced failure");
        assertNothingLeft();
    }

    private void start() {
        service.startCirculation(organizationId, exportId, adminId,
                new DisclosureCirculationStartRequest(List.of(recipientId), "SIMULTANEOUS", null));
    }

    private void failOnUpdate(String table, String condition) {
        jdbc.execute("CREATE TRIGGER " + trigger + " BEFORE UPDATE ON " + table + " FOR EACH ROW BEGIN IF " + condition
                + " THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = '0758 forced failure'; END IF; END");
    }

    private void assertNothingLeft() {
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM circulation_documents WHERE scope_type = 'ORGANIZATION' "
                + "AND scope_id = ?", Long.class, organizationId)).as("回覧が残らない").isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM circulation_recipients WHERE user_id = ?", Long.class,
                recipientId)).as("あて先が残らない").isZero();
        assertThat(linkedDocumentId()).as("出力履歴は未開始のまま").isNull();
    }

    private Long linkedDocumentId() {
        return jdbc.queryForObject("SELECT circulation_document_id FROM disclosure_exports WHERE id = ?", Long.class,
                exportId);
    }
}
