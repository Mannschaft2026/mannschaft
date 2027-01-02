package com.mannschaft.app.bulletin;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.bulletin.entity.BulletinReplyEntity;
import com.mannschaft.app.bulletin.entity.BulletinThreadEntity;
import com.mannschaft.app.bulletin.repository.BulletinReplyRepository;
import com.mannschaft.app.bulletin.repository.BulletinThreadRepository;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleKind;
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
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

@AutoConfigureMockMvc(addFilters = false)
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class BulletinReplyScopeLifecycleIT extends AbstractMySqlIntegrationTest {

    private static final String SCOPED = "/api/v1/{scope}/{slug}/bulletin/threads/{threadId}/replies";
    private static final String GLOBAL_THREAD = "/api/v1/bulletin/threads/{threadId}/replies";
    private static final String GLOBAL_REPLY = "/api/v1/bulletin/replies/{replyId}";
    private static final String BEFORE = "もとの返信";
    private static final String AFTER = "保存する本文";

    @Autowired private UserRepository users;
    @Autowired private BulletinThreadRepository threads;
    @Autowired private BulletinReplyRepository replies;
    @Autowired private TeamService teams;
    @Autowired private OrganizationService organizations;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper json;
    @PersistenceContext private EntityManager em;

    private enum Write {
        SCOPED_CREATE(true, false, 403, "COMMON_002"),
        SCOPED_NESTED(true, true, 403, "COMMON_002"),
        SCOPED_UPDATE(false, false, 403, "COMMON_002"),
        GLOBAL_CREATE(true, false, 404, "BULLETIN_002"),
        GLOBAL_NESTED(true, true, 404, "BULLETIN_003"),
        GLOBAL_UPDATE(false, false, 404, "BULLETIN_003");

        private final boolean create;
        private final boolean nested;
        private final int deletionFirstStatus;
        private final String deletionFirstCode;

        Write(boolean create, boolean nested, int deletionFirstStatus, String deletionFirstCode) {
            this.create = create;
            this.nested = nested;
            this.deletionFirstStatus = deletionFirstStatus;
            this.deletionFirstCode = deletionFirstCode;
        }

        boolean matches(String sql) {
            return sql.stripLeading().startsWith(create ? "insert into bulletin_replies " : "update bulletin_replies ");
        }

        boolean needsExistingReply() {
            return nested || !create;
        }
    }

    private record Case(ScopeLifecycleKind kind, Write write) {
    }

    private static Stream<Case> cases() {
        return Arrays.stream(ScopeLifecycleKind.values()).flatMap(kind ->
                Arrays.stream(Write.values()).map(write -> new Case(kind, write)));
    }

    @ParameterizedTest
    @MethodSource("cases")
    @DisplayName("親削除の確定が先なら認可済みの返信を保存しない")
    void deletionFirst(Case testCase) throws Exception {
        var fixture = createFixture(testCase);
        try {
            var intercepted = new AtomicBoolean();
            MockHttpServletResponse response;
            try (var capture = SqlIntentCounter.captureCurrentThread(sql -> {
                String normalized = sql.stripLeading().toLowerCase(Locale.ROOT);
                if ((normalized.startsWith("insert into scope_lifecycle_locks")
                        || testCase.write().matches(normalized)) && intercepted.compareAndSet(false, true)) {
                    var deletion = new TransactionTemplate(transactionManager);
                    deletion.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
                    deletion.executeWithoutResult(status -> deleteParent(fixture));
                }
            })) {
                response = perform(fixture);
            }
            assertThat(intercepted).as("認可後・返信書き込み前に親を削除した").isTrue();
            assertThat(deletedParents(fixture)).isEqualTo(1L);
            assertThat(response.getStatus()).isEqualTo(testCase.write().deletionFirstStatus);
            assertThat(json.readTree(response.getContentAsByteArray()).path("error").path("code").asText())
                    .isEqualTo(testCase.write().deletionFirstCode);
            assertSaved(fixture, false);
        } finally {
            cleanup(fixture);
        }
    }

    @ParameterizedTest
    @MethodSource("cases")
    @DisplayName("返信保存が先なら親削除は共通ロック行で保存確定を待つ")
    void writeFirst(Case testCase) throws Exception {
        var fixture = createFixture(testCase);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var response = ScopeLifecycleRaceTestSupport.businessBeforeDeletion(executor, transactionManager, em,
                    testCase.write()::matches, () -> perform(fixture), () -> deleteParent(fixture));
            assertThat(response.getStatus()).isEqualTo(testCase.write().create ? 201 : 200);
            assertThat(deletedParents(fixture)).isEqualTo(1L);
            assertSaved(fixture, true);
        } finally {
            cleanup(fixture);
        }
    }

    private Fixture createFixture(Case testCase) {
        return new TransactionTemplate(transactionManager).execute(status -> {
            String slug = "br-" + UUID.randomUUID().toString().substring(0, 18);
            ScopeLifecycleKind kind = testCase.kind();
            Long parentId = kind == ScopeLifecycleKind.TEAM ? TeamOrgFixtureHelper.insertTeam(em, slug, slug)
                    : TeamOrgFixtureHelper.insertOrganization(em, slug, slug);
            Long userId = users.saveAndFlush(UserEntity.builder().email(slug + "@example.com")
                    .lastName("掲示板").firstName("返信者").displayName("掲示板返信者")
                    .status(UserEntity.UserStatus.ACTIVE).isSearchable(false).locale("ja").timezone("Asia/Tokyo")
                    .build()).getId();
            MembershipTestHelper.insertMembership(em, userId,
                    com.mannschaft.app.membership.domain.ScopeType.valueOf(kind.name()), parentId, RoleKind.MEMBER);
            int initialReplies = testCase.write().needsExistingReply() ? 1 : 0;
            Long threadId = threads.saveAndFlush(BulletinThreadEntity.builder()
                    .scopeType(ScopeType.valueOf(kind.name())).scopeId(parentId).authorId(userId)
                    .title("返信を受けるスレッド").body("本文").replyCount(initialReplies).build()).getId();
            Long replyId = initialReplies == 0 ? null : replies.saveAndFlush(BulletinReplyEntity.builder()
                    .threadId(threadId).authorId(userId).body(BEFORE).build()).getId();
            return new Fixture(testCase, parentId, slug, userId, threadId, replyId);
        });
    }

    private MockHttpServletResponse perform(Fixture fixture) {
        try {
            SecurityContextHolder.getContext().setAuthentication(
                    new UsernamePasswordAuthenticationToken(fixture.userId().toString(), null, List.of()));
            String scope = fixture.kind() == ScopeLifecycleKind.TEAM ? "teams" : "organizations";
            String slug = fixture.slug();
            Long thread = fixture.threadId();
            Long reply = fixture.replyId();
            var request = switch (fixture.testCase().write()) {
                case SCOPED_CREATE, SCOPED_NESTED -> post(SCOPED, scope, slug, thread);
                case SCOPED_UPDATE -> put(SCOPED + "/{replyId}", scope, slug, thread, reply);
                case GLOBAL_CREATE -> post(GLOBAL_THREAD, thread);
                case GLOBAL_NESTED -> post(GLOBAL_REPLY + "/replies", reply);
                case GLOBAL_UPDATE -> put(GLOBAL_REPLY, reply);
            };
            Map<String, Object> fields = fixture.testCase().write() == Write.SCOPED_NESTED
                    ? Map.of("body", AFTER, "parentId", reply) : Map.of("body", AFTER);
            return mockMvc.perform(withBody(request, fields)).andReturn().getResponse();
        } catch (Exception failure) {
            throw new IllegalStateException("返信の HTTP 操作に失敗", failure);
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private MockHttpServletRequestBuilder withBody(MockHttpServletRequestBuilder request, Map<String, Object> fields)
            throws Exception {
        return request.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(fields));
    }

    private void assertSaved(Fixture fixture, boolean saved) {
        Write write = fixture.testCase().write();
        long expectedReplyCount = write.needsExistingReply() ? 1L : 0L;
        if (write.create && saved) {
            expectedReplyCount++;
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM bulletin_replies WHERE thread_id = ?",
                Long.class, fixture.threadId())).isEqualTo(expectedReplyCount);
        assertThat(jdbc.queryForObject("SELECT reply_count FROM bulletin_threads WHERE id = ?",
                Long.class, fixture.threadId())).isEqualTo(expectedReplyCount);
        if (write.create) {
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM bulletin_replies WHERE thread_id = ? AND body = ?",
                    Long.class, fixture.threadId(), AFTER)).isEqualTo(saved ? 1L : 0L);
            if (write.nested) {
                assertThat(jdbc.queryForObject("SELECT reply_count FROM bulletin_replies WHERE id = ?",
                        Long.class, fixture.replyId())).isEqualTo(saved ? 1L : 0L);
                assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM bulletin_replies WHERE parent_id = ? AND depth = 1",
                        Long.class, fixture.replyId())).isEqualTo(saved ? 1L : 0L);
            }
        } else {
            assertThat(jdbc.queryForObject("SELECT body FROM bulletin_replies WHERE id = ?",
                    String.class, fixture.replyId())).isEqualTo(saved ? AFTER : BEFORE);
            assertThat(jdbc.queryForObject("SELECT is_edited FROM bulletin_replies WHERE id = ?",
                    Boolean.class, fixture.replyId())).isEqualTo(saved);
        }
    }

    private long deletedParents(Fixture fixture) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + fixture.parentTable()
                + " WHERE id = ? AND slug = ? AND deleted_at IS NOT NULL",
                Long.class, fixture.parentId(), fixture.slug());
    }

    private void deleteParent(Fixture fixture) {
        if (fixture.kind() == ScopeLifecycleKind.TEAM) {
            teams.deleteTeam(fixture.parentId(), fixture.userId());
        } else {
            organizations.deleteOrganization(fixture.parentId(), fixture.userId());
        }
    }

    private void cleanup(Fixture fixture) {
        try {
            if (deletedParents(fixture) > 0) {
                await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM audit_logs WHERE " + fixture.parentColumn() + " = ? AND event_type = ?",
                        Long.class, fixture.parentId(), fixture.kind().name() + "_DELETED")).isPositive());
            }
        } finally {
            new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
                assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM " + fixture.parentTable()
                        + " WHERE id = ? AND slug = ?", Long.class, fixture.parentId(), fixture.slug())).isEqualTo(1L);
                jdbc.update("DELETE FROM bulletin_replies WHERE thread_id = ? AND parent_id IS NOT NULL", fixture.threadId());
                jdbc.update("DELETE FROM bulletin_replies WHERE thread_id = ?", fixture.threadId());
                jdbc.update("DELETE FROM bulletin_threads WHERE id = ?", fixture.threadId());
                jdbc.update("DELETE FROM memberships WHERE user_id = ? AND scope_type = ? AND scope_id = ?",
                        fixture.userId(), fixture.kind().name(), fixture.parentId());
                jdbc.update("DELETE FROM audit_logs WHERE " + fixture.parentColumn() + " = ?", fixture.parentId());
                ScopeLifecycleRaceTestSupport.deleteOwnedLockIfPresent(em, fixture.kind().name(), fixture.parentId());
                jdbc.update("DELETE FROM " + fixture.parentTable() + " WHERE id = ? AND slug = ?",
                        fixture.parentId(), fixture.slug());
                jdbc.update("DELETE FROM users WHERE id = ?", fixture.userId());
            });
        }
    }

    private record Fixture(Case testCase, Long parentId, String slug, Long userId, Long threadId, Long replyId) {
        ScopeLifecycleKind kind() {
            return testCase.kind();
        }

        String parentTable() {
            return kind() == ScopeLifecycleKind.TEAM ? "teams" : "organizations";
        }

        String parentColumn() {
            return kind() == ScopeLifecycleKind.TEAM ? "team_id" : "organization_id";
        }
    }
}
