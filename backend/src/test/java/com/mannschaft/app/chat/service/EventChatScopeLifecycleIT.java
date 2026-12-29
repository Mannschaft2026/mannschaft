package com.mannschaft.app.chat.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.chat.ChannelType;
import com.mannschaft.app.chat.entity.ChatChannelEntity;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleKind;
import com.mannschaft.app.common.visibility.perf.SqlIntentCounter;
import com.mannschaft.app.event.EventScopeType;
import com.mannschaft.app.event.EventStatus;
import com.mannschaft.app.event.entity.EventEntity;
import com.mannschaft.app.event.event.EventCreatedEvent;
import com.mannschaft.app.event.listener.EventChatChannelListener;
import com.mannschaft.app.event.repository.EventRepository;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.organization.entity.OrganizationEntity;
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
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/** イベント由来チャンネルの自動作成と投稿を、実親サービスの論理削除と競合させる。 */
@AutoConfigureMockMvc(addFilters = false)
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class EventChatScopeLifecycleIT extends AbstractMySqlIntegrationTest {

    private static final String MESSAGE_BODY = "イベントチャットの投稿";

    @Autowired private EventChatChannelListener eventChatChannelListener;
    @Autowired private EventChatChannelService eventChatChannelService;
    @Autowired private EventRepository events;
    @Autowired private UserRepository users;
    @Autowired private TeamService teams;
    @Autowired private OrganizationService organizations;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @PersistenceContext private EntityManager em;

    @ParameterizedTest
    @EnumSource(ScopeLifecycleKind.class)
    @DisplayName("親削除が先ならイベント作成の後続処理でチャンネルを作成しない")
    void creationDeletionFirst(ScopeLifecycleKind kind) {
        var fixture = commitFixture(kind);
        try {
            deleteBeforeWrite(fixture, "insert into chat_channels", () -> handleEventCreated(fixture));
            assertThat(eventChatChannelService.findByEventId(fixture.event())).isEmpty();

            // 同じ通知が親の削除後に処理された場合もスキップする。
            handleEventCreated(fixture);
            assertThat(eventChatChannelService.findByEventId(fixture.event())).isEmpty();
        } finally {
            cleanup(fixture);
        }
    }

    @ParameterizedTest
    @EnumSource(ScopeLifecycleKind.class)
    @DisplayName("イベントチャンネル作成が先なら親削除は作成確定まで共通行で待つ")
    void creationFirst(ScopeLifecycleKind kind) throws Exception {
        var fixture = commitFixture(kind);
        try (var executor = Executors.newFixedThreadPool(2)) {
            ScopeLifecycleRaceTestSupport.businessBeforeDeletion(executor, transactionManager, em,
                    sql -> sql.stripLeading().startsWith("insert into chat_channels"), () -> {
                        handleEventCreated(fixture);
                        return true;
                    }, () -> deleteParent(fixture));

            assertThat(deletedParents(fixture)).isEqualTo(1L);
            var channel = eventChatChannelService.findByEventId(fixture.event()).orElseThrow();
            assertThat(channel.getChannelType()).isEqualTo(ChannelType.EVENT_CHAT);
            assertThat(channel.getTeamId()).isEqualTo(fixture.teamId());
            assertThat(channel.getOrganizationId()).isEqualTo(fixture.organizationId());
        } finally {
            cleanup(fixture);
        }
    }

    @ParameterizedTest
    @EnumSource(ScopeLifecycleKind.class)
    @DisplayName("親削除が先なら通常のイベント参加者による HTTP 投稿は保存されない")
    void messageDeletionFirst(ScopeLifecycleKind kind) {
        var fixture = commitFixture(kind);
        try {
            var channel = seedEventChannel(fixture);
            deleteBeforeWrite(fixture, "insert into chat_messages", () -> {
                var response = send(fixture, channel.getId());
                assertThat(response.getStatus()).isEqualTo(404);
                assertThat(responseBody(response).path("error").path("code").asText()).isEqualTo("CHAT_001");
            });
            assertThat(messageBodies(channel.getId())).isEmpty();
        } finally {
            cleanup(fixture);
        }
    }

    @ParameterizedTest
    @EnumSource(ScopeLifecycleKind.class)
    @DisplayName("イベントチャットへの HTTP 投稿が先なら親削除は投稿確定を待つ")
    void messageFirst(ScopeLifecycleKind kind) throws Exception {
        var fixture = commitFixture(kind);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var channel = seedEventChannel(fixture);
            var response = ScopeLifecycleRaceTestSupport.businessBeforeDeletion(executor, transactionManager, em,
                    sql -> sql.stripLeading().startsWith("insert into chat_messages"),
                    () -> send(fixture, channel.getId()), () -> deleteParent(fixture));

            assertThat(response.getStatus()).isEqualTo(201);
            assertThat(deletedParents(fixture)).isEqualTo(1L);
            assertThat(messageBodies(channel.getId())).containsExactly(MESSAGE_BODY);
        } finally {
            cleanup(fixture);
        }
    }

    private void deleteBeforeWrite(Fixture fixture, String dml, Runnable write) {
        var intercepted = new AtomicBoolean();
        try (var capture = SqlIntentCounter.captureCurrentThread(sql -> {
            String normalized = sql.toLowerCase(Locale.ROOT).stripLeading();
            if ((normalized.startsWith("insert into scope_lifecycle_locks") || normalized.startsWith(dml))
                    && intercepted.compareAndSet(false, true)) {
                var deletion = new TransactionTemplate(transactionManager);
                deletion.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
                deletion.executeWithoutResult(status -> deleteParent(fixture));
            }
        })) {
            write.run();
        }
        assertThat(intercepted).isTrue();
        assertThat(deletedParents(fixture)).isEqualTo(1L);
    }

    private Fixture commitFixture(ScopeLifecycleKind kind) {
        return new TransactionTemplate(transactionManager).execute(status -> {
            String slug = "event-chat-" + UUID.randomUUID().toString().substring(0, 16);
            Long parent;
            if (kind == ScopeLifecycleKind.TEAM) {
                parent = TeamOrgFixtureHelper.insertTeam(em, slug, slug);
            } else {
                var organization = OrganizationEntity.builder().name(slug).slug(slug)
                        .orgType(OrganizationEntity.OrgType.OTHER).visibility(OrganizationEntity.Visibility.PUBLIC)
                        .hierarchyVisibility(OrganizationEntity.HierarchyVisibility.NONE).supporterEnabled(true).build();
                em.persist(organization);
                parent = organization.getId();
            }
            var user = users.saveAndFlush(UserEntity.builder()
                    .email(slug + "@example.com").lastName("イベント").firstName("参加者")
                    .displayName("イベント参加者").status(UserEntity.UserStatus.ACTIVE)
                    .isSearchable(false).locale("ja").timezone("Asia/Tokyo").build());
            MembershipTestHelper.insertMembership(em, user.getId(), ScopeType.valueOf(kind.name()), parent, RoleKind.MEMBER);
            var event = events.saveAndFlush(EventEntity.builder().scopeType(EventScopeType.valueOf(kind.name()))
                    .scopeId(parent).slug(slug).status(EventStatus.REGISTRATION_OPEN).createdBy(user.getId()).build());
            return new Fixture(kind, parent, slug, user.getId(), event.getId());
        });
    }

    private void handleEventCreated(Fixture fixture) {
        // コミット済み fixture の後続処理を同期実行し、実チャンネル作成Beanの SQL を同じスレッドで捕捉する。
        EventChatChannelListener listener = AopTestUtils.getTargetObject(eventChatChannelListener);
        listener.onEventCreated(new EventCreatedEvent(fixture.event(), EventScopeType.valueOf(fixture.kind().name()),
                fixture.parent(), fixture.slug()));
    }

    private ChatChannelEntity seedEventChannel(Fixture fixture) {
        return eventChatChannelService.createForEvent(fixture.event(), EventScopeType.valueOf(fixture.kind().name()),
                fixture.parent(), fixture.slug());
    }

    private MockHttpServletResponse send(Fixture fixture, Long channelId) {
        try {
            SecurityContextHolder.getContext().setAuthentication(
                    new UsernamePasswordAuthenticationToken(fixture.user().toString(), null, List.of()));
            return mockMvc.perform(post("/api/v1/chat/channels/{id}/messages", channelId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"body\":\"" + MESSAGE_BODY + "\"}"))
                    .andReturn().getResponse();
        } catch (Exception failure) {
            throw new IllegalStateException("イベントチャットへの HTTP 投稿に失敗", failure);
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private JsonNode responseBody(MockHttpServletResponse response) {
        try {
            return objectMapper.readTree(new String(response.getContentAsByteArray(), StandardCharsets.UTF_8));
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("イベントチャットの HTTP 応答を読み取れない", failure);
        }
    }

    private List<String> messageBodies(Long channel) {
        return jdbc.queryForList("SELECT body FROM chat_messages WHERE channel_id = ?", String.class, channel);
    }

    private void deleteParent(Fixture fixture) {
        if (fixture.kind() == ScopeLifecycleKind.TEAM) {
            teams.deleteTeam(fixture.parent(), fixture.user());
        } else {
            organizations.deleteOrganization(fixture.parent(), fixture.user());
        }
    }

    private long deletedParents(Fixture fixture) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + fixture.parentTable()
                + " WHERE id = ? AND slug = ? AND deleted_at IS NOT NULL",
                Long.class, fixture.parent(), fixture.slug());
    }

    private void cleanup(Fixture fixture) {
        try {
            if (deletedParents(fixture) > 0) {
                await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM audit_logs WHERE " + fixture.parentColumn() + " = ? AND event_type = ?",
                        Long.class, fixture.parent(), fixture.kind().name() + "_DELETED")).isPositive());
            }
        } finally {
            new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
                jdbc.update("DELETE FROM chat_messages WHERE channel_id IN"
                        + " (SELECT id FROM chat_channels WHERE source_type = 'EVENT' AND source_id = ?)", fixture.event());
                jdbc.update("DELETE FROM chat_channels WHERE source_type = 'EVENT' AND source_id = ?", fixture.event());
                jdbc.update("DELETE FROM events WHERE id = ?", fixture.event());
                jdbc.update("DELETE FROM memberships WHERE user_id = ? AND scope_type = ? AND scope_id = ?",
                        fixture.user(), fixture.kind().name(), fixture.parent());
                jdbc.update("DELETE FROM audit_logs WHERE " + fixture.parentColumn() + " = ?", fixture.parent());
                ScopeLifecycleRaceTestSupport.deleteOwnedLockIfPresent(em, fixture.kind().name(), fixture.parent());
                jdbc.update("DELETE FROM " + fixture.parentTable() + " WHERE id = ? AND slug = ?",
                        fixture.parent(), fixture.slug());
                jdbc.update("DELETE FROM users WHERE id = ?", fixture.user());
            });
        }
    }

    private record Fixture(ScopeLifecycleKind kind, Long parent, String slug, Long user, Long event) {
        Long teamId() {
            return kind == ScopeLifecycleKind.TEAM ? parent : null;
        }

        Long organizationId() {
            return kind == ScopeLifecycleKind.ORGANIZATION ? parent : null;
        }

        String parentTable() {
            return kind == ScopeLifecycleKind.TEAM ? "teams" : "organizations";
        }

        String parentColumn() {
            return kind == ScopeLifecycleKind.TEAM ? "team_id" : "organization_id";
        }
    }
}
