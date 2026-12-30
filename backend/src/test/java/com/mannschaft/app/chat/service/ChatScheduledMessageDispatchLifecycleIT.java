package com.mannschaft.app.chat.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.chat.ChannelType;
import com.mannschaft.app.chat.dto.MessageResponse;
import com.mannschaft.app.chat.entity.ChatChannelEntity;
import com.mannschaft.app.chat.entity.ChatMessageEntity;
import com.mannschaft.app.chat.repository.ChatChannelRepository;
import com.mannschaft.app.chat.repository.ChatMessageRepository;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleKind;
import com.mannschaft.app.common.visibility.perf.SqlIntentCounter;
import com.mannschaft.app.organization.entity.OrganizationEntity;
import com.mannschaft.app.organization.service.OrganizationService;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.ScopeLifecycleRaceTestSupport;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import com.mannschaft.app.team.service.TeamService;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageChannel;
import org.springframework.messaging.simp.SimpMessageHeaderAccessor;
import org.springframework.messaging.support.AbstractMessageChannel;
import org.springframework.messaging.support.ChannelInterceptor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** 実MySQLの親削除と予約送信を、業務TX、送信済み時刻、実brokerへの送信で検証する。 */
class ChatScheduledMessageDispatchLifecycleIT extends AbstractMySqlIntegrationTest {

    private static final LocalDateTime DISPATCH_TIME = LocalDateTime.of(2026, 1, 20, 12, 0);

    @Autowired private ChatScheduledMessageDispatchService dispatchService;
    @Autowired private ChatChannelRepository channels;
    @Autowired private ChatMessageRepository messages;
    @Autowired private UserRepository users;
    @Autowired private TeamService teams;
    @Autowired private OrganizationService organizations;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired @Qualifier("brokerChannel") private AbstractMessageChannel brokerChannel;
    @PersistenceContext private EntityManager em;

    @ParameterizedTest
    @EnumSource(ScopeLifecycleKind.class)
    @DisplayName("親削除が共通ロックを先に取ると配信せず未送信のまま残る")
    void deletionFirst(ScopeLifecycleKind kind) {
        Fixture fixture = createFixture(kind);
        List<JsonNode> published = new CopyOnWriteArrayList<>();
        ChannelInterceptor observer = observePublications(fixture, published);
        try {
            AtomicBoolean deletedBeforeDispatch = new AtomicBoolean();
            boolean delivered;
            try (var capture = SqlIntentCounter.captureCurrentThread(sql -> {
                String normalized = sql.toLowerCase(Locale.ROOT).stripLeading();
                if ((normalized.startsWith("insert into scope_lifecycle_locks") || writesSentMarker(normalized))
                        && deletedBeforeDispatch.compareAndSet(false, true)) {
                    TransactionTemplate deletion = new TransactionTemplate(transactionManager);
                    deletion.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
                    deletion.executeWithoutResult(status -> deleteParent(fixture));
                }
            })) {
                delivered = dispatch(fixture);
            }
            assertThat(deletedBeforeDispatch).isTrue();
            assertThat(parentDeletedAt(fixture)).isNotNull();
            assertThat(delivered).isFalse();
            assertThat(sentAt(fixture)).isNull();
            assertThat(published).isEmpty();

            // 次の実行で削除済みの親を読み取っても、配信せず未送信のままスキップする。
            assertThat(dispatch(fixture)).isFalse();
            assertThat(sentAt(fixture)).isNull();
            assertThat(published).isEmpty();
        } finally {
            brokerChannel.removeInterceptor(observer);
            cleanup(fixture);
        }
    }

    @ParameterizedTest
    @EnumSource(ScopeLifecycleKind.class)
    @DisplayName("予約送信が先なら親削除は共通ロックで送信済み時刻の確定を待つ")
    void dispatchFirst(ScopeLifecycleKind kind) throws Exception {
        Fixture fixture = createFixture(kind);
        List<JsonNode> published = new CopyOnWriteArrayList<>();
        ChannelInterceptor observer = observePublications(fixture, published);
        try (var executor = Executors.newFixedThreadPool(2)) {
            boolean delivered = ScopeLifecycleRaceTestSupport.businessBeforeDeletion(executor, transactionManager, em,
                    sql -> writesSentMarker(sql.stripLeading()), () -> dispatch(fixture), () -> deleteParent(fixture));
            assertThat(delivered).isTrue();
            assertThat(sentAt(fixture)).isEqualTo(DISPATCH_TIME);
            assertThat(parentDeletedAt(fixture)).isNotNull();
            assertThat(published).singleElement().satisfies(event -> {
                assertThat(event.path("type").asText()).isEqualTo("MESSAGE_CREATED");
                assertThat(event.path("data").path("id").asLong()).isEqualTo(fixture.messageId());
            });
        } finally {
            brokerChannel.removeInterceptor(observer);
            cleanup(fixture);
        }
    }

    private static boolean writesSentMarker(String sql) {
        return sql.startsWith("update chat_messages ") && sql.contains("scheduled_sent_at");
    }

    private boolean dispatch(Fixture fixture) {
        return dispatchService.dispatch(fixture.messageId(), fixture.channelId(), DISPATCH_TIME,
                new MessageResponse.SenderDto(fixture.senderId(), "予約送信試練", null));
    }

    private ChannelInterceptor observePublications(Fixture fixture, List<JsonNode> published) {
        String destination = "/topic/channels/" + fixture.channelId();
        ChannelInterceptor observer = new ChannelInterceptor() {
            @Override
            public Message<?> preSend(Message<?> message, MessageChannel channel) {
                if (destination.equals(SimpMessageHeaderAccessor.getDestination(message.getHeaders()))) {
                    Object payload = message.getPayload();
                    try {
                        published.add(payload instanceof byte[] bytes ? objectMapper.readTree(bytes)
                                : objectMapper.valueToTree(payload));
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                }
                return message;
            }
        };
        brokerChannel.addInterceptor(observer);
        return observer;
    }

    private Fixture createFixture(ScopeLifecycleKind kind) {
        return new TransactionTemplate(transactionManager).execute(status -> {
            String slug = "scheduled-" + UUID.randomUUID().toString().substring(0, 18);
            boolean team = kind == ScopeLifecycleKind.TEAM;
            Long parent;
            if (team) {
                parent = TeamOrgFixtureHelper.insertTeam(em, "予約送信試練", slug);
            } else {
                OrganizationEntity organization = OrganizationEntity.builder()
                        .name("予約送信試練").slug(slug).orgType(OrganizationEntity.OrgType.OTHER)
                        .visibility(OrganizationEntity.Visibility.PUBLIC)
                        .hierarchyVisibility(OrganizationEntity.HierarchyVisibility.NONE)
                        .supporterEnabled(true).build();
                em.persist(organization);
                parent = organization.getId();
            }
            Long sender = users.saveAndFlush(UserEntity.builder()
                    .email(slug + "@example.com").lastName("予約送信").firstName("試練")
                    .displayName("予約送信試練").status(UserEntity.UserStatus.ACTIVE)
                    .isSearchable(false).locale("ja").timezone("Asia/Tokyo").build()).getId();
            Long channel = channels.saveAndFlush(ChatChannelEntity.builder()
                    .channelType(team ? ChannelType.TEAM_PUBLIC : ChannelType.ORG_PUBLIC)
                    .teamId(team ? parent : null).organizationId(team ? null : parent)
                    .name(slug).isPrivate(false).createdBy(sender).build()).getId();
            Long message = messages.saveAndFlush(ChatMessageEntity.builder()
                    .channelId(channel).senderId(sender).body("予約済みメッセージ")
                    .scheduledAt(DISPATCH_TIME.minusMinutes(1)).build()).getId();
            return new Fixture(kind, parent, slug, sender, channel, message);
        });
    }

    private void deleteParent(Fixture fixture) {
        if (fixture.kind() == ScopeLifecycleKind.TEAM) {
            teams.deleteTeam(fixture.parentId(), fixture.senderId());
        } else {
            organizations.deleteOrganization(fixture.parentId(), fixture.senderId());
        }
    }

    private LocalDateTime sentAt(Fixture fixture) {
        // Hibernate converts between server time and the UTC column when reading the committed marker.
        return messages.findById(fixture.messageId()).orElseThrow().getScheduledSentAt();
    }

    private LocalDateTime parentDeletedAt(Fixture fixture) {
        return jdbc.queryForObject("SELECT deleted_at FROM " + fixture.parentTable() + " WHERE id = ? AND slug = ?",
                LocalDateTime.class, fixture.parentId(), fixture.slug());
    }

    private void cleanup(Fixture fixture) {
        try {
            if (parentDeletedAt(fixture) != null) {
                // 削除イベントによる監査行のコミットを待ってから、この試験が作った親の行を片付ける。
                await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM audit_logs WHERE " + fixture.parentColumn() + " = ? AND event_type = ?",
                        Long.class, fixture.parentId(), fixture.kind().name() + "_DELETED")).isPositive());
            }
        } finally {
            new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
                assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM " + fixture.parentTable()
                        + " WHERE id = ? AND slug = ?", Long.class, fixture.parentId(), fixture.slug()))
                        .as("試験が作成した親の確認").isEqualTo(1L);
                jdbc.update("DELETE FROM chat_messages WHERE id = ? AND channel_id = ? AND sender_id = ?",
                        fixture.messageId(), fixture.channelId(), fixture.senderId());
                jdbc.update("DELETE FROM chat_channels WHERE id = ? AND name = ? AND created_by = ? AND "
                                + fixture.parentColumn() + " = ?",
                        fixture.channelId(), fixture.slug(), fixture.senderId(), fixture.parentId());
                jdbc.update("DELETE FROM audit_logs WHERE " + fixture.parentColumn() + " = ?", fixture.parentId());
                ScopeLifecycleRaceTestSupport.deleteOwnedLockIfPresent(em, fixture.kind().name(), fixture.parentId());
                jdbc.update("DELETE FROM " + fixture.parentTable() + " WHERE id = ? AND slug = ?",
                        fixture.parentId(), fixture.slug());
                jdbc.update("DELETE FROM users WHERE id = ?", fixture.senderId());
            });
        }
    }

    private record Fixture(ScopeLifecycleKind kind, Long parentId, String slug, Long senderId,
                           Long channelId, Long messageId) {
        String parentTable() {
            return kind == ScopeLifecycleKind.TEAM ? "teams" : "organizations";
        }

        String parentColumn() {
            return kind == ScopeLifecycleKind.TEAM ? "team_id" : "organization_id";
        }
    }
}
