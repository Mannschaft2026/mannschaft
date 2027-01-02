package com.mannschaft.app.bulletin;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.bulletin.entity.BulletinAttachmentEntity;
import com.mannschaft.app.bulletin.entity.BulletinReplyEntity;
import com.mannschaft.app.bulletin.entity.BulletinThreadEntity;
import com.mannschaft.app.bulletin.repository.BulletinAttachmentRepository;
import com.mannschaft.app.bulletin.repository.BulletinReplyRepository;
import com.mannschaft.app.bulletin.repository.BulletinThreadRepository;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleKind;
import com.mannschaft.app.common.storage.acl.StorageAclAttachmentBinding;
import com.mannschaft.app.common.storage.acl.StorageAclContentReference;
import com.mannschaft.app.common.storage.acl.StorageAclScope;
import com.mannschaft.app.common.storage.acl.StorageAclService;
import com.mannschaft.app.common.visibility.perf.SqlIntentCounter;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.organization.service.OrganizationService;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.ScopeLifecycleRaceTestSupport;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import com.mannschaft.app.team.service.TeamService;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;

@AutoConfigureMockMvc(addFilters = false)
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class BulletinReplyDeleteScopeLifecycleIT extends AbstractMySqlIntegrationTest {

    private static final String SCOPED = "/api/v1/{scope}/{slug}/bulletin/threads/{threadId}/replies/{id}";
    private static final String GLOBAL = "/api/v1/bulletin/replies/{id}";

    @Autowired private UserRepository users;
    @Autowired private BulletinThreadRepository threads;
    @Autowired private BulletinReplyRepository replies;
    @Autowired private BulletinAttachmentRepository attachments;
    @Autowired private StorageAclService storageAcl;
    @Autowired private TeamService teams;
    @Autowired private OrganizationService organizations;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper json;
    @PersistenceContext private EntityManager em;

    private enum Actor { OWNER, MODERATOR }
    private enum Route { SCOPED, GLOBAL }

    private record Case(ScopeLifecycleKind kind, Route route, Actor actor) {
    }

    private static Stream<Case> cases() {
        return Arrays.stream(ScopeLifecycleKind.values()).flatMap(kind ->
                Arrays.stream(Route.values()).flatMap(route ->
                        Arrays.stream(Actor.values()).map(actor -> new Case(kind, route, actor))));
    }

    @ParameterizedTest
    @MethodSource("cases")
    @DisplayName("スコープ削除の確定が先なら返信・添付ACL・カウントを更新しない")
    void deletionFirst(Case testCase) throws Exception {
        var fixture = createFixture(testCase);
        try {
            var intercepted = new AtomicBoolean();
            MockHttpServletResponse response;
            try (var capture = SqlIntentCounter.captureCurrentThread(sql -> {
                String normalized = sql.stripLeading().toLowerCase(Locale.ROOT);
                if ((normalized.startsWith("insert into scope_lifecycle_locks") || isBusinessDml(normalized))
                        && intercepted.compareAndSet(false, true)) {
                    var deletion = new TransactionTemplate(transactionManager);
                    deletion.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
                    deletion.executeWithoutResult(status -> deleteScope(fixture));
                }
            })) {
                response = perform(fixture);
            }
            assertThat(intercepted).as("返信削除の認可後・保存前に親を削除した").isTrue();
            assertThat(deletedScopes(fixture)).isEqualTo(1L);
            boolean global = testCase.route() == Route.GLOBAL;
            assertThat(response.getStatus()).isEqualTo(global ? 404 : 403);
            assertThat(json.readTree(response.getContentAsByteArray()).path("error").path("code").asText())
                    .isEqualTo(global ? "BULLETIN_003" : "COMMON_002");
            assertSaved(fixture, false);
        } finally {
            cleanup(fixture);
        }
    }

    @ParameterizedTest
    @MethodSource("cases")
    @DisplayName("返信削除が先ならスコープ削除は返信と添付ACLの確定を待つ")
    void writeFirst(Case testCase) throws Exception {
        var fixture = createFixture(testCase);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var response = ScopeLifecycleRaceTestSupport.businessBeforeDeletion(executor, transactionManager, em,
                    BulletinReplyDeleteScopeLifecycleIT::isBusinessDml,
                    () -> perform(fixture), () -> deleteScope(fixture));
            assertThat(response.getStatus()).isEqualTo(204);
            assertThat(deletedScopes(fixture)).isEqualTo(1L);
            assertSaved(fixture, true);
        } finally {
            cleanup(fixture);
        }
    }

    private static boolean isBusinessDml(String sql) {
        String normalized = sql.stripLeading();
        return normalized.startsWith("update bulletin_replies ") || normalized.startsWith("update storage_acls");
    }

    private Fixture createFixture(Case testCase) {
        return new TransactionTemplate(transactionManager).execute(status -> {
            String slug = "brd-" + UUID.randomUUID().toString().substring(0, 18);
            ScopeLifecycleKind kind = testCase.kind();
            boolean team = kind == ScopeLifecycleKind.TEAM;
            Long scopeId = team ? TeamOrgFixtureHelper.insertTeam(em, slug, slug)
                    : TeamOrgFixtureHelper.insertOrganization(em, slug, slug);
            Long authorId = createUser(slug + "-author").getId();
            Long actorId = testCase.actor() == Actor.OWNER ? authorId : createUser(slug + "-actor").getId();
            var memberScope = com.mannschaft.app.membership.domain.ScopeType.valueOf(kind.name());
            MembershipTestHelper.insertMembership(em, authorId, memberScope, scopeId, RoleKind.MEMBER);
            if (testCase.actor() == Actor.MODERATOR) {
                MembershipTestHelper.insertMembership(em, actorId, memberScope, scopeId, RoleKind.MEMBER);
                MembershipTestHelper.insertUserRole(em, actorId, "ADMIN", team ? scopeId : null, team ? null : scopeId);
            }
            Long threadId = threads.saveAndFlush(BulletinThreadEntity.builder()
                    .scopeType(ScopeType.valueOf(kind.name())).scopeId(scopeId).authorId(authorId)
                    .title("返信削除の対象").body("本文").replyCount(2).build()).getId();
            Long parentReplyId = replies.saveAndFlush(BulletinReplyEntity.builder()
                    .threadId(threadId).authorId(authorId).body("親返信").replyCount(1).build()).getId();
            Long replyId = replies.saveAndFlush(BulletinReplyEntity.builder()
                    .threadId(threadId).parentId(parentReplyId).authorId(authorId).body("削除対象").depth(1).build()).getId();
            String fileKey = "bulletin/reply-delete-it/" + slug + ".png";
            Long attachmentId = attachments.saveAndFlush(BulletinAttachmentEntity.builder()
                    .targetType(TargetType.REPLY).targetId(replyId).fileKey(fileKey).originalFilename("fixture.png")
                    .fileSize(128L).contentType("image/png").createdBy(authorId).build()).getId();
            var aclScope = team ? StorageAclScope.team(scopeId) : StorageAclScope.organization(scopeId);
            var parentReference = new StorageAclContentReference("BULLETIN_THREAD", threadId.toString());
            storageAcl.registerPending(fileKey, authorId, aclScope, "image/png", Duration.ofMinutes(5), parentReference);
            storageAcl.claimPending(fileKey, authorId, aclScope, parentReference,
                    new StorageAclAttachmentBinding("BULLETIN_ATTACHMENT", attachmentId.toString()));
            return new Fixture(testCase, scopeId, slug, authorId, actorId, threadId, parentReplyId, replyId, attachmentId, fileKey);
        });
    }

    private UserEntity createUser(String name) {
        return users.saveAndFlush(UserEntity.builder().email(name + "@example.com")
                .lastName("掲示板").firstName("返信者").displayName("掲示板返信者")
                .status(UserEntity.UserStatus.ACTIVE).locale("ja").timezone("Asia/Tokyo").isSearchable(false).build());
    }

    private MockHttpServletResponse perform(Fixture fixture) {
        try {
            SecurityContextHolder.getContext().setAuthentication(
                    new UsernamePasswordAuthenticationToken(fixture.actorId().toString(), null, List.of()));
            String scope = fixture.testCase().kind() == ScopeLifecycleKind.TEAM ? "teams" : "organizations";
            var request = fixture.testCase().route() == Route.GLOBAL ? delete(GLOBAL, fixture.replyId())
                    : delete(SCOPED, scope, fixture.slug(), fixture.threadId(), fixture.replyId());
            return mockMvc.perform(request).andReturn().getResponse();
        } catch (Exception failure) {
            throw new IllegalStateException("返信削除の HTTP 操作に失敗", failure);
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private void assertSaved(Fixture fixture, boolean saved) {
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM bulletin_replies WHERE id = ? AND deleted_at IS NOT NULL",
                Long.class, fixture.replyId())).isEqualTo(saved ? 1L : 0L);
        assertThat(jdbc.queryForObject("SELECT reply_count FROM bulletin_replies WHERE id = ?",
                Integer.class, fixture.parentReplyId())).isEqualTo(saved ? 0 : 1);
        assertThat(jdbc.queryForObject("SELECT reply_count FROM bulletin_threads WHERE id = ?",
                Integer.class, fixture.threadId())).isEqualTo(saved ? 1 : 2);
        assertThat(jdbc.queryForObject("SELECT status FROM storage_acls WHERE file_key = ?",
                String.class, fixture.fileKey())).isEqualTo(saved ? "REVOKED" : "CLAIMED");
        if (saved && fixture.testCase().actor() == Actor.MODERATOR) {
            await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> {
                assertThat(auditCount(fixture)).isEqualTo(1L);
                assertThat(jdbc.queryForObject("""
                        SELECT COUNT(*) FROM audit_logs
                        WHERE event_type = 'BULLETIN_REPLY_DELETED' AND user_id = ? AND target_user_id = ?
                          AND JSON_EXTRACT(metadata, '$.resource_id') = ?
                          AND JSON_EXTRACT(metadata, '$.owner_user_id') = ?
                          AND JSON_UNQUOTE(JSON_EXTRACT(metadata, '$.source')) = 'BULLETIN'
                          AND JSON_UNQUOTE(JSON_EXTRACT(metadata, '$.scope_type')) = ?
                          AND JSON_EXTRACT(metadata, '$.scope_id') = ?
                        """, Long.class, fixture.actorId(), fixture.authorId(), fixture.replyId(), fixture.authorId(),
                        fixture.testCase().kind().name(), fixture.scopeId())).isEqualTo(1L);
            });
        } else {
            assertThat(auditCount(fixture)).isZero();
        }
    }

    private long auditCount(Fixture fixture) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM audit_logs WHERE " + fixture.scopeColumn() + " = ?"
                + " AND event_type = 'BULLETIN_REPLY_DELETED'", Long.class, fixture.scopeId());
    }

    private long deletedScopes(Fixture fixture) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + fixture.scopeTable()
                + " WHERE id = ? AND slug = ? AND deleted_at IS NOT NULL", Long.class, fixture.scopeId(), fixture.slug());
    }

    private void deleteScope(Fixture fixture) {
        if (fixture.testCase().kind() == ScopeLifecycleKind.TEAM) {
            teams.deleteTeam(fixture.scopeId(), fixture.actorId());
        } else {
            organizations.deleteOrganization(fixture.scopeId(), fixture.actorId());
        }
    }

    private void cleanup(Fixture fixture) {
        try {
            if (deletedScopes(fixture) > 0) {
                await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM audit_logs WHERE " + fixture.scopeColumn() + " = ? AND event_type = ?",
                        Long.class, fixture.scopeId(), fixture.testCase().kind().name() + "_DELETED")).isPositive());
            }
        } finally {
            new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
                assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM " + fixture.scopeTable() + " WHERE id = ? AND slug = ?",
                        Long.class, fixture.scopeId(), fixture.slug())).isEqualTo(1L);
                jdbc.update("DELETE FROM storage_acls WHERE file_key = ?", fixture.fileKey());
                jdbc.update("DELETE FROM bulletin_attachments WHERE id = ?", fixture.attachmentId());
                jdbc.update("DELETE FROM bulletin_replies WHERE id IN (?, ?)", fixture.replyId(), fixture.parentReplyId());
                jdbc.update("DELETE FROM bulletin_threads WHERE id = ?", fixture.threadId());
                jdbc.update("DELETE FROM user_roles WHERE user_id = ? AND " + fixture.scopeColumn() + " = ?",
                        fixture.actorId(), fixture.scopeId());
                jdbc.update("DELETE FROM memberships WHERE scope_id = ? AND scope_type = ? AND user_id IN (?, ?)",
                        fixture.scopeId(), fixture.testCase().kind().name(), fixture.authorId(), fixture.actorId());
                jdbc.update("DELETE FROM audit_logs WHERE " + fixture.scopeColumn() + " = ?", fixture.scopeId());
                ScopeLifecycleRaceTestSupport.deleteOwnedLockIfPresent(em, fixture.testCase().kind().name(), fixture.scopeId());
                jdbc.update("DELETE FROM " + fixture.scopeTable() + " WHERE id = ? AND slug = ?", fixture.scopeId(), fixture.slug());
                jdbc.update("DELETE FROM users WHERE id IN (?, ?)", fixture.authorId(), fixture.actorId());
            });
        }
    }

    private record Fixture(Case testCase, Long scopeId, String slug, Long authorId, Long actorId, Long threadId,
                           Long parentReplyId, Long replyId, Long attachmentId, String fileKey) {
        String scopeTable() {
            return testCase.kind() == ScopeLifecycleKind.TEAM ? "teams" : "organizations";
        }

        String scopeColumn() {
            return testCase.kind() == ScopeLifecycleKind.TEAM ? "team_id" : "organization_id";
        }
    }
}
