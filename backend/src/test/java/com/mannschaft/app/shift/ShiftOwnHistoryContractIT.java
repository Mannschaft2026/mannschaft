package com.mannschaft.app.shift;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.admin.repository.FeatureFlagRepository;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.auth.service.AuthTokenService;
import com.mannschaft.app.common.visibility.perf.SqlIntentCounter;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.shift.entity.ShiftRequestEntity;
import com.mannschaft.app.shift.entity.ShiftScheduleEntity;
import com.mannschaft.app.shift.entity.ShiftSlotEntity;
import com.mannschaft.app.shift.entity.ShiftSwapRequestEntity;
import com.mannschaft.app.shift.repository.ShiftRequestRepository;
import com.mannschaft.app.shift.repository.ShiftScheduleRepository;
import com.mannschaft.app.shift.repository.ShiftSlotRepository;
import com.mannschaft.app.shift.repository.ShiftSwapRequestRepository;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.FeatureFlagTestSupport;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.team.entity.TeamEntity;
import com.mannschaft.app.team.repository.TeamRepository;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cache.CacheManager;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * CMP-260903-0653: 本人の希望・交代申請履歴を実JWT・実Security・実MySQLで検査する。
 *
 * <p>自己マーカーの契約対象は ShiftRequestController#listMyRequests と
 * ShiftMyController#listMySwapRequests。希望の既存動作はcharacterizationであり、初回greenが正常。
 * 新しい交代本人GETの200期待だけは、未実装のHTTP経路に対するassertion redとなる。
 * 内部Beanをモックせず共通MOCK構成を継承する。GETのDB不変を検査し、fixtureは各試験後にrollbackする。
 * 公開取消試験は状態・履歴だけを検査し、AFTER_COMMIT通知の配送成功は主張しない。</p>
 */
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-260903-0653 本人履歴の実Security・MySQL契約")
class ShiftOwnHistoryContractIT extends AbstractMySqlIntegrationTest {

    private static final String REQUESTS = "/api/v1/shifts/my/requests";
    private static final String SWAPS = "/api/v1/shifts/my/swap-requests";
    private static final LocalDate DAY = LocalDate.of(2026, 12, 1);
    private static final long MISSING_ID = 987_654_321L;

    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper mapper;
    @Autowired private AuthTokenService tokens;
    @Autowired private UserRepository users;
    @Autowired private TeamRepository teams;
    @Autowired private ShiftScheduleRepository schedules;
    @Autowired private ShiftSlotRepository slots;
    @Autowired private ShiftRequestRepository requests;
    @Autowired private ShiftSwapRequestRepository swaps;
    @Autowired private FeatureFlagRepository featureFlags;
    @Autowired private CacheManager caches;
    @Autowired private PlatformTransactionManager fixtureTransactionManager;
    private TeamOrgFixtureHelper.CommittedTeam committedTeam;
    @PersistenceContext private EntityManager em;

    private final List<Long> actors = new ArrayList<>();
    private Long owner;
    private Long other;
    private Long admin;
    private Long systemAdmin;
    private Long team;
    private Long otherTeam;

    @BeforeEach
    void 本人と別人のfixtureを用意する() {
        committedTeam = TeamOrgFixtureHelper.commitTeam(fixtureTransactionManager, em, "本人履歴");
        team = committedTeam.id();
        FeatureFlagTestSupport.enable(featureFlags, caches, "FEATURE_EXTENDED_SCOPE_ENABLED", "FEATURE_SHIFT_ENABLED");
        otherTeam = team("他チーム");
        owner = user();
        other = user();
        admin = user();
        systemAdmin = user();
        for (Long actor : actors) {
            MembershipTestHelper.insertMembership(em, actor, ScopeType.TEAM,
                    actor.equals(other) ? otherTeam : team, RoleKind.MEMBER);
        }
        MembershipTestHelper.insertUserRole(em, admin, "ADMIN", team, null);
        MembershipTestHelper.insertUserRole(em, systemAdmin, "SYSTEM_ADMIN", null, null);
        flushAndClear();
    }

    @AfterEach
    void removeCommittedFixtureTeam() {
        if (committedTeam != null) {
            committedTeam.rollbackAndDelete(fixtureTransactionManager, em);
        }
    }

    static Stream<Arguments> 親状態() {
        return Stream.of(
                Arguments.of(ShiftScheduleStatus.DRAFT, false),
                Arguments.of(ShiftScheduleStatus.COLLECTING, false),
                Arguments.of(ShiftScheduleStatus.ADJUSTING, false),
                Arguments.of(ShiftScheduleStatus.PUBLISHED, true),
                Arguments.of(ShiftScheduleStatus.ARCHIVED, true),
                Arguments.of(ShiftScheduleStatus.ARCHIVED, false),
                // 現行の遷移APIでは作れない過去相当。公開→DRAFTの遷移を許可するテストではない。
                Arguments.of(ShiftScheduleStatus.DRAFT, true));
    }

    @ParameterizedTest
    @MethodSource("親状態")
    void H1_希望は親状態に依存せず本人記録だけを返す_characterization(
            ShiftScheduleStatus parentStatus, boolean published) throws Exception {
        History own = history(owner, team, parentStatus, published);
        history(other, otherTeam, parentStatus, published);
        JsonNode data = historyGet(REQUESTS, owner);
        assertThat(data.size()).isEqualTo(1);
        assertThat(data.get(0).path("id").asLong()).isEqualTo(own.requestId());
        assertThat(data.get(0).path("note").asText()).isEqualTo("本人希望");
        assertThat(data.get(0).path("scheduleDeleted").asBoolean()).isFalse();
        assertNoParentContent(data.get(0));
    }

    @ParameterizedTest
    @MethodSource("親状態")
    void H1_交代本人GETは親状態に依存せず本人保存記録だけを返す_red(
            ShiftScheduleStatus parentStatus, boolean published) throws Exception {
        History own = history(owner, team, parentStatus, published);
        history(other, otherTeam, parentStatus, published);
        JsonNode data = historyGet(SWAPS, owner);
        assertThat(data.size()).isEqualTo(1);
        assertThat(data.get(0).path("id").asLong()).isEqualTo(own.swapId());
        assertThat(data.get(0).path("reason").asText()).isEqualTo("本人申請");
        assertThat(data.get(0).path("status").asText()).isEqualTo("PENDING");
        assertThat(data.get(0).path("createdAt").isTextual()).isTrue();
        assertNoParentContent(data.get(0));
        // team一覧の枠日時・氏名補完を本人履歴へ新しく持ち込まない。
        for (String field : List.of("slotDate", "startTime", "endTime", "requesterName", "accepterName")) {
            assertThat(data.get(0).path(field).isMissingNode() || data.get(0).path(field).isNull()).isTrue();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {REQUESTS, SWAPS})
    void H2_別人IDやteamIdをqueryに指定しても認証本人へ束縛する(String path) throws Exception {
        history(other, otherTeam, ShiftScheduleStatus.DRAFT, false);
        for (Long actor : List.of(owner, admin, systemAdmin)) {
            String before = snapshot();
            JsonNode data = data(mvc.perform(auth(get(path).param("userId", other.toString())
                            .param("requesterId", other.toString()).param("teamId", otherTeam.toString()), actor))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
            assertThat(data.isArray()).isTrue();
            assertThat(data.isEmpty()).isTrue();
            assertThat(snapshot()).isEqualTo(before);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {REQUESTS, SWAPS})
    void H2_匿名は401で本人履歴を返さない(String path) throws Exception {
        history(owner, team, ShiftScheduleStatus.DRAFT, false);
        String before = snapshot();
        mvc.perform(get(path)).andExpect(status().isUnauthorized());
        assertThat(snapshot()).isEqualTo(before);
    }

    @Test
    void H3_合法な公開取消後も希望と交代の識別子と内容を保持する() throws Exception {
        History own = history(owner, team, ShiftScheduleStatus.PUBLISHED, true);
        JsonNode beforeRequests = historyGet(REQUESTS, owner);
        // 公開→DRAFTへの禁止遷移は追加せず、現行の公開取消を実HTTPで通す。
        mvc.perform(auth(post("/api/v1/shifts/schedules/{id}/transition", own.scheduleId())
                        .param("status", "ADJUSTING"), admin))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.status.status").value("ADJUSTING"));
        assertThat(historyGet(REQUESTS, owner)).isEqualTo(beforeRequests);
        JsonNode mine = historyGet(SWAPS, owner);
        assertThat(mine.get(0).path("id").asLong()).isEqualTo(own.swapId());
        assertThat(mine.get(0).path("reason").asText()).isEqualTo("本人申請");
    }

    @Test
    void H5_希望は親削除と親不在を保持し取下げや枠削除を復活させない_characterization() throws Exception {
        History deleted = history(owner, team, ShiftScheduleStatus.DRAFT, false);
        History withdrawn = history(owner, team, ShiftScheduleStatus.DRAFT, false);
        History slotDeleted = history(owner, team, ShiftScheduleStatus.DRAFT, false);
        schedules.findById(deleted.scheduleId()).orElseThrow().softDelete();
        em.flush();
        requests.softDeleteByScheduleId(deleted.scheduleId());
        requests.softDeleteById(withdrawn.requestId());
        slots.softDeleteById(slotDeleted.slotId());
        requests.softDeleteBySlotId(slotDeleted.slotId());
        Long orphan = request(owner, MISSING_ID, null);
        flushAndClear();
        JsonNode mine = historyGet(REQUESTS, owner);
        assertThat(ids(mine)).containsExactlyInAnyOrder(deleted.requestId(), orphan);
        mine.forEach(row -> assertThat(row.path("scheduleDeleted").asBoolean()).isTrue());
    }

    @Test
    void H5_交代は親不在や削除親でも本人のCANCELLEDを含め7状態を保持する() throws Exception {
        History own = history(owner, team, ShiftScheduleStatus.DRAFT, false);
        schedules.findById(own.scheduleId()).orElseThrow().softDelete();
        em.flush();
        slots.softDeleteById(own.slotId());
        for (SwapRequestStatus swapStatus : SwapRequestStatus.values()) {
            swaps.save(ShiftSwapRequestEntity.builder().slotId(MISSING_ID).requesterId(owner)
                    .status(swapStatus).reason(swapStatus == SwapRequestStatus.CANCELLED ? "" : null).build());
        }
        flushAndClear();
        JsonNode mine = historyGet(SWAPS, owner);
        assertThat(mine.size()).isEqualTo(1 + SwapRequestStatus.values().length);
        List<String> states = new ArrayList<>();
        mine.forEach(row -> states.add(row.path("status").asText()));
        assertThat(states).containsAll(Arrays.stream(SwapRequestStatus.values()).map(Enum::name).toList());
        mine.forEach(row -> {
            if (row.path("status").asText().equals("CANCELLED")) {
                assertThat(row.path("reason").asText()).isEmpty();
            }
        });
    }

    @Test
    void H7_本人履歴を読んでも未公開親詳細と枠割当の閲覧は許可しない() throws Exception {
        History own = history(owner, team, ShiftScheduleStatus.DRAFT, false);
        historyGet(REQUESTS, owner);
        historyGet(SWAPS, owner);
        for (String path : List.of("/api/v1/shifts/schedules/" + own.scheduleId(),
                "/api/v1/shifts/schedules/" + own.scheduleId() + "/slots")) {
            mvc.perform(auth(get(path), owner)).andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code").value("SHIFT_001"));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {REQUESTS, SWAPS})
    void H9_履歴件数を増やしても親や枠の読取がNプラス1にならない(String path) throws Exception {
        history(owner, team, ShiftScheduleStatus.DRAFT, false);
        // 認証・キャッシュの初期化を計測窓の外で済ませ、ドメイン表のSELECTだけを比較する。
        historyGet(path, owner);
        long one = domainSelects(path);
        for (int i = 0; i < 20; i++) {
            history(owner, team, ShiftScheduleStatus.DRAFT, false);
        }
        long many = domainSelects(path);
        assertThat(many).isEqualTo(one);
        assertThat(one).isEqualTo(path.equals(REQUESTS) ? 2L : 1L);
    }

    private long domainSelects(String path) throws Exception {
        flushAndClear();
        try (var capture = SqlIntentCounter.captureCurrentThread()) {
            mvc.perform(auth(get(path), owner)).andExpect(status().isOk());
            return capture.capturedSqls().stream().map(String::toLowerCase)
                    .filter(sql -> sql.contains("select") && (sql.contains("shift_requests")
                            || sql.contains("shift_swap_requests") || sql.contains("shift_schedules")
                            || sql.contains("shift_slots"))).count();
        }
    }

    private JsonNode historyGet(String path, Long actor) throws Exception {
        String before = snapshot();
        JsonNode result = data(mvc.perform(auth(get(path), actor)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString());
        assertThat(result.isArray()).isTrue();
        assertThat(snapshot()).isEqualTo(before);
        return result;
    }

    private JsonNode data(String body) throws Exception {
        return mapper.readTree(body).path("data");
    }

    private MockHttpServletRequestBuilder auth(MockHttpServletRequestBuilder request, Long actor) {
        return request.header("Authorization", "Bearer " + tokens.issueAccessToken(actor,
                actor.equals(systemAdmin) ? List.of("MEMBER", "SYSTEM_ADMIN") : List.of("MEMBER")));
    }

    private History history(Long actor, Long teamId, ShiftScheduleStatus parentStatus, boolean published) {
        ShiftScheduleEntity schedule = schedules.save(ShiftScheduleEntity.builder().teamId(teamId)
                .title("親の秘匿タイトル").note("親の秘匿備考").periodType(ShiftPeriodType.WEEKLY)
                .startDate(DAY).endDate(DAY.plusDays(6)).status(parentStatus)
                .publishedAt(published ? LocalDateTime.of(2026, 11, 1, 10, 0) : null).createdBy(admin).build());
        Long slot = slots.save(ShiftSlotEntity.builder().scheduleId(schedule.getId()).slotDate(DAY)
                .startTime(LocalTime.of(9, 0)).endTime(LocalTime.of(17, 0)).requiredCount(2)
                .assignedUserIds("[" + actor + "," + admin + "]").build()).getId();
        Long request = request(actor, schedule.getId(), slot);
        Long swap = swaps.save(ShiftSwapRequestEntity.builder().slotId(slot).requesterId(actor)
                .reason("本人申請").build()).getId();
        flushAndClear();
        return new History(schedule.getId(), slot, request, swap);
    }

    private Long request(Long actor, Long scheduleId, Long slotId) {
        return requests.save(ShiftRequestEntity.builder().scheduleId(scheduleId).slotId(slotId).userId(actor)
                .slotDate(DAY).preference(ShiftPreference.PREFERRED).note("本人希望").build()).getId();
    }

    private Long user() {
        Long id = users.save(UserEntity.builder().email("cmp0653-" + UUID.randomUUID() + "@example.com")
                .firstName("本人履歴").lastName("試練").displayName("本人履歴")
                .status(UserEntity.UserStatus.ACTIVE).isSearchable(false).locale("ja").timezone("Asia/Tokyo")
                .build()).getId();
        actors.add(id);
        return id;
    }

    private Long team(String name) {
        return teams.save(TeamEntity.builder().slug("cmp0653-" + UUID.randomUUID().toString().substring(0, 20))
                .name(name).visibility(TeamEntity.Visibility.MEMBERS_AND_ABOVE).supporterEnabled(false).build()).getId();
    }

    private void assertNoParentContent(JsonNode row) {
        for (String field : List.of("title", "scheduleTitle", "scheduleNote", "assignedUserIds", "assignments", "slots")) {
            assertThat(row.has(field)).as("親や他人の割当を本人履歴へ展開しない: %s", field).isFalse();
        }
    }

    private List<Long> ids(JsonNode rows) {
        List<Long> result = new ArrayList<>();
        rows.forEach(row -> result.add(row.path("id").asLong()));
        return result;
    }

    private String snapshot() {
        em.flush();
        Map<String, String> values = new LinkedHashMap<>();
        // Testcontainers専用DB。値は比較だけに使い、ログや公開証拠へ出力しない。
        for (String table : List.of("shift_requests", "shift_swap_requests", "shift_assignments",
                "shift_slots", "shift_schedules")) {
            values.put(table, Arrays.deepToString(em.createNativeQuery("SELECT * FROM " + table + " ORDER BY id")
                    .getResultList().toArray()));
        }
        return values.toString();
    }

    private void flushAndClear() {
        em.flush();
        em.clear();
    }

    private record History(Long scheduleId, Long slotId, Long requestId, Long swapId) {
    }
}
