package com.mannschaft.app.publicview.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.admin.repository.FeatureFlagRepository;
import com.mannschaft.app.event.EventScopeType;
import com.mannschaft.app.event.EventStatus;
import com.mannschaft.app.event.entity.EventEntity;
import com.mannschaft.app.event.entity.EventVisibility;
import com.mannschaft.app.schedule.EventType;
import com.mannschaft.app.schedule.MinViewRole;
import com.mannschaft.app.schedule.ScheduleStatus;
import com.mannschaft.app.schedule.ScheduleTargetMode;
import com.mannschaft.app.schedule.ScheduleVisibility;
import com.mannschaft.app.schedule.entity.ScheduleEntity;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.BoundSqlCapture;
import com.mannschaft.app.support.test.FeatureFlagTestSupport;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.cache.CacheManager;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Locale;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 公開イベント一覧の題名・日時と、公開チーム詳細のタブ用フラグの契約テスト（CMP-270102-2127・F19.1 §4.4）。
 *
 * <p>未ログイン・実 Security フィルタ・Testcontainers MySQL・実 Service / Repository。自分の Bean はモックしない。
 * 日時を出せない予定でもイベント自体は一覧に残り、予定の題名・場所・説明はどの場合も応答に出ないことを固定する。</p>
 */
@AutoConfigureMockMvc
@Transactional
@DisplayName("公開イベント一覧の題名・日時（CMP-270102-2127）")
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class PublicEventListIT extends AbstractMySqlIntegrationTest {

    private static final LocalDateTime START = LocalDateTime.of(2027, 2, 3, 10, 0);
    private static final LocalDateTime END = LocalDateTime.of(2027, 2, 3, 12, 30);
    private static final OffsetDateTime START_JST = OffsetDateTime.parse("2027-02-03T10:00:00+09:00");
    private static final OffsetDateTime END_JST = OffsetDateTime.parse("2027-02-03T12:30:00+09:00");

    private static final String SECRET_TITLE = "予定側の秘密の題名";
    private static final String SECRET_LOCATION = "予定側の秘密の場所";
    private static final String SECRET_DESCRIPTION = "予定側の秘密の説明";

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private FeatureFlagRepository featureFlagRepository;
    @Autowired private CacheManager cacheManager;
    @PersistenceContext private EntityManager em;

    private String nonce;
    private Long teamId;
    private String teamSlug;
    private Long orgId;
    private String orgSlug;

    /** 一覧の入口。チームと組織で同じ契約を確かめる。 */
    enum Scope { TEAM, ORGANIZATION }

    /** 予定はあるが、日時を公開してはならない場合。 */
    enum HiddenPeriod {
        ADMIN_ONLY, CUSTOM_TEMPLATE, SELECTED_MEMBERS, PERSONAL, OTHER_SCOPE_SAME_TYPE, OTHER_SCOPE_TYPE, CANCELLED, DELETED
    }

    @BeforeEach
    void setUp() {
        FeatureFlagTestSupport.enable(featureFlagRepository, cacheManager, "FEATURE_EXTENDED_SCOPE_ENABLED");
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
                FeatureFlagTestSupport.clearFlagCaches(cacheManager);
            }
        });
        SecurityContextHolder.clearContext();
        nonce = Long.toUnsignedString(System.nanoTime(), Character.MAX_RADIX);
        teamSlug = "pel-team-" + nonce;
        orgSlug = "pel-org-" + nonce;
        teamId = TeamOrgFixtureHelper.insertTeam(em, "公開チーム" + nonce, teamSlug);
        orgId = TeamOrgFixtureHelper.insertOrganization(em, "公開組織" + nonce, orgSlug);
        updateFlags("teams", teamId, false, true);
        updateFlags("organizations", orgId, false, true);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("予定に紐付かないイベント: 題名は subtitle（空白なら slug）、日時は3つとも null")
    void withoutSchedule_titleFallsBackToSlug(Scope scope) throws Exception {
        Long withSubtitle = saveEvent(scope, "with-subtitle", "秋の文化祭", null);
        Long nullSubtitle = saveEvent(scope, "null-subtitle", null, null);
        Long blankSubtitle = saveEvent(scope, "blank-subtitle", "  ", null);

        JsonNode content = content(list(scope));

        assertThat(content).hasSize(3);
        assertThat(item(content, withSubtitle).path("title").asText()).isEqualTo("秋の文化祭");
        assertThat(item(content, withSubtitle).path("subtitle").asText()).isEqualTo("秋の文化祭");
        assertThat(item(content, nullSubtitle).path("title").asText()).isEqualTo("null-subtitle-" + nonce);
        assertThat(item(content, blankSubtitle).path("title").asText()).isEqualTo("blank-subtitle-" + nonce);
        content.forEach(PublicEventListIT::assertNoPeriod);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("共有できる予定（MEMBER_PLUS）: 日時が出て、予定の題名・場所・説明は出ない。予定の取得は複数件でも1クエリ")
    void shareableSchedule_showsPeriodWithSingleQuery(Scope scope) throws Exception {
        Long timed = saveEvent(scope, "timed", "時刻つき", saveSchedule(schedule(scope)));
        Long allDay = saveEvent(scope, "all-day", "終日",
                saveSchedule(schedule(scope).allDay(true).endAt(null)));
        Long third = saveEvent(scope, "third", "三つ目", saveSchedule(schedule(scope)));
        Long noSchedule = saveEvent(scope, "no-schedule", "予定なし", null);

        String body;
        List<String> scheduleQueries;
        try (BoundSqlCapture.Window window = BoundSqlCapture.open()) {
            body = list(scope);
            scheduleQueries = window.statements().stream()
                    .filter(sql -> sql.toLowerCase(Locale.ROOT).matches("(?s).*\\bfrom\\s+schedules\\b.*")).toList();
        }

        JsonNode content = content(body);
        assertThat(content).hasSize(4);
        assertPeriod(item(content, timed), END_JST, false);
        assertPeriod(item(content, allDay), null, true);
        assertPeriod(item(content, third), END_JST, false);
        assertNoPeriod(item(content, noSchedule));
        assertNoScheduleText(body);
        assertThat(scheduleQueries).as("1ページ分の予定は1クエリで取る").hasSize(1);
    }

    @ParameterizedTest(name = "{0} × {1}")
    @CsvSource({
            "TEAM,ADMIN_ONLY", "TEAM,CUSTOM_TEMPLATE", "TEAM,SELECTED_MEMBERS", "TEAM,PERSONAL",
            "TEAM,OTHER_SCOPE_SAME_TYPE", "TEAM,OTHER_SCOPE_TYPE", "TEAM,CANCELLED", "TEAM,DELETED",
            "ORGANIZATION,ADMIN_ONLY", "ORGANIZATION,CUSTOM_TEMPLATE", "ORGANIZATION,SELECTED_MEMBERS",
            "ORGANIZATION,PERSONAL", "ORGANIZATION,OTHER_SCOPE_SAME_TYPE", "ORGANIZATION,OTHER_SCOPE_TYPE",
            "ORGANIZATION,CANCELLED", "ORGANIZATION,DELETED"})
    @DisplayName("公開できない予定: イベントは一覧に残り、日時は3つとも null。予定の題名・場所・説明も出ない")
    void hiddenSchedule_keepsEventWithoutPeriod(Scope scope, HiddenPeriod reason) throws Exception {
        Long scheduleId = saveSchedule(hidden(scope, reason));
        if (reason == HiddenPeriod.DELETED) {
            em.createNativeQuery("UPDATE schedules SET deleted_at = NOW() WHERE id = :id")
                    .setParameter("id", scheduleId).executeUpdate();
        }
        Long eventId = saveEvent(scope, "hidden", "題名は出る", scheduleId);

        String body = list(scope);

        JsonNode content = content(body);
        assertThat(content).hasSize(1);
        assertThat(item(content, eventId).path("title").asText()).isEqualTo("題名は出る");
        assertNoPeriod(content.get(0));
        assertNoScheduleText(body);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("非公開（MEMBERS_ONLY）のイベントは、共有できる予定に紐付いていても一覧に出ない")
    void membersOnlyEvent_isNotListed(Scope scope) throws Exception {
        Long scheduleId = saveSchedule(schedule(scope));
        Long publicEvent = saveEvent(scope, "public", "公開の行事", scheduleId);
        EventEntity membersOnly = event(scope, "members", "会員だけの行事", scheduleId)
                .toBuilder().visibility(EventVisibility.MEMBERS_ONLY).build();
        em.persist(membersOnly);

        String body = list(scope);

        assertThat(content(body)).hasSize(1);
        assertPeriod(item(content(body), publicEvent), END_JST, false);
        assertThat(body).doesNotContain("会員だけの行事").doesNotContain("members-" + nonce);
    }

    @ParameterizedTest(name = "timelinePostsPublic={0}, publicEventsEnabled={1}")
    @CsvSource({"false,false", "true,false", "false,true", "true,true"})
    @DisplayName("公開チーム詳細はタブ用の2フラグでチームの設定を写す")
    void publicTeam_carriesTabVisibilityFlags(boolean timeline, boolean events) throws Exception {
        updateFlags("teams", teamId, timeline, events);

        mockMvc.perform(get("/api/v1/public/teams/{slug}", teamSlug))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.timelinePostsPublic").value(timeline))
                .andExpect(jsonPath("$.publicEventsEnabled").value(events));
    }

    @Test
    @DisplayName("イベント公開の設定が OFF のチーム・組織は従来どおり 404")
    void flagOff_returns404() throws Exception {
        updateFlags("teams", teamId, true, false);
        updateFlags("organizations", orgId, true, false);

        mockMvc.perform(get("/api/v1/public/teams/{id}/events", teamId)).andExpect(status().isNotFound());
        mockMvc.perform(get("/api/v1/public/organizations/{slug}/events", orgSlug)).andExpect(status().isNotFound());
    }

    @Test
    @DisplayName("非公開のチーム・組織は、イベント公開の設定が ON でも従来どおり 404")
    void privateScope_returns404() throws Exception {
        em.createNativeQuery("UPDATE teams SET visibility = 'MEMBERS_AND_ABOVE' WHERE id = :id")
                .setParameter("id", teamId).executeUpdate();
        em.createNativeQuery("UPDATE organizations SET visibility = 'PRIVATE' WHERE id = :id")
                .setParameter("id", orgId).executeUpdate();

        mockMvc.perform(get("/api/v1/public/teams/{id}/events", teamId)).andExpect(status().isNotFound());
        mockMvc.perform(get("/api/v1/public/organizations/{slug}/events", orgSlug)).andExpect(status().isNotFound());
    }

    // ── 応答の読み取り ─────────────────────────────────────

    private String list(Scope scope) throws Exception {
        em.flush();
        em.clear();
        var request = scope == Scope.TEAM
                ? get("/api/v1/public/teams/{id}/events", teamId)
                : get("/api/v1/public/organizations/{slug}/events", orgSlug);
        return mockMvc.perform(request).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    private JsonNode content(String body) throws Exception {
        return objectMapper.readTree(body).path("content");
    }

    private static JsonNode item(JsonNode content, Long eventId) {
        for (JsonNode node : content) {
            if (node.path("id").asLong() == eventId) {
                return node;
            }
        }
        throw new AssertionError("イベントが一覧に無い: id=" + eventId);
    }

    private static void assertPeriod(JsonNode item, OffsetDateTime end, boolean allDay) {
        assertThat(OffsetDateTime.parse(item.path("startAt").asText()).isEqual(START_JST)).as("startAt").isTrue();
        if (end == null) {
            assertThat(item.get("endAt").isNull()).as("endAt は null").isTrue();
        } else {
            assertThat(OffsetDateTime.parse(item.path("endAt").asText()).isEqual(end)).as("endAt").isTrue();
        }
        assertThat(item.get("allDay").isBoolean()).isTrue();
        assertThat(item.get("allDay").asBoolean()).isEqualTo(allDay);
    }

    private static void assertNoPeriod(JsonNode item) {
        for (String field : List.of("startAt", "endAt", "allDay")) {
            assertThat(item.has(field)).as("%s は項目として存在する", field).isTrue();
            assertThat(item.get(field).isNull()).as("%s は null", field).isTrue();
        }
    }

    private static void assertNoScheduleText(String body) {
        assertThat(body).doesNotContain(SECRET_TITLE).doesNotContain(SECRET_LOCATION)
                .doesNotContain(SECRET_DESCRIPTION).doesNotContain("scheduleId");
    }

    // ── データ作成 ─────────────────────────────────────────

    private void updateFlags(String table, Long id, boolean timeline, boolean events) {
        em.createNativeQuery("UPDATE " + table
                        + " SET timeline_posts_public = :timeline, public_events_enabled = :events WHERE id = :id")
                .setParameter("timeline", timeline).setParameter("events", events).setParameter("id", id)
                .executeUpdate();
    }

    private Long saveEvent(Scope scope, String slugPrefix, String subtitle, Long scheduleId) {
        EventEntity event = event(scope, slugPrefix, subtitle, scheduleId);
        em.persist(event);
        return event.getId();
    }

    private EventEntity event(Scope scope, String slugPrefix, String subtitle, Long scheduleId) {
        return EventEntity.builder()
                .scopeType(scope == Scope.TEAM ? EventScopeType.TEAM : EventScopeType.ORGANIZATION)
                .scopeId(scope == Scope.TEAM ? teamId : orgId)
                .scheduleId(scheduleId).slug(slugPrefix + "-" + nonce).subtitle(subtitle)
                .status(EventStatus.PUBLISHED).visibility(EventVisibility.PUBLIC).build();
    }

    private Long saveSchedule(ScheduleEntity.ScheduleEntityBuilder<?, ?> builder) {
        ScheduleEntity schedule = builder.build();
        em.persist(schedule);
        em.flush();
        return schedule.getId();
    }

    private ScheduleEntity.ScheduleEntityBuilder<?, ?> schedule(Scope scope) {
        ScheduleEntity.ScheduleEntityBuilder<?, ?> builder = unscopedSchedule();
        return scope == Scope.TEAM ? builder.teamId(teamId) : builder.organizationId(orgId);
    }

    private static ScheduleEntity.ScheduleEntityBuilder<?, ?> unscopedSchedule() {
        return ScheduleEntity.builder()
                .title(SECRET_TITLE).location(SECRET_LOCATION).description(SECRET_DESCRIPTION)
                .startAt(START).endAt(END).eventType(EventType.EVENT).status(ScheduleStatus.SCHEDULED)
                .visibility(ScheduleVisibility.MEMBERS_ONLY).minViewRole(MinViewRole.MEMBER_PLUS);
    }

    private ScheduleEntity.ScheduleEntityBuilder<?, ?> hidden(Scope scope, HiddenPeriod reason) {
        boolean team = scope == Scope.TEAM;
        return switch (reason) {
            case ADMIN_ONLY -> schedule(scope).minViewRole(MinViewRole.ADMIN_ONLY);
            case CUSTOM_TEMPLATE -> schedule(scope).visibility(ScheduleVisibility.CUSTOM_TEMPLATE)
                    .visibilityTemplateId(1L);
            case SELECTED_MEMBERS -> schedule(scope).targetMode(ScheduleTargetMode.SELECTED_MEMBERS);
            case PERSONAL -> unscopedSchedule().userId(team ? teamId : orgId);
            case OTHER_SCOPE_SAME_TYPE -> team
                    ? unscopedSchedule().teamId(
                            TeamOrgFixtureHelper.insertTeam(em, "別チーム" + nonce, "pel-other-" + nonce))
                    : unscopedSchedule().organizationId(
                            TeamOrgFixtureHelper.insertOrganization(em, "別組織" + nonce, "pel-other-" + nonce));
            // 番号だけを見ると一致しうるので、種別の違うスコープに同じ番号を入れる
            case OTHER_SCOPE_TYPE -> team
                    ? unscopedSchedule().organizationId(teamId)
                    : unscopedSchedule().teamId(orgId);
            case CANCELLED -> schedule(scope).status(ScheduleStatus.CANCELLED);
            case DELETED -> schedule(scope);
        };
    }
}
