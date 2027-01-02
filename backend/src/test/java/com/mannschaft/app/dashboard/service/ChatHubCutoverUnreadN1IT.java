package com.mannschaft.app.dashboard.service;

import com.mannschaft.app.chat.ChannelType;
import com.mannschaft.app.chat.entity.ChatChannelEntity;
import com.mannschaft.app.chat.entity.ChatMessageEntity;
import com.mannschaft.app.chat.repository.ChatChannelRepository;
import com.mannschaft.app.chat.repository.ChatMessageRepository;
import com.mannschaft.app.dashboard.dto.ChatHubResponse;
import com.mannschaft.app.dashboard.dto.DirectMessageItemDto;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.BoundSqlCapture;
import com.mannschaft.app.support.test.N1SeedSupport;
import jakarta.persistence.EntityManager;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261113-0111 AC-7: 切替済みハブの未読集計SQLがDM件数に比例しない回帰契約。
 * ChatHubFolderN1ITのN1SeedSupport/Statisticsと実MySQLを再利用する。
 * fixtureは明示commitし、外側TXなしで公開入口のFacadeを呼ぶ。
 * ハブ集計のreadOnlyトランザクションと、その後に行う公開範囲の判定を通る。
 * Bean置換なし。問い合わせはBoundSqlCaptureで実ドライバ送信も数え、空振りの一定本数を防ぐ。
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261113-0111 AC-7 切替後ハブ未読SQLの一括集計")
class ChatHubCutoverUnreadN1IT extends AbstractMySqlIntegrationTest {
    @Autowired private ChatHubFacade hub;
    @Autowired private ChatChannelRepository channels;
    @Autowired private ChatMessageRepository messages;
    @Autowired private EntityManager em;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager txManager;
    private final List<Long> ownedChannels = new ArrayList<>();
    private final List<Long> ownedUsers = new ArrayList<>();
    private boolean ownsMarker;
    private Statistics statistics;
    private boolean originalStatisticsEnabled;

    private <T> T tx(Supplier<T> body) {
        return new TransactionTemplate(txManager).execute(status -> body.get());
    }

    private Long user(N1SeedSupport seed, String name) {
        Long id = seed.user(name);
        ownedUsers.add(id);
        return id;
    }

    private Long fixture(N1SeedSupport seed, int count) {
        Long reader = user(seed, "未読読者" + count);
        Long sender = user(seed, "未読投稿者" + count);
        for (int i = 0; i < count; i++) {
            Long channel = channels.save(ChatChannelEntity.builder().channelType(ChannelType.DM)
                    .createdBy(reader).lastMessageAt(LocalDateTime.of(2026, 1, 1, 12, 0))
                    .lastMessagePreview("一括集計").build()).getId();
            ownedChannels.add(channel);
            em.flush();
            // 新版境界をINSERT時に明示する。切替後の旧writer防壁にも適合させる。
            for (Long member : List.of(reader, sender)) {
                jdbc.update("INSERT INTO chat_channel_members "
                        + "(channel_id,user_id,role,unread_count,last_read_sequence,is_muted,is_pinned,joined_at,created_at,updated_at) "
                        + "VALUES (?,?,'MEMBER',99,0,false,false,'2026-01-01 00:00:00',NOW(),NOW())", channel, member);
            }
            Long message = messages.save(ChatMessageEntity.builder().channelId(channel)
                    .senderId(sender).body("一括集計投稿").build()).getId();
            em.flush();
            jdbc.update("UPDATE chat_messages SET unread_sequence = 1 WHERE id = ?", message);
            jdbc.update("UPDATE chat_channels SET unread_sequence = 1 WHERE id = ?", channel);
        }
        seed.flushAndClear();
        return reader;
    }

    private Measurement measure(Long reader) {
        statistics.clear();
        try (BoundSqlCapture.Window window = BoundSqlCapture.open()) {
            ChatHubResponse response = hub.getChatHub(reader);
            List<String> sql = window.statements();
            long unreadQueries = sql.stream().map(value -> value.toLowerCase(Locale.ROOT))
                    .filter(value -> value.contains("chat_unread_cutover") && value.contains("count("))
                    .count();
            return new Measurement(response, statistics.getPrepareStatementCount(), sql.size(), unreadQueries);
        }
    }

    @Test
    @DisplayName("DMが1件から12件へ増えても未読集計SQLは1本、カードとハブ合計も新方式で一致")
    void 切替済みハブでSQL本数がチャンネル数に比例しない() {
        assertThat(jdbc.queryForObject("SELECT DATABASE()", String.class)).isEqualTo("mannschaft_test");
        Long[] readers = tx(() -> {
            if (jdbc.queryForObject("SELECT COUNT(*) FROM chat_unread_cutover", Integer.class) == 0) {
                jdbc.update("INSERT INTO chat_unread_cutover (id,legacy_message_id_limit) VALUES (1,0)");
                ownsMarker = true;
            }
            N1SeedSupport seed = new N1SeedSupport(em);
            statistics = em.getEntityManagerFactory().unwrap(org.hibernate.SessionFactory.class).getStatistics();
            originalStatisticsEnabled = statistics.isStatisticsEnabled();
            seed.stats();
            return new Long[]{fixture(seed, 1), fixture(seed, 12)};
        });
        Measurement small = measure(readers[0]);
        Measurement large = measure(readers[1]);
        assertThat(small.response().directMessages()).hasSize(1);
        assertThat(large.response().directMessages()).hasSize(12);
        for (Measurement sample : List.of(small, large)) {
            assertThat(sample.response().directMessages()).extracting(DirectMessageItemDto::unreadCount)
                    .containsOnly(1);
            assertThat(sample.response().summary().totalUnread()).isEqualTo(sample.response().directMessages().size());
            assertThat(sample.unreadSql()).as("新方式集計が空振りせず1本で実行される").isEqualTo(1);
            assertThat(sample.jdbcSql()).isPositive();
        }
        assertThat(large.hibernateSql()).as("ハブ全体のHibernate SQL本数").isEqualTo(small.hibernateSql());
        assertThat(large.jdbcSql()).as("ドライバが実送信したSQL本数").isEqualTo(small.jdbcSql());
    }

    @AfterEach
    void 所有fixtureだけ片付け統計設定を戻す() {
        tx(() -> {
            for (Long channel : ownedChannels) {
                jdbc.update("DELETE FROM chat_messages WHERE channel_id = ?", channel);
                jdbc.update("DELETE FROM chat_channel_members WHERE channel_id = ?", channel);
                jdbc.update("DELETE FROM chat_channels WHERE id = ?", channel);
            }
            for (Long user : ownedUsers) jdbc.update("DELETE FROM users WHERE id = ?", user);
            // Hibernate生成の専用Testcontainer。自身が投入した切替行だけ清掃する。
            if (ownsMarker) jdbc.update("DELETE FROM chat_unread_cutover WHERE id=1 AND legacy_message_id_limit=0");
            return null;
        });
        if (statistics != null) statistics.setStatisticsEnabled(originalStatisticsEnabled);
    }

    private record Measurement(ChatHubResponse response, long hibernateSql, long jdbcSql, long unreadSql) {}
}
