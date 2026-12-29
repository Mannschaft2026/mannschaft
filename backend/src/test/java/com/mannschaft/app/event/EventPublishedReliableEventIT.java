package com.mannschaft.app.event;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.event.dto.CreateEventRequest;
import com.mannschaft.app.event.dto.EventWebhookView;
import com.mannschaft.app.event.event.EventPublishedReliableEvent;
import com.mannschaft.app.event.service.EventService;
import com.mannschaft.app.event.service.EventWebhookViewService;
import com.mannschaft.app.schedule.EventType;
import com.mannschaft.app.schedule.MinViewRole;
import com.mannschaft.app.schedule.ScheduleStatus;
import com.mannschaft.app.schedule.ScheduleTargetMode;
import com.mannschaft.app.schedule.ScheduleVisibility;
import com.mannschaft.app.schedule.entity.ScheduleEntity;
import com.mannschaft.app.schedule.repository.ScheduleRepository;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.CommittedEventRecorder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

/**
 * 送信 Webhook（F09.9・CMP-261225-1649）の「イベントの公開」の元になる確実配信イベントを、実 MySQL・実 commit で数える契約テスト。
 *
 * <p>作成時（下書き）は 0 件、公開で 1 件、再公開では増えない。あわせて、受け手が送る直前に使う照会
 * （{@link EventWebhookViewService}）が、管理者限定のイベントと、限定された予定に紐づくイベントを「送らない」と答えることを
 * 固定する。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261225-1649 イベント公開の確実配信イベントの発行と照会")
class EventPublishedReliableEventIT extends AbstractMySqlIntegrationTest {

    /** 他テストと重ならない論理参照の ID（FK が無いので実在は不要）。 */
    private static final AtomicLong SCOPE_SEQ = new AtomicLong(9_164_800_000L);

    @Autowired private EventService eventService;
    @Autowired private EventWebhookViewService viewService;
    @Autowired private ScheduleRepository scheduleRepository;
    @Autowired private ApplicationContext context;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactionManager;

    private final List<Long> scheduleIds = new ArrayList<>();
    private Long scopeId;
    private Long userId;
    private CommittedEventRecorder<EventPublishedReliableEvent> recorder;

    @BeforeEach
    void setUp() {
        scopeId = SCOPE_SEQ.incrementAndGet();
        userId = SCOPE_SEQ.incrementAndGet();
        recorder = new CommittedEventRecorder<>(context, EventPublishedReliableEvent.class,
                event -> scopeId.equals(event.teamId()) || scopeId.equals(event.organizationId()));
    }

    @AfterEach
    void tearDown() {
        recorder.close();
        jdbc.update("DELETE FROM chat_channel_members WHERE channel_id IN (SELECT c.id FROM chat_channels c "
                + "WHERE c.team_id = ? OR c.organization_id = ?)", scopeId, scopeId);
        jdbc.update("DELETE FROM chat_channels WHERE team_id = ? OR organization_id = ?", scopeId, scopeId);
        jdbc.update("DELETE FROM events WHERE scope_id = ?", scopeId);
        for (Long id : scheduleIds) {
            jdbc.update("DELETE FROM schedules WHERE id = ?", id);
        }
    }

    // ───────── 発行 ─────────

    @ParameterizedTest
    @EnumSource(EventScopeType.class)
    @DisplayName("作成では 0 件、公開で 1 件、再公開と登録開始では増えない")
    void 公開で1件(EventScopeType scopeType) {
        Long id = create(scopeType, "公開する催し", "PUBLIC", null);
        assertThat(recorder.events()).as("作成時は下書き").isEmpty();

        eventService.publishEvent(id);

        assertThat(recorder.events()).hasSize(1);
        EventPublishedReliableEvent event = recorder.events().get(0);
        assertThat(event.eventId()).isNotNull();
        assertThat(event.publishedEventId()).isEqualTo(id);
        assertThat(event.teamId()).isEqualTo(scopeType == EventScopeType.TEAM ? scopeId : null);
        assertThat(event.organizationId()).isEqualTo(scopeType == EventScopeType.TEAM ? null : scopeId);
        assertThat(event.occurredAtInstant()).isCloseTo(Instant.now(), within(Duration.ofMinutes(1)));

        assertThatThrownBy(() -> eventService.publishEvent(id)).isInstanceOf(BusinessException.class);
        eventService.openRegistration(id);
        assertThatThrownBy(() -> eventService.publishEvent(id)).isInstanceOf(BusinessException.class);
        assertThat(recorder.events()).hasSize(1);
    }

    @Test
    @DisplayName("公開が巻き戻れば 0 件")
    void 巻き戻れば0件() {
        Long id = create(EventScopeType.TEAM, "巻き戻る催し", "PUBLIC", null);

        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            eventService.publishEvent(id);
            status.setRollbackOnly();
        });

        assertThat(jdbc.queryForObject("SELECT status FROM events WHERE id = ?", String.class, id)).isEqualTo("DRAFT");
        assertThat(recorder.events()).isEmpty();
    }

    // ───────── 照会 ─────────

    @ParameterizedTest
    @CsvSource({"PUBLIC", "SUPPORTERS_AND_ABOVE", "MEMBERS_ONLY", "MEMBERS_AND_ABOVE", "SCOPE_AFFILIATED"})
    @DisplayName("公開済みで管理者限定でないイベントは、題名（subtitle）・スコープ・公開範囲を返して「送ってよい」と答える")
    void 送ってよいイベント(String visibility) {
        Long id = published(EventScopeType.ORGANIZATION, "夏の催し", visibility, null);

        assertThat(viewService.findView(id))
                .contains(new EventWebhookView(id, null, scopeId, null, visibility, true, "夏の催し"));
    }

    @Test
    @DisplayName("subtitle が無い・空白だけのときは slug を題名にする")
    void 題名が無ければslug() {
        for (String subtitle : new String[] {null, " "}) {
            Long id = published(EventScopeType.TEAM, subtitle, "PUBLIC", null);
            String slug = jdbc.queryForObject("SELECT slug FROM events WHERE id = ?", String.class, id);

            assertThat(viewService.findView(id).orElseThrow().title()).isEqualTo(slug).isNotBlank();
        }
    }

    @Test
    @DisplayName("管理者限定・下書きのイベントは「送らない」と答え、題名を返さない。公開後に管理者限定へ変えても同じ")
    void 管理者限定は送らない() {
        assertNotDeliverable(published(EventScopeType.TEAM, "役員だけの催し", "ADMINS_AND_ABOVE", null));
        assertNotDeliverable(create(EventScopeType.TEAM, "下書きの催し", "PUBLIC", null));

        Long id = published(EventScopeType.TEAM, "後から限定する催し", "PUBLIC", null);
        assertThat(viewService.findView(id).orElseThrow().deliverable()).isTrue();
        jdbc.update("UPDATE events SET visibility = 'ADMINS_AND_ABOVE' WHERE id = ?", id);
        assertNotDeliverable(id);
    }

    @Test
    @DisplayName("紐づく予定が対象者限定・管理者のみ・カスタム公開範囲・削除済みなら「送らない」と答える。制限の無い予定なら送ってよい")
    void 限定された予定に紐づくイベントは送らない() {
        Long open = schedule("ALL_MEMBERS", "MEMBER_PLUS", "MEMBERS_ONLY");
        Long linked = published(EventScopeType.TEAM, "予定つきの催し", "PUBLIC", open);
        assertThat(viewService.findView(linked))
                .contains(new EventWebhookView(linked, scopeId, null, open, "PUBLIC", true, "予定つきの催し"));

        for (Long restricted : List.of(schedule("SELECTED_MEMBERS", "MEMBER_PLUS", "MEMBERS_ONLY"),
                schedule("ALL_MEMBERS", "ADMIN_ONLY", "MEMBERS_ONLY"),
                schedule("ALL_MEMBERS", "MEMBER_PLUS", "CUSTOM_TEMPLATE"))) {
            Long id = published(EventScopeType.TEAM, "限定の催し", "PUBLIC", restricted);
            assertNotDeliverable(id);
            assertThat(viewService.findView(id).orElseThrow().scheduleId()).isEqualTo(restricted);
        }

        jdbc.update("UPDATE schedules SET deleted_at = NOW() WHERE id = ?", open);
        assertNotDeliverable(linked);
    }

    @Test
    @DisplayName("削除済み・存在しないイベントの照会は空")
    void 無ければ空() {
        Long id = published(EventScopeType.TEAM, "消す催し", "PUBLIC", null);
        eventService.deleteEvent(id);

        assertThat(viewService.findView(id)).isEmpty();
        assertThat(viewService.findView(Long.MAX_VALUE)).isEmpty();
    }

    // ───────── 補助 ─────────

    private void assertNotDeliverable(Long id) {
        EventWebhookView view = viewService.findView(id).orElseThrow();
        assertThat(view.deliverable()).isFalse();
        assertThat(view.title()).isNull();
    }

    private Long published(EventScopeType scopeType, String subtitle, String visibility, Long scheduleId) {
        Long id = create(scopeType, subtitle, visibility, scheduleId);
        eventService.publishEvent(id);
        return id;
    }

    private Long create(EventScopeType scopeType, String subtitle, String visibility, Long scheduleId) {
        String slug = "ewh-" + UUID.randomUUID().toString().substring(0, 18);
        eventService.createEvent(scopeType, scopeId, userId, new CreateEventRequest(scheduleId, slug, subtitle, null,
                null, null, null, null, null, null, visibility, null, null, null, null, null, null, null, null, null));
        return jdbc.queryForObject("SELECT id FROM events WHERE slug = ?", Long.class, slug);
    }

    private Long schedule(String targetMode, String minViewRole, String visibility) {
        Long id = scheduleRepository.save(ScheduleEntity.builder().teamId(scopeId).title("元の予定")
                .startAt(LocalDateTime.of(2030, 1, 1, 10, 0)).eventType(EventType.OTHER)
                .targetMode(ScheduleTargetMode.valueOf(targetMode)).minViewRole(MinViewRole.valueOf(minViewRole))
                .visibility(ScheduleVisibility.valueOf(visibility)).status(ScheduleStatus.SCHEDULED)
                .createdBy(userId).build()).getId();
        scheduleIds.add(id);
        return id;
    }
}
