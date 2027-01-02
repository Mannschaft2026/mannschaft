package com.mannschaft.app.event;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.admin.repository.FeatureFlagRepository;
import com.mannschaft.app.chat.ChannelType;
import com.mannschaft.app.chat.entity.ChatChannelEntity;
import com.mannschaft.app.chat.entity.ChatMessageEntity;
import com.mannschaft.app.chat.repository.ChatChannelRepository;
import com.mannschaft.app.chat.repository.ChatMessageRepository;
import com.mannschaft.app.event.entity.EventAttendanceMode;
import com.mannschaft.app.event.entity.EventDelegationEntity;
import com.mannschaft.app.event.entity.EventEntity;
import com.mannschaft.app.event.entity.EventGuestInviteTokenEntity;
import com.mannschaft.app.event.entity.EventRegistrationEntity;
import com.mannschaft.app.event.entity.EventRsvpResponseEntity;
import com.mannschaft.app.event.entity.EventTicketEntity;
import com.mannschaft.app.event.entity.EventTicketTypeEntity;
import com.mannschaft.app.event.entity.EventTimetableItemEntity;
import com.mannschaft.app.event.entity.EventVisibility;
import com.mannschaft.app.event.repository.EventDelegationRepository;
import com.mannschaft.app.event.repository.EventGuestInviteTokenRepository;
import com.mannschaft.app.event.repository.EventRegistrationRepository;
import com.mannschaft.app.event.repository.EventRepository;
import com.mannschaft.app.event.repository.EventRsvpResponseRepository;
import com.mannschaft.app.event.repository.EventTicketRepository;
import com.mannschaft.app.event.repository.EventTicketTypeRepository;
import com.mannschaft.app.event.repository.EventTimetableItemRepository;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.FeatureFlagTestSupport;
import com.mannschaft.app.support.test.MembershipTestHelper;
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
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.cache.CacheManager;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

/**
 * CMP-261229-2359（試練）: イベント API の SYSTEM_ADMIN 素通し撤去の受け入れテスト。
 *
 * <p>方針: docs/security/03_role_authority_model.md §3.6（SYSTEM_ADMIN は運用管理専用。チーム・組織に入らない）。
 * 所属を持たない SYSTEM_ADMIN は、イベントスコープ内のあらゆる経路で部外者と同一の応答（status・{@code error.code}・
 * {@code error.message}・本文）を受け、書き込み系では DB を一切動かさない。</p>
 *
 * <p>撤去対象の素通し（本番コード）:</p>
 * <ul>
 *   <li>{@code EventScopeAccessGuard#assertAdmin}・{@code #assertMember} の {@code isSystemAdmin} 短絡</li>
 *   <li>{@code EventDelegationController#isScopeAdmin} の {@code isSystemAdmin} 短絡
 *       （GET /events/{eventId}/delegations・POST /events/{eventId}/delegations/{id}/checkin）</li>
 * </ul>
 *
 * <p>SYSTEM_ADMIN の利用者には実運用の JWT と同じく {@code ROLE_SYSTEM_ADMIN} の authority も持たせる
 * （{@code SysAdminCommonBypassRemovalContractIT} と同じ形）。SYSTEM_ADMIN と所属ロールの兼任は作らない。</p>
 */
@AutoConfigureMockMvc(addFilters = false)
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261229-2359 イベント API の SYSTEM_ADMIN 素通し撤去 契約テスト（試練）")
class EventSysAdminBypassRemovalContractIT extends AbstractMySqlIntegrationTest {

    /** どのテーブルにも存在しない ID。 */
    private static final long MISSING_ID = 987_654_321L;
    private static final String CHANNEL_NAME = "SABYPASS 秘匿イベントチャンネル";
    private static final String MESSAGE_BODY = "SABYPASS 秘匿メッセージ本文";

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private EventRepository eventRepository;
    @Autowired private EventRsvpResponseRepository rsvpResponseRepository;
    @Autowired private EventGuestInviteTokenRepository inviteTokenRepository;
    @Autowired private EventTicketTypeRepository ticketTypeRepository;
    @Autowired private EventRegistrationRepository registrationRepository;
    @Autowired private EventTicketRepository ticketRepository;
    @Autowired private EventTimetableItemRepository timetableRepository;
    @Autowired private EventDelegationRepository delegationRepository;
    @Autowired private ChatChannelRepository chatChannelRepository;
    @Autowired private ChatMessageRepository chatMessageRepository;
    @Autowired private FeatureFlagRepository featureFlagRepository;
    @Autowired private CacheManager cacheManager;
    @Autowired private PlatformTransactionManager transactionManager;

    @PersistenceContext
    private EntityManager em;

    private final List<TeamOrgFixtureHelper.CommittedTeam> committedTeams = new ArrayList<>();
    private TeamOrgFixtureHelper.CommittedScope committedOrg;

    /** 非公開チーム（MEMBERS_AND_ABOVE）。 */
    private Long teamId;
    /** 公開チーム（PUBLIC。AC-9 の最も広い公開範囲の確認用）。 */
    private Long publicTeamId;
    private Long orgId;

    private Long adminId;
    private Long deputyId;
    private Long memberId;
    /** 既存 RSVP（ATTENDING）を持つメンバー。点呼・遅刻連絡の対象。 */
    private Long rsvpMemberId;
    private Long delegatorId;
    private Long delegateId;
    /** どこにも所属しない部外者。 */
    private Long outsiderId;
    /** どこにも所属しない SYSTEM_ADMIN（プラットフォームロールのみ）。 */
    private Long systemAdminId;

    /** 非公開チームのイベント（RSVP 方式・代理出席可）。 */
    private Long eventId;
    /** 組織のイベント。 */
    private Long orgEventId;
    /** 公開チームの PUBLIC イベント。 */
    private Long publicEventId;

    private Long ticketTypeId;
    private Long pendingRegistrationId;
    private Long approvedRegistrationId;
    private Long ticketId;
    private String ticketQrToken;
    private Long inviteTokenId;
    private Long timetableItemId;
    private UUID acceptedDelegationId;

    @BeforeEach
    void setUp() {
        teamId = commitTeam("SABYPASS 非公開チーム", "MEMBERS_AND_ABOVE");
        publicTeamId = commitTeam("SABYPASS 公開チーム", "PUBLIC");
        committedOrg = TeamOrgFixtureHelper.commitScope(transactionManager, em, ScopeType.ORGANIZATION,
                "SABYPASS 組織", "sabypass-org-" + UUID.randomUUID().toString().substring(0, 12));
        orgId = committedOrg.id();

        adminId = insertUser("sabypass-admin@example.com");
        deputyId = insertUser("sabypass-deputy@example.com");
        memberId = insertUser("sabypass-member@example.com");
        rsvpMemberId = insertUser("sabypass-rsvp-member@example.com");
        delegatorId = insertUser("sabypass-delegator@example.com");
        delegateId = insertUser("sabypass-delegate@example.com");
        outsiderId = insertUser("sabypass-outsider@example.com");
        systemAdminId = insertUser("sabypass-system-admin@example.com");

        MembershipTestHelper.insertMembership(em, adminId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, adminId, "ADMIN", teamId, null);
        // DEPUTY_ADMIN（管理を委任された副管理者）。イベントの管理判定は isAdminOrAbove（ADMIN / DEPUTY_ADMIN）で、
        // 個別 Permission は見ない（EventDelegationController#isScopeAdmin の注記）。
        MembershipTestHelper.insertMembership(em, deputyId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, deputyId, "DEPUTY_ADMIN", teamId, null);
        MembershipTestHelper.insertMembership(em, memberId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, rsvpMemberId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, delegatorId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, delegateId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, adminId, ScopeType.ORGANIZATION, orgId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, adminId, "ADMIN", null, orgId);
        // 運営アカウント: プラットフォームロールのみ。チーム・組織には所属させない（兼任は作らない）。
        MembershipTestHelper.insertUserRole(em, systemAdminId, "SYSTEM_ADMIN", null, null);
        // outsiderId はどこにも所属させない。

        eventId = eventRepository.save(EventEntity.builder()
                .scopeType(EventScopeType.TEAM).scopeId(teamId).slug("sabypass-event-" + shortId())
                .subtitle("SABYPASS 初期サブタイトル")
                .status(EventStatus.REGISTRATION_OPEN)
                .visibility(EventVisibility.MEMBERS_ONLY)
                .isApprovalRequired(false)
                .attendanceMode(EventAttendanceMode.RSVP)
                .maxCapacity(1000)
                .allowProxyAttendance(true)
                .isProxyAutoAccept(false)
                .createdBy(adminId)
                .build()).getId();
        orgEventId = eventRepository.save(EventEntity.builder()
                .scopeType(EventScopeType.ORGANIZATION).scopeId(orgId).slug("sabypass-org-event-" + shortId())
                .subtitle("SABYPASS 組織の初期サブタイトル")
                .status(EventStatus.REGISTRATION_OPEN)
                .visibility(EventVisibility.MEMBERS_ONLY)
                .isApprovalRequired(false)
                .attendanceMode(EventAttendanceMode.RSVP)
                .createdBy(adminId)
                .build()).getId();
        // AC-9: 最も広い公開範囲（EventVisibility.PUBLIC）のイベントを公開チームに置く
        publicEventId = eventRepository.save(EventEntity.builder()
                .scopeType(EventScopeType.TEAM).scopeId(publicTeamId).slug("sabypass-public-event-" + shortId())
                .status(EventStatus.PUBLISHED)
                .visibility(EventVisibility.PUBLIC)
                .isApprovalRequired(false)
                .createdBy(adminId)
                .build()).getId();

        rsvpResponseRepository.save(EventRsvpResponseEntity.builder()
                .eventId(eventId).userId(rsvpMemberId).response("ATTENDING").build());
        rsvpResponseRepository.save(EventRsvpResponseEntity.builder()
                .eventId(orgEventId).userId(adminId).response("ATTENDING").build());

        ticketTypeId = ticketTypeRepository.save(EventTicketTypeEntity.builder()
                .eventId(eventId).name("SABYPASS 一般")
                .price(BigDecimal.ZERO).currency("JPY").maxQuantity(100)
                .build()).getId();
        pendingRegistrationId = registrationRepository.save(EventRegistrationEntity.builder()
                .eventId(eventId).userId(memberId).ticketTypeId(ticketTypeId)
                .status(RegistrationStatus.PENDING).quantity(1)
                .build()).getId();
        approvedRegistrationId = registrationRepository.save(EventRegistrationEntity.builder()
                .eventId(eventId).userId(rsvpMemberId).ticketTypeId(ticketTypeId)
                .status(RegistrationStatus.APPROVED).quantity(1)
                .build()).getId();
        ticketQrToken = UUID.randomUUID().toString();
        ticketId = ticketRepository.save(EventTicketEntity.builder()
                .registrationId(approvedRegistrationId).eventId(eventId).ticketTypeId(ticketTypeId)
                .qrToken(ticketQrToken).ticketNumber("SABYPASS-0001")
                .status(TicketStatus.VALID)
                .build()).getId();
        inviteTokenId = inviteTokenRepository.save(EventGuestInviteTokenEntity.builder()
                .eventId(eventId)
                .tokenHash(UUID.randomUUID().toString().replace("-", "") + UUID.randomUUID().toString().replace("-", ""))
                .label("SABYPASS 招待").maxUses(10).createdBy(adminId)
                .build()).getId();
        timetableItemId = timetableRepository.save(EventTimetableItemEntity.builder()
                .eventId(eventId).title("SABYPASS 基調講演")
                .startAt(LocalDateTime.of(2026, 4, 1, 10, 0))
                .endAt(LocalDateTime.of(2026, 4, 1, 11, 0))
                .sortOrder(0)
                .build()).getId();
        acceptedDelegationId = delegationRepository.save(EventDelegationEntity.builder()
                .eventId(eventId).delegatorId(delegatorId).delegateId(delegateId).teamId(teamId)
                .status(EventDelegationStatus.ACCEPTED)
                .reason("SABYPASS 代理出席")
                .build()).getId();

        // 代理出席 API（EventDelegationController）は FEATURE_EXTENDED_SCOPE_ENABLED で閉じられている
        FeatureFlagTestSupport.enable(featureFlagRepository, cacheManager, "FEATURE_EXTENDED_SCOPE_ENABLED");

        em.flush();
        em.clear();
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        committedTeams.forEach(team -> team.rollbackAndDelete(transactionManager, em));
        if (committedOrg != null) {
            committedOrg.rollbackAndDelete(transactionManager, em);
        }
        // フラグ行は試験 TX と共に巻き戻る。有効のままのキャッシュを後続の試験へ残さない
        FeatureFlagTestSupport.clearFlagCaches(cacheManager);
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-1: イベント詳細
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-1: 非公開チームのイベント詳細を、所属の無い SYSTEM_ADMIN は部外者と同一の 403 COMMON_002 で拒否される")
    void ac1_チームのイベント詳細は部外者と同一() throws Exception {
        Outcome outcome = compare(() -> get("/api/v1/teams/{teamId}/events/{eventId}", teamId, eventId));
        outcome.assertSame(403, "COMMON_002");
    }

    @Test
    @DisplayName("AC-1: 組織のイベント詳細を、所属の無い SYSTEM_ADMIN は部外者と同一の 403 COMMON_002 で拒否される")
    void ac1_組織のイベント詳細は部外者と同一() throws Exception {
        Outcome outcome = compare(() -> get("/api/v1/organizations/{orgId}/events/{eventId}", orgId, orgEventId));
        outcome.assertSame(403, "COMMON_002");
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-2 / AC-10: イベント専用チャンネル
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-2: 生成済みのイベントチャンネルを、所属の無い SYSTEM_ADMIN は部外者と同一の 403 で拒否され、チャンネル名もメッセージ本文も受け取らない")
    void ac2_イベントチャンネルは部外者と同一で中身を返さない() throws Exception {
        Long channelId = chatChannelRepository.save(ChatChannelEntity.builder()
                .channelType(ChannelType.EVENT_CHAT)
                .teamId(teamId)
                .name(CHANNEL_NAME)
                .isPrivate(false)
                .sourceType("EVENT")
                .sourceId(eventId)
                .createdBy(adminId)
                .build()).getId();
        chatMessageRepository.save(ChatMessageEntity.builder()
                .channelId(channelId).senderId(adminId).body(MESSAGE_BODY).build());
        em.flush();
        em.clear();

        Outcome outcome = compare(() -> get("/api/v1/events/{eventId}/channel", eventId));

        outcome.assertSame(403, "COMMON_002");
        assertAll(
                () -> assertThat(outcome.sysAdminBody()).as("チャンネル名を返さない").doesNotContain(CHANNEL_NAME),
                () -> assertThat(outcome.sysAdminBody()).as("メッセージ本文を返さない").doesNotContain(MESSAGE_BODY));
        // 対照: 正当な在籍者にはチャンネルが見える（目印が本当に載る応答であること）
        setAuth(memberId);
        MockHttpServletResponse member = mockMvc.perform(get("/api/v1/events/{eventId}/channel", eventId))
                .andReturn().getResponse();
        assertThat(member.getStatus()).as("対照（在籍メンバー）").isEqualTo(200);
        assertThat(member.getContentAsString(StandardCharsets.UTF_8)).as("対照: チャンネル名が載る").contains(CHANNEL_NAME);
    }

    @Test
    @DisplayName("AC-10: チャンネル未生成のイベントでは、正当な在籍者の GET /channel は従来どおり 404")
    void ac10_チャンネル未生成なら在籍者は404() throws Exception {
        setAuth(memberId);
        MockHttpServletResponse response = mockMvc.perform(get("/api/v1/events/{eventId}/channel", eventId))
                .andReturn().getResponse();
        assertThat(response.getStatus()).isEqualTo(404);
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-3: 閲覧 API
    // ═════════════════════════════════════════════════════════════════════

    static Stream<Arguments> readCases() {
        return Stream.of(
                Arguments.of("GET", "/api/v1/events/{event}/checkins", null, 403, "COMMON_002"),
                Arguments.of("GET", "/api/v1/events/{event}/checkins/count", null, 403, "COMMON_002"),
                Arguments.of("GET", "/api/v1/events/{event}/registrations", null, 403, "COMMON_002"),
                Arguments.of("GET", "/api/v1/events/{event}/registrations/{registration}", null, 403, "COMMON_002"),
                Arguments.of("GET", "/api/v1/events/{event}/tickets", null, 403, "COMMON_002"),
                Arguments.of("GET", "/api/v1/events/{event}/tickets/{ticket}", null, 403, "COMMON_002"),
                Arguments.of("GET", "/api/v1/events/{event}/tickets/by-qr?qrToken={qr}", null, 403, "COMMON_002"),
                Arguments.of("GET", "/api/v1/events/{event}/ticket-types", null, 403, "COMMON_002"),
                Arguments.of("GET", "/api/v1/events/{event}/ticket-types/{ticketType}", null, 403, "COMMON_002"),
                Arguments.of("GET", "/api/v1/events/{event}/timetable", null, 403, "COMMON_002"),
                Arguments.of("GET", "/api/v1/teams/{team}/events/{event}/rsvp-responses", null, 403, "COMMON_002"),
                Arguments.of("GET", "/api/v1/teams/{team}/events/{event}/rsvp-responses/summary", null, 403,
                        "COMMON_002"),
                Arguments.of("GET", "/api/v1/organizations/{org}/events/{orgEvent}/rsvp-responses", null, 403,
                        "COMMON_002"),
                Arguments.of("GET", "/api/v1/organizations/{org}/events/{orgEvent}/rsvp-responses/summary", null, 403,
                        "COMMON_002"),
                Arguments.of("GET", "/api/v1/teams/{team}/events/{event}/dismissal/status", null, 403, "COMMON_002"),
                Arguments.of("GET", "/api/v1/teams/{team}/events/{event}/roll-call/candidates", null, 403,
                        "COMMON_002"),
                Arguments.of("GET", "/api/v1/teams/{team}/events/{event}/roll-call/sessions", null, 403, "COMMON_002"),
                Arguments.of("GET", "/api/v1/teams/{team}/events/{event}/advance-notices", null, 403, "COMMON_002"),
                Arguments.of("GET", "/api/v1/events/{event}/invite-tokens", null, 403, "COMMON_002"));
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("readCases")
    @DisplayName("AC-3: 閲覧 API を、所属の無い SYSTEM_ADMIN は部外者と同一応答（status・code・message・本文）で拒否される")
    void ac3_閲覧APIは部外者と同一(String method, String path, String bodyKey, int expectedStatus, String expectedCode)
            throws Exception {
        Outcome outcome = compare(() -> build(method, path, bodyKey));
        outcome.assertSame(expectedStatus, expectedCode);
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-4: 管理の書き込み API
    // ═════════════════════════════════════════════════════════════════════

    static Stream<Arguments> adminWriteCases() {
        return Stream.of(
                Arguments.of("PATCH", "/api/v1/teams/{team}/events/{event}", "eventUpdate", 403, "COMMON_002"),
                Arguments.of("DELETE", "/api/v1/teams/{team}/events/{event}", null, 403, "COMMON_002"),
                Arguments.of("POST", "/api/v1/teams/{team}/events/{event}/publish", null, 403, "COMMON_002"),
                Arguments.of("POST", "/api/v1/teams/{team}/events/{event}/open-registration", null, 403, "COMMON_002"),
                Arguments.of("POST", "/api/v1/teams/{team}/events/{event}/close-registration", null, 403,
                        "COMMON_002"),
                Arguments.of("POST", "/api/v1/teams/{team}/events/{event}/cancel", null, 403, "COMMON_002"),
                Arguments.of("PATCH", "/api/v1/organizations/{org}/events/{orgEvent}", "eventUpdate", 403,
                        "COMMON_002"),
                Arguments.of("DELETE", "/api/v1/organizations/{org}/events/{orgEvent}", null, 403, "COMMON_002"),
                Arguments.of("POST", "/api/v1/events/{event}/invite-tokens", "inviteToken", 403, "COMMON_002"),
                Arguments.of("POST", "/api/v1/events/{event}/invite-tokens/{inviteToken}/deactivate", null, 403,
                        "COMMON_002"),
                Arguments.of("POST", "/api/v1/events/{event}/ticket-types", "ticketTypeCreate", 403, "COMMON_002"),
                Arguments.of("PATCH", "/api/v1/events/{event}/ticket-types/{ticketType}", "ticketTypeUpdate", 403,
                        "COMMON_002"),
                Arguments.of("POST", "/api/v1/events/{event}/tickets/{ticket}/cancel", null, 403, "COMMON_002"),
                Arguments.of("POST", "/api/v1/events/{event}/timetable", "timetableCreate", 403, "COMMON_002"),
                Arguments.of("PATCH", "/api/v1/events/{event}/timetable/{timetableItem}", "timetableUpdate", 403,
                        "COMMON_002"),
                Arguments.of("DELETE", "/api/v1/events/{event}/timetable/{timetableItem}", null, 403, "COMMON_002"),
                Arguments.of("PUT", "/api/v1/events/{event}/timetable/reorder", "timetableReorder", 403, "COMMON_002"),
                Arguments.of("POST", "/api/v1/teams/{team}/events/{event}/roll-call", "rollCall", 403, "COMMON_002"),
                Arguments.of("PATCH", "/api/v1/teams/{team}/events/{event}/roll-call/{rsvpMember}", "rollCallEntry",
                        403, "COMMON_002"),
                Arguments.of("POST", "/api/v1/teams/{team}/events/{event}/dismissal", "dismissal", 403, "COMMON_002"),
                Arguments.of("POST", "/api/v1/events/{event}/registrations/{registration}/approve", null, 403,
                        "COMMON_002"),
                Arguments.of("POST", "/api/v1/events/{event}/registrations/{registration}/reject", null, 403,
                        "COMMON_002"),
                Arguments.of("POST", "/api/v1/events/checkin", "staffCheckin", 403, "COMMON_002"));
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("adminWriteCases")
    @DisplayName("AC-4: 管理の書き込み API を、所属の無い SYSTEM_ADMIN は部外者と同一応答で拒否され、イベント配下のテーブルは件数・状態とも不変")
    void ac4_管理の書き込みは部外者と同一でDB不変(String method, String path, String bodyKey, int expectedStatus,
            String expectedCode) throws Exception {
        Outcome outcome = compare(() -> build(method, path, bodyKey));
        outcome.assertSame(expectedStatus, expectedCode);
        outcome.assertStateUnchanged();
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-5: 在籍者向けの書き込み API
    // ═════════════════════════════════════════════════════════════════════

    static Stream<Arguments> memberWriteCases() {
        return Stream.of(
                Arguments.of("POST", "/api/v1/events/{event}/registrations", "registration", 403, "COMMON_002"),
                Arguments.of("POST", "/api/v1/teams/{team}/events/{event}/rsvp-responses", "rsvp", 403, "COMMON_002"),
                Arguments.of("PUT", "/api/v1/teams/{team}/events/{event}/rsvp-responses/me", "rsvp", 403,
                        "COMMON_002"),
                Arguments.of("POST", "/api/v1/organizations/{org}/events/{orgEvent}/rsvp-responses", "rsvp", 403,
                        "COMMON_002"),
                Arguments.of("PUT", "/api/v1/organizations/{org}/events/{orgEvent}/rsvp-responses/me", "rsvp", 403,
                        "COMMON_002"),
                Arguments.of("POST", "/api/v1/teams/{team}/events/{event}/rsvp-responses/late-notice", "lateNotice",
                        403, "COMMON_002"),
                Arguments.of("POST", "/api/v1/teams/{team}/events/{event}/rsvp-responses/absence-notice",
                        "absenceNotice", 403, "COMMON_002"));
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("memberWriteCases")
    @DisplayName("AC-5: 在籍者向けの書き込み API を、所属の無い SYSTEM_ADMIN は部外者と同一応答で拒否され、行は作られない")
    void ac5_在籍者向けの書き込みは部外者と同一で行を作らない(String method, String path, String bodyKey,
            int expectedStatus, String expectedCode) throws Exception {
        Outcome outcome = compare(() -> build(method, path, bodyKey));
        outcome.assertSame(expectedStatus, expectedCode);
        outcome.assertStateUnchanged();
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-6: 代理出席（EventDelegationController#isScopeAdmin）
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-6: 代理一覧（ADMIN 向け）を、所属の無い SYSTEM_ADMIN は部外者と同一の 403 COMMON_002 で拒否される")
    void ac6_代理一覧は部外者と同一() throws Exception {
        Outcome outcome = compare(() -> get("/api/v1/events/{eventId}/delegations", eventId));
        outcome.assertSame(403, "COMMON_002");
    }

    @Test
    @DisplayName("AC-6: 代理チェックインを、所属の無い SYSTEM_ADMIN は管理者扱いされず部外者と同一の拒否（403 EVENT_043）を受け、チェックイン行は作られない")
    void ac6_代理チェックインは部外者と同一でDB不変() throws Exception {
        Outcome outcome = compare(() -> build("POST",
                "/api/v1/events/{event}/delegations/{delegation}/checkin", null));
        // 部外者は管理者でも代理人でもないため、サービスの権限判定（DELEGATION_CHECKIN_FORBIDDEN）で拒否される
        outcome.assertSame(403, "EVENT_043");
        outcome.assertStateUnchanged();
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-7: 不在の eventId
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-7: 不在の eventId — TEAM スコープは部外者と同じ 403 COMMON_002（閲覧上限の拒否がイベントの存在確認より先）")
    void ac7_チームの不在イベントは部外者と同じ403() throws Exception {
        Outcome outcome = compare(() -> get("/api/v1/teams/{teamId}/events/{eventId}", teamId, MISSING_ID));
        outcome.assertSame(403, "COMMON_002");
    }

    @Test
    @DisplayName("AC-7: 不在の eventId — ORGANIZATION スコープは部外者と同じ 404 EVENT_001（存在・帰属の確認が在籍より先）")
    void ac7_組織の不在イベントは部外者と同じ404() throws Exception {
        Outcome outcome = compare(() -> get("/api/v1/organizations/{orgId}/events/{eventId}", orgId, MISSING_ID));
        outcome.assertSame(404, "EVENT_001");
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-8: 通常アカウントの回帰
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-8: 一般メンバーはイベント詳細・閲覧 API が 200、管理の書き込み（イベント更新・代理一覧）は 403 COMMON_002")
    void ac8_一般メンバーは閲覧200管理403() throws Exception {
        setAuth(memberId);
        assertThat(perform(get("/api/v1/teams/{teamId}/events/{eventId}", teamId, eventId)).getStatus())
                .as("詳細").isEqualTo(200);
        setAuth(memberId);
        assertThat(perform(get("/api/v1/events/{eventId}/timetable", eventId)).getStatus())
                .as("タイムテーブル").isEqualTo(200);
        setAuth(memberId);
        JsonNode update = summarize(perform(build("PATCH", "/api/v1/teams/{team}/events/{event}", "eventUpdate")));
        assertThat(update.path("status").asInt()).as("イベント更新").isEqualTo(403);
        assertThat(update.path("code").asText()).as("イベント更新の code").isEqualTo("COMMON_002");
        setAuth(memberId);
        JsonNode delegations = summarize(perform(get("/api/v1/events/{eventId}/delegations", eventId)));
        assertThat(delegations.path("status").asInt()).as("代理一覧").isEqualTo(403);
        assertThat(delegations.path("code").asText()).as("代理一覧の code").isEqualTo("COMMON_002");
    }

    @Test
    @DisplayName("AC-8: DEPUTY_ADMIN と ADMIN はイベント更新・招待トークン一覧・代理一覧が成功する")
    void ac8_副管理者と管理者は管理が成功する() throws Exception {
        for (Long actor : List.of(deputyId, adminId)) {
            setAuth(actor);
            assertThat(perform(patch("/api/v1/teams/{teamId}/events/{eventId}", teamId, eventId)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(json(body("eventUpdate")))).getStatus())
                    .as("%s イベント更新", actor).isEqualTo(200);
            setAuth(actor);
            assertThat(perform(get("/api/v1/events/{eventId}/invite-tokens", eventId)).getStatus())
                    .as("%s 招待トークン一覧", actor).isEqualTo(200);
            setAuth(actor);
            assertThat(perform(get("/api/v1/events/{eventId}/delegations", eventId)).getStatus())
                    .as("%s 代理一覧", actor).isEqualTo(200);
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-9: 公開範囲の広いイベント
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-9: 公開チームの PUBLIC イベントでも、所属の無い SYSTEM_ADMIN の詳細・タイムテーブル取得は部外者と同一応答")
    void ac9_公開範囲の広いイベントでも部外者と同一() throws Exception {
        Outcome detail = compare(() -> get("/api/v1/teams/{teamId}/events/{eventId}", publicTeamId, publicEventId));
        detail.assertSame(403, "COMMON_002");
        Outcome timetable = compare(() -> get("/api/v1/events/{eventId}/timetable", publicEventId));
        timetable.assertSame(403, "COMMON_002");
    }

    // ═════════════════════════════════════════════════════════════════════
    // 比較器
    // ═════════════════════════════════════════════════════════════════════

    @FunctionalInterface
    private interface RequestFactory {
        MockHttpServletRequestBuilder create() throws Exception;
    }

    /** SYSTEM_ADMIN と部外者の応答・前後の DB 状態。 */
    private record Outcome(JsonNode sysAdmin, JsonNode outsider, JsonNode sysAdminBodyJson, JsonNode outsiderBodyJson,
                           String sysAdminBody, String before, String afterSysAdmin, String afterOutsider) {

        void assertSame(int expectedStatus, String expectedCode) {
            assertAll(
                    () -> assertThat(sysAdmin).as("SYSTEM_ADMIN と部外者の応答要約（status・code・message）")
                            .isEqualTo(outsider),
                    () -> assertThat(sysAdminBodyJson).as("SYSTEM_ADMIN と部外者の本文").isEqualTo(outsiderBodyJson),
                    () -> assertThat(outsider.path("status").asInt()).as("部外者の status").isEqualTo(expectedStatus),
                    () -> assertThat(outsider.path("code").asText(null)).as("部外者の error.code")
                            .isEqualTo(expectedCode));
        }

        void assertStateUnchanged() {
            assertAll(
                    () -> assertThat(afterSysAdmin).as("SYSTEM_ADMIN の操作後もイベント配下は不変").isEqualTo(before),
                    () -> assertThat(afterOutsider).as("部外者の操作後もイベント配下は不変").isEqualTo(before));
        }
    }

    private Outcome compare(RequestFactory factory) throws Exception {
        String before = state();
        setSystemAdminAuth();
        MockHttpServletResponse sysAdminResponse = perform(factory.create());
        String afterSysAdmin = state();
        setAuth(outsiderId);
        MockHttpServletResponse outsiderResponse = perform(factory.create());
        String afterOutsider = state();
        return new Outcome(summarize(sysAdminResponse), summarize(outsiderResponse),
                bodyJson(sysAdminResponse), bodyJson(outsiderResponse),
                sysAdminResponse.getContentAsString(StandardCharsets.UTF_8), before, afterSysAdmin, afterOutsider);
    }

    private MockHttpServletResponse perform(MockHttpServletRequestBuilder builder) throws Exception {
        return mockMvc.perform(builder).andReturn().getResponse();
    }

    private JsonNode summarize(MockHttpServletResponse response) throws Exception {
        JsonNode root = bodyJson(response);
        var node = objectMapper.createObjectNode();
        node.put("status", response.getStatus());
        node.put("code", root.path("error").path("code").asText(null));
        node.put("message", root.path("error").path("message").asText(null));
        return node;
    }

    private JsonNode bodyJson(MockHttpServletResponse response) throws Exception {
        String body = response.getContentAsString(StandardCharsets.UTF_8);
        return body.isBlank() ? objectMapper.createObjectNode() : objectMapper.readTree(body);
    }

    /**
     * 対象イベント（チーム・組織）配下の行の件数と状態を 1 本の文字列に畳む。書き込み系の拒否で何も動かないことの判定に使う。
     */
    private String state() {
        em.flush();
        em.clear();
        List<Long> ids = List.of(eventId, orgEventId);
        StringBuilder sb = new StringBuilder();
        sb.append("events=").append(rows("SELECT CONCAT_WS('|', id, status, COALESCE(subtitle, ''), "
                + "COALESCE(deleted_at, ''), COALESCE(dismissal_notification_sent_at, ''), version) "
                + "FROM events WHERE id IN (:ids) ORDER BY id", ids));
        sb.append("\ninviteTokens=").append(rows("SELECT CONCAT_WS('|', id, is_active, used_count) "
                + "FROM event_guest_invite_tokens WHERE event_id IN (:ids) ORDER BY id", ids));
        sb.append("\nticketTypes=").append(rows("SELECT CONCAT_WS('|', id, name, is_active, issued_count) "
                + "FROM event_ticket_types WHERE event_id IN (:ids) ORDER BY id", ids));
        sb.append("\ntickets=").append(rows("SELECT CONCAT_WS('|', id, status, COALESCE(used_at, ''), "
                + "COALESCE(cancelled_at, '')) FROM event_tickets WHERE event_id IN (:ids) ORDER BY id", ids));
        sb.append("\ntimetable=").append(rows("SELECT CONCAT_WS('|', id, title, sort_order) "
                + "FROM event_timetable_items WHERE event_id IN (:ids) ORDER BY id", ids));
        sb.append("\nregistrations=").append(rows("SELECT CONCAT_WS('|', id, status, COALESCE(user_id, '')) "
                + "FROM event_registrations WHERE event_id IN (:ids) ORDER BY id", ids));
        sb.append("\ncheckins=").append(rows("SELECT CONCAT_WS('|', id, checkin_type, "
                + "COALESCE(roll_call_user_id, ''), COALESCE(roll_call_session_id, '')) "
                + "FROM event_checkins WHERE event_id IN (:ids) ORDER BY id", ids));
        sb.append("\nrsvp=").append(rows("SELECT CONCAT_WS('|', event_id, user_id, response, "
                + "COALESCE(expected_arrival_minutes_late, ''), COALESCE(advance_absence_reason, '')) "
                + "FROM event_rsvp_responses WHERE event_id IN (:ids) ORDER BY event_id, user_id", ids));
        sb.append("\ndelegations=").append(rows("SELECT CONCAT_WS('|', delegator_id, delegate_id, status) "
                + "FROM event_delegations WHERE event_id IN (:ids) ORDER BY delegator_id", ids));
        return sb.toString();
    }

    private List<String> rows(String sql, List<Long> ids) {
        @SuppressWarnings("unchecked")
        List<Object> result = em.createNativeQuery(sql).setParameter("ids", ids).getResultList();
        return result.stream().map(String::valueOf).toList();
    }

    // ═════════════════════════════════════════════════════════════════════
    // リクエストの組み立て
    // ═════════════════════════════════════════════════════════════════════

    private MockHttpServletRequestBuilder build(String method, String template, String bodyKey) throws Exception {
        String path = template
                .replace("{team}", String.valueOf(teamId))
                .replace("{org}", String.valueOf(orgId))
                .replace("{orgEvent}", String.valueOf(orgEventId))
                .replace("{event}", String.valueOf(eventId))
                .replace("{registration}", String.valueOf(pendingRegistrationId))
                .replace("{ticketType}", String.valueOf(ticketTypeId))
                .replace("{ticket}", String.valueOf(ticketId))
                .replace("{qr}", ticketQrToken)
                .replace("{inviteToken}", String.valueOf(inviteTokenId))
                .replace("{timetableItem}", String.valueOf(timetableItemId))
                .replace("{rsvpMember}", String.valueOf(rsvpMemberId))
                .replace("{delegation}", acceptedDelegationId.toString());
        MockHttpServletRequestBuilder builder = request(HttpMethod.valueOf(method), path);
        if (bodyKey != null) {
            builder.contentType(MediaType.APPLICATION_JSON).content(json(body(bodyKey)));
        }
        return builder;
    }

    private Map<String, Object> body(String key) {
        Map<String, Object> body = new LinkedHashMap<>();
        switch (key) {
            case "eventUpdate" -> body.put("subtitle", "SABYPASS 書き換え");
            case "inviteToken" -> {
                body.put("label", "SABYPASS 新規招待");
                body.put("maxUses", 5);
            }
            case "ticketTypeCreate" -> {
                body.put("name", "SABYPASS 新規チケット");
                body.put("price", 1000);
                body.put("currency", "JPY");
            }
            case "ticketTypeUpdate" -> body.put("name", "SABYPASS 更新チケット");
            case "timetableCreate" -> body.put("title", "SABYPASS 新規セッション");
            case "timetableUpdate" -> body.put("title", "SABYPASS 更新セッション");
            case "timetableReorder" -> body.put("itemIds", List.of(timetableItemId));
            case "rollCall" -> {
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("userId", rsvpMemberId);
                entry.put("status", "PRESENT");
                body.put("rollCallSessionId", "SABYPASS-SESSION-1");
                body.put("entries", List.of(entry));
                body.put("notifyGuardiansImmediately", false);
            }
            case "rollCallEntry" -> {
                body.put("userId", rsvpMemberId);
                body.put("status", "ABSENT");
            }
            case "dismissal" -> {
                // DismissalRequest は全項目任意（既存の契約 IT と同じく空の本文）
            }
            case "staffCheckin" -> body.put("qrToken", ticketQrToken);
            case "registration" -> {
                body.put("ticketTypeId", ticketTypeId);
                body.put("quantity", 1);
            }
            case "rsvp" -> body.put("response", "ATTENDING");
            case "lateNotice" -> {
                body.put("userId", rsvpMemberId);
                body.put("expectedArrivalMinutesLate", 15);
            }
            case "absenceNotice" -> {
                body.put("userId", rsvpMemberId);
                body.put("absenceReason", "SICK");
            }
            default -> throw new IllegalArgumentException("未知の本文キー: " + key);
        }
        return body;
    }

    private String json(Object value) throws Exception {
        return objectMapper.writeValueAsString(value);
    }

    // ═════════════════════════════════════════════════════════════════════
    // ヘルパー
    // ═════════════════════════════════════════════════════════════════════

    private void setAuth(Long userId) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(userId.toString(), null, List.of()));
    }

    /** 実運用の JWT と同じく ROLE_SYSTEM_ADMIN の authority を持たせる。 */
    private void setSystemAdminAuth() {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(systemAdminId.toString(), null,
                        List.of(new SimpleGrantedAuthority("ROLE_SYSTEM_ADMIN"))));
    }

    /** 親チームを確定させる（公開範囲も確定させてから試験 TX に入る。後始末は rollbackAndDelete）。 */
    private Long commitTeam(String name, String visibility) {
        String slug = "sabypass-" + UUID.randomUUID().toString().substring(0, 18);
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        Long id = tx.execute(status -> {
            Long created = TeamOrgFixtureHelper.insertTeam(em, name, slug);
            em.createNativeQuery("UPDATE teams SET visibility = :v WHERE id = :id")
                    .setParameter("v", visibility).setParameter("id", created).executeUpdate();
            return created;
        });
        committedTeams.add(new TeamOrgFixtureHelper.CommittedTeam(id, slug));
        return id;
    }

    private static String shortId() {
        return UUID.randomUUID().toString().substring(0, 12);
    }

    private Long insertUser(String email) {
        var emailColumns = MembershipTestHelper.userEmailColumns(em, email);
        em.createNativeQuery(
                        "INSERT INTO users ("
                                + "email_ciphertext, email_lookup, last_name, first_name, display_name, status, "
                                + "is_searchable, handle_searchable, contact_approval_required, "
                                + "online_visibility, dm_receive_from, encryption_key_version, "
                                + "locale, timezone, reporting_restricted, follow_list_visibility, "
                                + "care_notification_enabled, offline_only, "
                                + "created_at, updated_at) "
                                + "VALUES (:email, :emailLookup, 'SABYPASS', 'テスト', 'SABYPASS テスト', 'ACTIVE', "
                                + "1, 1, 1, "
                                + "'NOBODY', 'ANYONE', 1, "
                                + "'ja', 'Asia/Tokyo', 0, 'PUBLIC', "
                                + "1, 0, "
                                + "NOW(), NOW())")
                .setParameter("email", emailColumns.ciphertext())
                .setParameter("emailLookup", emailColumns.lookup())
                .executeUpdate();
        return MembershipTestHelper.findUserIdByEmail(em, email);
    }
}
