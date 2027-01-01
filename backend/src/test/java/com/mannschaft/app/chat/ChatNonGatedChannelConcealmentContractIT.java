package com.mannschaft.app.chat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mannschaft.app.chat.dto.ChannelResponse;
import com.mannschaft.app.chat.entity.ChatChannelEntity;
import com.mannschaft.app.chat.entity.ChatChannelMemberEntity;
import com.mannschaft.app.chat.entity.ChatMessageEntity;
import com.mannschaft.app.chat.repository.ChatChannelMemberRepository;
import com.mannschaft.app.chat.repository.ChatChannelRepository;
import com.mannschaft.app.chat.repository.ChatMessageRepository;
import com.mannschaft.app.chat.service.ChatChannelFacade;
import com.mannschaft.app.chat.service.ChatChannelListingService;
import com.mannschaft.app.common.visibility.perf.SqlIntentCounter;
import com.mannschaft.app.dashboard.service.ScopeWidgetSummaryService;
import com.mannschaft.app.event.EventScopeType;
import com.mannschaft.app.event.EventStatus;
import com.mannschaft.app.event.entity.EventEntity;
import com.mannschaft.app.event.entity.EventVisibility;
import com.mannschaft.app.event.repository.EventRepository;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.ScopeLifecycleRaceTestSupport;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import com.mannschaft.app.tournament.ContactSpaceScopeType;
import com.mannschaft.app.tournament.TournamentFormat;
import com.mannschaft.app.tournament.entity.TournamentDivisionEntity;
import com.mannschaft.app.tournament.entity.TournamentEntity;
import com.mannschaft.app.tournament.repository.TournamentDivisionRepository;
import com.mannschaft.app.tournament.repository.TournamentRepository;
import com.mannschaft.app.village.entity.enums.VillageBulletinVisibility;
import com.mannschaft.app.village.entity.enums.VillageJoinPolicy;
import com.mannschaft.app.village.entity.enums.VillageRole;
import com.mannschaft.app.village.entity.enums.VillageSubjectType;
import com.mannschaft.app.village.entity.enums.VillageType;
import com.mannschaft.app.village.entity.enums.VillageVisibility;
import com.mannschaft.app.village.entity.VillageEntity;
import com.mannschaft.app.village.entity.VillageMembershipEntity;
import com.mannschaft.app.village.repository.VillageMembershipRepository;
import com.mannschaft.app.village.repository.VillageRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.transaction.TestTransaction;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongFunction;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * CMP-261230-0000: メンバー行で判定しない種別（イベント・村ロビー・大会チャット）の自己参加と、
 * 不正なメンバー行だけを根拠にした表示・操作を塞ぐ契約テスト。
 *
 * <p>受け入れ条件 AC-1〜AC-12。越境（閲覧できない人）の応答は、不在 ID の応答と status・本文
 * （時刻等の可変項目を除く）まで一致させる。</p>
 */
@AutoConfigureMockMvc(addFilters = false)
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("chat 非メンバーシップ制チャンネルの参加・表示の秘匿（CMP-261230-0000）")
class ChatNonGatedChannelConcealmentContractIT extends AbstractMySqlIntegrationTest {

    private static final long MISSING_ID = 987_654_321L;

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private ChatChannelRepository channelRepository;
    @Autowired private ChatChannelMemberRepository memberRepository;
    @Autowired private ChatMessageRepository messageRepository;
    @Autowired private ChatChannelFacade channelFacade;
    @Autowired private ChatChannelListingService listingService;
    @Autowired private ScopeWidgetSummaryService summaryService;
    @Autowired private EventRepository eventRepository;
    @Autowired private VillageRepository villageRepository;
    @Autowired private VillageMembershipRepository villageMembershipRepository;
    @Autowired private TournamentRepository tournamentRepository;
    @Autowired private TournamentDivisionRepository divisionRepository;
    @Autowired private PlatformTransactionManager transactionManager;
    @PersistenceContext private EntityManager em;

    private TeamOrgFixtureHelper.CommittedTeam publicTeam;
    private TeamOrgFixtureHelper.CommittedTeam privateTeam;
    private Long orgId;
    private String orgSlug;

    private Long teamMemberId;
    private Long orgMemberId;
    private Long supporterId;
    private Long villagerId;
    private Long organizerAdminId;
    private Long outsiderId;
    private Long systemAdminId;

    private Long orgEventChatId;
    private Long publicTeamEventChatId;
    private Long privateTeamEventChatId;
    private Long villageLobbyId;
    private Long tournamentChatId;
    private Long divisionChatId;
    private UUID villageId;

    @BeforeEach
    void setUp() {
        publicTeam = TeamOrgFixtureHelper.commitTeam(transactionManager, em, "秘匿公開チーム");
        privateTeam = TeamOrgFixtureHelper.commitTeam(transactionManager, em, "秘匿非公開チーム");
        orgSlug = "cmp230-" + UUID.randomUUID().toString().substring(0, 18);
        TransactionTemplate requiresNew = new TransactionTemplate(transactionManager);
        requiresNew.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        orgId = requiresNew.execute(s -> TeamOrgFixtureHelper.insertOrganization(em, "秘匿組織", orgSlug));
        em.createNativeQuery("UPDATE teams SET visibility = 'MEMBERS_AND_ABOVE' WHERE id = :id")
                .setParameter("id", privateTeam.id()).executeUpdate();

        teamMemberId = insertUser("cmp230-team-member");
        orgMemberId = insertUser("cmp230-org-member");
        supporterId = insertUser("cmp230-supporter");
        villagerId = insertUser("cmp230-villager");
        organizerAdminId = insertUser("cmp230-organizer");
        outsiderId = insertUser("cmp230-outsider");
        systemAdminId = insertUser("cmp230-sysadmin");
        MembershipTestHelper.insertUserRole(em, systemAdminId, "SYSTEM_ADMIN", null, null);
        MembershipTestHelper.insertMembership(em, teamMemberId, ScopeType.TEAM, publicTeam.id(), RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, teamMemberId, ScopeType.TEAM, privateTeam.id(), RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, supporterId, ScopeType.TEAM, publicTeam.id(), RoleKind.SUPPORTER);
        MembershipTestHelper.insertMembership(em, supporterId, ScopeType.TEAM, privateTeam.id(), RoleKind.SUPPORTER);
        MembershipTestHelper.insertMembership(em, orgMemberId, ScopeType.ORGANIZATION, orgId, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, organizerAdminId, ScopeType.ORGANIZATION, orgId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, organizerAdminId, "ADMIN", null, orgId);

        orgEventChatId = saveEventChat(EventScopeType.ORGANIZATION, orgId, "組織イベント秘匿");
        publicTeamEventChatId = saveEventChat(EventScopeType.TEAM, publicTeam.id(), "公開チームイベント秘匿");
        privateTeamEventChatId = saveEventChat(EventScopeType.TEAM, privateTeam.id(), "非公開チームイベント秘匿");
        setUpVillage();
        setUpTournament();
        em.flush();
        em.clear();
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        if (publicTeam != null) {
            publicTeam.rollbackAndDelete(transactionManager, em);
        }
        if (privateTeam != null) {
            privateTeam.rollbackAndDelete(transactionManager, em);
        }
        if (orgId != null) {
            new TransactionTemplate(transactionManager).executeWithoutResult(s -> {
                ScopeLifecycleRaceTestSupport.deleteOwnedLockIfPresent(em, "ORGANIZATION", orgId);
                em.createNativeQuery("DELETE FROM organizations WHERE id = :id AND slug = :slug")
                        .setParameter("id", orgId).setParameter("slug", orgSlug).executeUpdate();
            });
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 自己参加
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-1: 部外者は組織・公開チーム・非公開チームのイベントチャットに参加できず、不在と同一の404で行も残らない")
    void ac1_部外者はイベントチャットに参加できない() throws Exception {
        for (Long channelId : List.of(orgEventChatId, publicTeamEventChatId, privateTeamEventChatId)) {
            assertJoinConcealed(outsiderId, channelId);
        }
    }

    @Test
    @DisplayName("AC-2: 所属の無いSYSTEM_ADMINも同一の404で行が残らない")
    void ac2_SYSTEM_ADMINも参加できない() throws Exception {
        for (Long channelId : List.of(orgEventChatId, publicTeamEventChatId, privateTeamEventChatId,
                villageLobbyId, tournamentChatId, divisionChatId)) {
            assertJoinConcealed(systemAdminId, channelId);
        }
    }

    @Test
    @DisplayName("AC-3: 村ロビー（非村民）と非公開の大会・部門チャット（閲覧権なし）の参加も同一の404")
    void ac3_村ロビーと大会チャットも参加できない() throws Exception {
        for (Long channelId : List.of(villageLobbyId, tournamentChatId, divisionChatId)) {
            assertJoinConcealed(outsiderId, channelId);
        }
    }

    @Test
    @DisplayName("AC-4: 閲覧できる人の参加は従来どおり201で行ができ、2回目はALREADY_MEMBER")
    void ac4_閲覧できる人は参加できる() throws Exception {
        record Case(Long userId, Long channelId) {
        }
        for (Case c : List.of(new Case(teamMemberId, publicTeamEventChatId),
                new Case(teamMemberId, privateTeamEventChatId),
                new Case(orgMemberId, orgEventChatId),
                new Case(villagerId, villageLobbyId),
                new Case(organizerAdminId, tournamentChatId),
                new Case(organizerAdminId, divisionChatId))) {
            JsonNode first = perform(c.userId(), post("/api/v1/chat/channels/{id}/join", c.channelId()));
            assertThat(first.path("status").asInt()).as("channel %s: %s", c.channelId(), first).isEqualTo(201);
            assertThat(memberRepository.existsByChannelIdAndUserId(c.channelId(), c.userId())).isTrue();
            JsonNode second = perform(c.userId(), post("/api/v1/chat/channels/{id}/join", c.channelId()));
            assertThat(second.path("body").path("error").path("code").asText()).isEqualTo("CHAT_004");
        }
    }

    @Test
    @DisplayName("AC-5: 非公開チームの在籍サポーターの参加も同一の404")
    void ac5_親チーム上限を越える在籍サポーターは参加できない() throws Exception {
        assertJoinConcealed(supporterId, privateTeamEventChatId);
    }

    // ═════════════════════════════════════════════════════════════════════
    // 不正な行・残留行
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-6: 不正な行を持つ部外者には、一覧・ハブ・未読合計・要約に名前・本文・件数が出ない")
    void ac6_不正な行を持つ部外者には出ない() throws Exception {
        for (Long channelId : nonGatedChannelIds()) {
            saveMember(channelId, outsiderId, ChannelMemberRole.MEMBER);
        }
        assertHidden(outsiderId, nonGatedChannelIds());
    }

    @Test
    @DisplayName("AC-6: 不正な行を持つ部外者の掲示板移行は不在メッセージと同一")
    void ac6_掲示板移行は不在と同一() throws Exception {
        Long messageId = messageRepository.save(ChatMessageEntity.builder()
                .channelId(publicTeamEventChatId).senderId(teamMemberId).body("移行元の本文").build()).getId();
        saveMember(publicTeamEventChatId, outsiderId, ChannelMemberRole.MEMBER);
        LongFunction<MockHttpServletRequestBuilder> request = id -> post("/api/v1/chat/messages/{id}/migrate-to-board", id)
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .content("{\"boardScopeId\":" + publicTeam.id()
                        + ",\"scopeType\":\"TEAM\",\"categoryId\":1,\"title\":\"移行\"}");
        JsonNode hidden = perform(outsiderId, request.apply(messageId));
        JsonNode missing = perform(outsiderId, request.apply(MISSING_ID));
        assertThat(hidden).isEqualTo(missing);
        assertThat(hidden.path("status").asInt()).isEqualTo(404);
        assertThat(hidden.path("body").path("error").path("code").asText()).isEqualTo("CHAT_002");
    }

    @Test
    @DisplayName("AC-6: 不正なOWNER行を持つ部外者のメンバー管理・他人の投稿削除は不在と同一")
    void ac6_不正な行では管理もモデレーションもできない() throws Exception {
        for (Long channelId : List.of(publicTeamEventChatId, villageLobbyId, tournamentChatId)) {
            saveMember(channelId, outsiderId, ChannelMemberRole.OWNER);
            saveMember(channelId, teamMemberId, ChannelMemberRole.MEMBER);
            Long messageId = messageRepository.save(ChatMessageEntity.builder()
                    .channelId(channelId).senderId(teamMemberId).body("他人の本文").build()).getId();

            JsonNode removed = perform(outsiderId,
                    delete("/api/v1/chat/channels/{id}/members/{uid}", channelId, teamMemberId));
            JsonNode removedMissing = perform(outsiderId,
                    delete("/api/v1/chat/channels/{id}/members/{uid}", MISSING_ID, teamMemberId));
            JsonNode deleted = perform(outsiderId, delete("/api/v1/chat/messages/{id}", messageId));
            JsonNode deletedMissing = perform(outsiderId, delete("/api/v1/chat/messages/{id}", MISSING_ID));

            assertAll("channel " + channelId,
                    () -> assertThat(removed).isEqualTo(removedMissing),
                    () -> assertThat(removed.path("status").asInt()).isEqualTo(404),
                    () -> assertThat(deleted).isEqualTo(deletedMissing),
                    () -> assertThat(deleted.path("status").asInt()).isEqualTo(404),
                    () -> assertThat(memberRepository.existsByChannelIdAndUserId(channelId, teamMemberId)).isTrue());
        }
    }

    @ParameterizedTest
    @EnumSource(value = ChannelMemberRole.class, names = {"MEMBER", "OWNER"})
    @DisplayName("不正な行を持つ部外者の村ロビー・大会チャットの更新・削除・アーカイブ・解除は不在と同一の404で、変化しない")
    void 不正な行ではチャンネル管理は不在と同一(ChannelMemberRole role) throws Exception {
        for (Long channelId : List.of(villageLobbyId, tournamentChatId, divisionChatId)) {
            saveMember(channelId, outsiderId, role);
            em.flush();
            em.clear();
            String before = channelState(channelId);
            for (LongFunction<MockHttpServletRequestBuilder> request : channelAdminRequests()) {
                JsonNode hidden = perform(outsiderId, request.apply(channelId));
                JsonNode missing = perform(outsiderId, request.apply(MISSING_ID));
                assertThat(hidden).as("role %s channel %s", role, channelId).isEqualTo(missing);
                assertThat(hidden.path("status").asInt()).isEqualTo(404);
                assertThat(hidden.path("body").path("error").path("code").asText()).isEqualTo("CHAT_001");
                assertThat(channelState(channelId)).as("channel %s", channelId).isEqualTo(before);
            }
        }
    }

    @Test
    @DisplayName("閲覧できる人のMEMBER行では、村ロビー・大会チャットの管理操作は従来どおり403 CHAT_005")
    void 閲覧できる人のMEMBER行の管理操作は403() throws Exception {
        record Case(Long userId, Long channelId) {
        }
        for (Case c : List.of(new Case(villagerId, villageLobbyId),
                new Case(organizerAdminId, tournamentChatId),
                new Case(organizerAdminId, divisionChatId))) {
            saveMember(c.channelId(), c.userId(), ChannelMemberRole.MEMBER);
            for (LongFunction<MockHttpServletRequestBuilder> request : channelAdminRequests()) {
                JsonNode denied = perform(c.userId(), request.apply(c.channelId()));
                assertThat(denied.path("status").asInt()).as("channel %s: %s", c.channelId(), denied).isEqualTo(403);
                assertThat(denied.path("body").path("error").path("code").asText()).isEqualTo("CHAT_005");
            }
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 承諾型招待の入口（F04.12）
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("不正な行を持つ部外者の招待発行は不在と同一の404。閲覧できる会員の応答は行の有無ごとに従来どおり")
    void 招待発行は不正な行があっても不在と同一() throws Exception {
        for (Long channelId : nonGatedChannelIds()) {
            saveMember(channelId, outsiderId, ChannelMemberRole.MEMBER);
            saveMember(channelId, systemAdminId, ChannelMemberRole.MEMBER);
        }
        record Case(Long userId, Long channelId) {
        }
        List<Case> withRow = List.of(new Case(teamMemberId, publicTeamEventChatId),
                new Case(villagerId, villageLobbyId),
                new Case(organizerAdminId, tournamentChatId),
                new Case(organizerAdminId, divisionChatId));
        withRow.forEach(c -> saveMember(c.channelId(), c.userId(), ChannelMemberRole.MEMBER));
        // 招待の発行は周囲の tx を停止する（NOT_SUPPORTED）ため、試験データを確定させてから呼ぶ
        TestTransaction.flagForCommit();
        TestTransaction.end();
        try {
            for (Long userId : List.of(outsiderId, systemAdminId)) {
                for (Long channelId : nonGatedChannelIds()) {
                    JsonNode hidden = perform(userId, membershipInvite(channelId));
                    JsonNode missing = perform(userId, membershipInvite(MISSING_ID));
                    assertThat(hidden).as("user %s channel %s", userId, channelId).isEqualTo(missing);
                    assertThat(hidden.path("status").asInt()).isEqualTo(404);
                    assertThat(hidden.path("body").path("error").path("code").asText()).isEqualTo("CHAT_001");
                }
            }
            for (Case c : withRow) {
                JsonNode notDm = perform(c.userId(), membershipInvite(c.channelId()));
                assertThat(notDm.path("status").asInt()).as("channel %s: %s", c.channelId(), notDm).isEqualTo(422);
                assertThat(notDm.path("body").path("error").path("code").asText()).isEqualTo("CHAT_016");
            }
            JsonNode noRow = perform(orgMemberId, membershipInvite(orgEventChatId));
            assertThat(noRow).isEqualTo(perform(orgMemberId, membershipInvite(MISSING_ID)));
            assertThat(noRow.path("status").asInt()).isEqualTo(404);
        } finally {
            deleteCommittedFixtures();
        }
    }

    private MockHttpServletRequestBuilder membershipInvite(Long channelId) {
        return post("/api/v1/chat/channels/{id}/membership-invite", channelId)
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .content("{\"scopeType\":\"TEAM\",\"scopeId\":" + publicTeam.id() + "}");
    }

    /** 確定させた試験データだけを片付ける（チーム・組織は {@link #tearDown()} が消す）。 */
    private void deleteCommittedFixtures() {
        List<Long> users = List.of(teamMemberId, orgMemberId, supporterId, villagerId, organizerAdminId,
                outsiderId, systemAdminId);
        new TransactionTemplate(transactionManager).executeWithoutResult(s -> {
            List<?> eventIds = em.createNativeQuery(
                            "SELECT source_id FROM chat_channels WHERE id IN (:ids) AND source_type = 'EVENT'")
                    .setParameter("ids", nonGatedChannelIds()).getResultList();
            deleteIn("DELETE FROM chat_channel_members WHERE channel_id IN (:ids)", nonGatedChannelIds());
            deleteIn("DELETE FROM tournament_contact_space WHERE ref_id IN (:ids)", nonGatedChannelIds());
            deleteIn("DELETE FROM chat_channels WHERE id IN (:ids)", nonGatedChannelIds());
            deleteIn("DELETE FROM events WHERE id IN (:ids)", eventIds);
            deleteIn("DELETE FROM tournament_divisions WHERE tournament_id IN "
                    + "(SELECT id FROM tournaments WHERE organization_id IN (:ids))", List.of(orgId));
            deleteIn("DELETE FROM tournaments WHERE organization_id IN (:ids)", List.of(orgId));
            em.createQuery("DELETE FROM VillageMembershipEntity m WHERE m.villageId = :id")
                    .setParameter("id", villageId).executeUpdate();
            em.createQuery("DELETE FROM VillageEntity v WHERE v.id = :id")
                    .setParameter("id", villageId).executeUpdate();
            deleteIn("DELETE FROM memberships WHERE user_id IN (:ids)", users);
            deleteIn("DELETE FROM user_roles WHERE user_id IN (:ids)", users);
            deleteIn("DELETE FROM users WHERE id IN (:ids)", users);
        });
    }

    private void deleteIn(String sql, List<?> ids) {
        em.createNativeQuery(sql).setParameter("ids", ids).executeUpdate();
    }

    private List<LongFunction<MockHttpServletRequestBuilder>> channelAdminRequests() {
        return List.of(
                id -> patch("/api/v1/chat/channels/{id}", id)
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"乗っ取り\"}"),
                id -> delete("/api/v1/chat/channels/{id}", id),
                id -> post("/api/v1/chat/channels/{id}/archive", id),
                id -> delete("/api/v1/chat/channels/{id}/archive", id));
    }

    private String channelState(Long channelId) {
        em.flush();
        em.clear();
        return em.createNativeQuery("SELECT CAST(CONCAT_WS('|', name, is_archived + 0, IFNULL(deleted_at, '-')) AS CHAR) "
                        + "FROM chat_channels WHERE id = :id")
                .setParameter("id", channelId).getSingleResult().toString();
    }

    @Test
    @DisplayName("CMP-261229-2358 AC-4: 所属の無いSYSTEM_ADMINはイベントチャットの他人の投稿を消せず、部外者と同じ404 CHAT_002")
    void システム管理者はイベントチャットの他人の投稿を消せない() throws Exception {
        Long messageId = messageRepository.save(ChatMessageEntity.builder()
                .channelId(orgEventChatId).senderId(orgMemberId).body("削除対象の本文").build()).getId();
        em.flush();
        JsonNode admin = perform(systemAdminId, delete("/api/v1/chat/messages/{id}", messageId));
        Object deletedAt = messageDeletedAt(messageId);
        JsonNode outsider = perform(outsiderId, delete("/api/v1/chat/messages/{id}", messageId));
        assertAll(
                () -> assertThat(admin).as("SYSTEM_ADMIN と部外者").isEqualTo(outsider),
                () -> assertThat(admin.path("status").asInt()).as("status: %s", admin).isEqualTo(404),
                () -> assertThat(admin.path("body").path("error").path("code").asText()).as("error.code")
                        .isEqualTo("CHAT_002"),
                () -> assertThat(deletedAt).as("chat_messages.deleted_at は NULL のまま").isNull());
    }

    @Test
    @DisplayName("メンバー行を持たない主催組織の管理者は、イベントチャットの他人の投稿を従来どおり削除できる")
    void 主催組織の管理者はイベントチャットの他人の投稿を削除できる() throws Exception {
        Long messageId = messageRepository.save(ChatMessageEntity.builder()
                .channelId(orgEventChatId).senderId(orgMemberId).body("削除対象の本文").build()).getId();
        em.flush();
        JsonNode deleted = perform(organizerAdminId, delete("/api/v1/chat/messages/{id}", messageId));
        assertThat(deleted.path("status").asInt()).as("%s", deleted).isEqualTo(204);
        assertThat(messageDeletedAt(messageId)).as("deleted_at").isNotNull();
    }

    private Object messageDeletedAt(Long messageId) {
        em.flush();
        em.clear();
        return em.createNativeQuery("SELECT deleted_at FROM chat_messages WHERE id = :id")
                .setParameter("id", messageId).getSingleResult();
    }

    @ParameterizedTest
    @EnumSource(value = ScopeType.class, names = {"TEAM", "ORGANIZATION"})
    @DisplayName("AC-7: 参加後に離脱した人の残留行は出ず、再加入すれば再び出る")
    void ac7_離脱者の残留行は出ず再加入で戻る(ScopeType scopeType) throws Exception {
        boolean team = scopeType == ScopeType.TEAM;
        Long userId = team ? teamMemberId : orgMemberId;
        Long scopeId = team ? publicTeam.id() : orgId;
        Long channelId = team ? publicTeamEventChatId : orgEventChatId;
        String name = team ? "公開チームイベント秘匿" : "組織イベント秘匿";
        assertThat(perform(userId, post("/api/v1/chat/channels/{id}/join", channelId)).path("status").asInt())
                .isEqualTo(201);
        setUnread(channelId, userId);
        assertShown(userId, channelId, name, scopeType, scopeId);

        em.createNativeQuery("UPDATE memberships SET left_at = NOW(), joined_at = joined_at - INTERVAL 1 DAY "
                        + "WHERE user_id = :u AND scope_type = :t AND scope_id = :s")
                .setParameter("u", userId).setParameter("t", scopeType.name()).setParameter("s", scopeId)
                .executeUpdate();
        em.clear();
        assertHidden(userId, List.of(channelId));

        MembershipTestHelper.insertMembership(em, userId, scopeType, scopeId, RoleKind.MEMBER);
        em.clear();
        assertShown(userId, channelId, name, scopeType, scopeId);
    }

    @Test
    @DisplayName("AC-8: 閲覧できる会員には従来どおり出る。チーム・組織チャンネルとDMは不変")
    void ac8_会員には従来どおり出る() throws Exception {
        Long teamChannelId = saveChannel(ChannelType.TEAM_PUBLIC, publicTeam.id(), null, "通常チーム部屋");
        Long orgChannelId = saveChannel(ChannelType.ORG_PUBLIC, null, orgId, "通常組織部屋");
        Long dmId = saveChannel(ChannelType.DM, null, null, "通常DM");
        for (Long channelId : List.of(teamChannelId, dmId, publicTeamEventChatId)) {
            saveMember(channelId, teamMemberId, ChannelMemberRole.MEMBER);
        }
        saveMember(orgChannelId, orgMemberId, ChannelMemberRole.MEMBER);
        saveMember(orgEventChatId, orgMemberId, ChannelMemberRole.MEMBER);
        saveMember(villageLobbyId, villagerId, ChannelMemberRole.MEMBER);
        saveMember(tournamentChatId, organizerAdminId, ChannelMemberRole.MEMBER);

        assertThat(listedIds(teamMemberId))
                .containsExactlyInAnyOrder(teamChannelId, dmId, publicTeamEventChatId);
        assertThat(listedIds(orgMemberId)).containsExactlyInAnyOrder(orgChannelId, orgEventChatId);
        assertThat(listedIds(villagerId)).containsExactly(villageLobbyId);
        assertThat(listedIds(organizerAdminId)).containsExactly(tournamentChatId);
        assertThat(summaryService.sumUnreadChatCount(teamMemberId)).isEqualTo(15);
        assertThat(summaryService.sumUnreadChatCount(orgMemberId)).isEqualTo(10);
        JsonNode hub = perform(teamMemberId, get("/api/v1/dashboard/chat-hub")).path("body").path("data");
        assertThat(hub.toString()).contains("公開チームイベント秘匿", "通常チーム部屋");
        assertThat(hub.path("summary").toString()).contains("15");
    }

    @Test
    @DisplayName("AC-9: 不正な行を持つ人の自発的退出は204で行が消える。行の無い部外者の退出は404")
    void ac9_自分の行は消せる() throws Exception {
        record Case(Long userId, Long channelId) {
        }
        for (Case c : List.of(new Case(outsiderId, publicTeamEventChatId),
                new Case(outsiderId, villageLobbyId),
                new Case(outsiderId, tournamentChatId),
                new Case(supporterId, privateTeamEventChatId))) {
            saveMember(c.channelId(), c.userId(), ChannelMemberRole.MEMBER);
            JsonNode left = perform(c.userId(),
                    delete("/api/v1/chat/channels/{id}/members/{uid}", c.channelId(), c.userId()));
            assertThat(left.path("status").asInt()).as("channel %s: %s", c.channelId(), left).isEqualTo(204);
            assertThat(memberRepository.existsByChannelIdAndUserId(c.channelId(), c.userId())).isFalse();
            JsonNode again = perform(c.userId(),
                    delete("/api/v1/chat/channels/{id}/members/{uid}", c.channelId(), c.userId()));
            assertThat(again.path("status").asInt()).isEqualTo(404);
            assertThat(again.path("body").path("error").path("code").asText()).isEqualTo("CHAT_001");
        }
    }

    @Test
    @DisplayName("AC-10: 行が無ければ空の一覧。論理削除済みイベント・source_id無しは閲覧不可扱いで500にしない")
    void ac10_空と欠損データ() throws Exception {
        JsonNode empty = perform(outsiderId, get("/api/v1/chat/channels"));
        assertThat(empty.path("status").asInt()).isEqualTo(200);
        assertThat(empty.path("body").path("data").size()).isZero();

        Long deletedEventChat = saveEventChat(EventScopeType.ORGANIZATION, orgId, "削除済みイベント秘匿");
        Long noSourceChat = channelRepository.save(ChatChannelEntity.builder()
                .channelType(ChannelType.EVENT_CHAT).organizationId(orgId).name("出所なし秘匿")
                .createdBy(orgMemberId).build()).getId();
        em.flush();
        em.createNativeQuery("UPDATE events SET deleted_at = NOW() WHERE id = "
                        + "(SELECT source_id FROM chat_channels WHERE id = :id)")
                .setParameter("id", deletedEventChat).executeUpdate();
        em.clear();
        for (Long channelId : List.of(deletedEventChat, noSourceChat)) {
            assertJoinConcealed(orgMemberId, channelId);
            saveMember(channelId, orgMemberId, ChannelMemberRole.MEMBER);
        }
        assertHidden(orgMemberId, List.of(deletedEventChat, noSourceChat));
    }

    @Test
    @DisplayName("AC-11: 参加中のイベントチャットが1件でも複数件でも一覧・ハブ・未読合計のSQL本数は同じ")
    void ac11_件数に比例しない() throws Exception {
        saveMember(publicTeamEventChatId, teamMemberId, ChannelMemberRole.MEMBER);
        saveMember(orgEventChatId, teamMemberId, ChannelMemberRole.MEMBER);
        MembershipTestHelper.insertMembership(em, teamMemberId, ScopeType.ORGANIZATION, orgId, RoleKind.MEMBER);
        List<Integer> single = sqlCounts(teamMemberId);
        for (int i = 0; i < 3; i++) {
            saveMember(saveEventChat(EventScopeType.TEAM, publicTeam.id(), "追加チーム" + i), teamMemberId,
                    ChannelMemberRole.MEMBER);
            saveMember(saveEventChat(EventScopeType.ORGANIZATION, orgId, "追加組織" + i), teamMemberId,
                    ChannelMemberRole.MEMBER);
        }
        assertThat(listedIds(teamMemberId)).hasSize(8);
        assertThat(sqlCounts(teamMemberId)).isEqualTo(single);
    }

    @Test
    @DisplayName("AC-12: 一覧・未読合計の一括判定は、区分ごとのcanViewChannelと一致する")
    void ac12_一括判定は単体判定と一致する() {
        List<Long> channelIds = nonGatedChannelIds();
        List<Long> users = List.of(teamMemberId, orgMemberId, supporterId, villagerId, organizerAdminId,
                outsiderId, systemAdminId);
        for (Long userId : users) {
            channelIds.forEach(channelId -> saveMember(channelId, userId, ChannelMemberRole.MEMBER));
        }
        em.flush();
        em.clear();
        for (Long userId : users) {
            Set<Long> expected = channelIds.stream()
                    .filter(channelId -> chatChannelStompAccess(channelId, userId))
                    .collect(Collectors.toSet());
            assertThat(listedIds(userId)).as("user %s の一覧", userId)
                    .containsExactlyInAnyOrderElementsOf(expected);
            assertThat(summaryService.sumUnreadChatCount(userId)).as("user %s の未読合計", userId)
                    .isEqualTo(expected.size() * 5L);
        }
    }

    @Test
    @DisplayName("不正な行を持つ部外者の個人設定・既読は、不在IDと同一の応答で、行の値も変わらない")
    void 不正な行では個人設定と既読はできない() throws Exception {
        for (Long channelId : nonGatedChannelIds()) {
            saveMember(channelId, outsiderId, ChannelMemberRole.MEMBER);
            String before = memberState(channelId, outsiderId);
            for (LongFunction<MockHttpServletRequestBuilder> request : ownMemberStateRequests()) {
                JsonNode hidden = perform(outsiderId, request.apply(channelId));
                JsonNode missing = perform(outsiderId, request.apply(MISSING_ID));
                assertThat(hidden).as("channel %s", channelId).isEqualTo(missing);
                assertThat(hidden.path("body").path("error").path("code").asText()).isEqualTo("CHAT_003");
                assertThat(memberState(channelId, outsiderId)).as("channel %s", channelId).isEqualTo(before);
            }
        }
    }

    @Test
    @DisplayName("閲覧できる人の個人設定・既読は従来どおり成功し、行が更新される")
    void 閲覧できる人は個人設定と既読ができる() throws Exception {
        record Case(Long userId, Long channelId) {
        }
        for (Case c : List.of(new Case(teamMemberId, publicTeamEventChatId),
                new Case(teamMemberId, privateTeamEventChatId),
                new Case(orgMemberId, orgEventChatId),
                new Case(villagerId, villageLobbyId),
                new Case(organizerAdminId, tournamentChatId),
                new Case(organizerAdminId, divisionChatId))) {
            saveMember(c.channelId(), c.userId(), ChannelMemberRole.MEMBER);
            em.flush();
            List<Integer> statuses = new ArrayList<>();
            for (LongFunction<MockHttpServletRequestBuilder> request : ownMemberStateRequests()) {
                statuses.add(perform(c.userId(), request.apply(c.channelId())).path("status").asInt());
            }
            assertThat(statuses).as("channel %s", c.channelId()).containsExactly(200, 200, 204);
            assertThat(memberState(c.channelId(), c.userId())).as("channel %s", c.channelId()).startsWith("0|1|");
        }
    }

    private List<LongFunction<MockHttpServletRequestBuilder>> ownMemberStateRequests() {
        return List.of(
                id -> patch("/api/v1/chat/channels/{id}/settings", id)
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"isMuted\":true}"),
                id -> patch("/api/v1/chat/channels/{id}/members/me", id)
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"is_muted\":true}"),
                id -> post("/api/v1/chat/channels/{id}/read", id));
    }

    /** 未読件数|ミュート|最終既読。 */
    private String memberState(Long channelId, Long userId) {
        em.flush();
        em.clear();
        return em.createNativeQuery("SELECT CAST(CONCAT_WS('|', unread_count, is_muted + 0, IFNULL(last_read_at, '-')) "
                        + "AS CHAR) FROM chat_channel_members WHERE channel_id = :c AND user_id = :u")
                .setParameter("c", channelId).setParameter("u", userId).getSingleResult().toString();
    }

    // ═════════════════════════════════════════════════════════════════════
    // 補助
    // ═════════════════════════════════════════════════════════════════════

    @Autowired private com.mannschaft.app.chat.service.ChatChannelAccessGuard accessGuard;

    private boolean chatChannelStompAccess(Long channelId, Long userId) {
        return accessGuard.canViewChannel(channelId.longValue(), userId);
    }

    private List<Long> nonGatedChannelIds() {
        return List.of(orgEventChatId, publicTeamEventChatId, privateTeamEventChatId,
                villageLobbyId, tournamentChatId, divisionChatId);
    }

    private void assertJoinConcealed(Long userId, Long channelId) throws Exception {
        JsonNode hidden = perform(userId, post("/api/v1/chat/channels/{id}/join", channelId));
        JsonNode missing = perform(userId, post("/api/v1/chat/channels/{id}/join", MISSING_ID));
        assertThat(hidden).as("user %s channel %s", userId, channelId).isEqualTo(missing);
        assertThat(hidden.path("status").asInt()).isEqualTo(404);
        assertThat(hidden.path("body").path("error").path("code").asText()).isEqualTo("CHAT_001");
        assertThat(memberRepository.existsByChannelIdAndUserId(channelId, userId)).isFalse();
    }

    /** 一覧・ハブ・未読合計・スコープ別要約のいずれにも、指定チャンネルの名前・本文・件数が出ない。 */
    private void assertHidden(Long userId, List<Long> channelIds) throws Exception {
        em.flush();
        em.clear();
        List<String> markers = new ArrayList<>();
        for (Long channelId : channelIds) {
            ChatChannelEntity channel = channelRepository.findById(channelId).orElseThrow();
            markers.add(channel.getName());
        }
        String list = perform(userId, get("/api/v1/chat/channels")).toString();
        JsonNode hub = perform(userId, get("/api/v1/dashboard/chat-hub"));
        String summaries = summaryService.buildChatSummary("TEAM", publicTeam.id(), userId).toString()
                + summaryService.buildChatSummary("TEAM", privateTeam.id(), userId)
                + summaryService.buildChatSummary("ORGANIZATION", orgId, userId);
        assertThat(hub.path("status").asInt()).isEqualTo(200);
        assertThat(listedIds(userId)).doesNotContainAnyElementsOf(channelIds);
        for (String marker : markers) {
            assertThat(list).doesNotContain(marker);
            assertThat(hub.toString()).doesNotContain(marker);
            assertThat(summaries).doesNotContain(marker);
        }
        assertThat(summaries).doesNotContain("秘匿本文");
        assertThat(hub.path("body").path("data").path("summary").path("total_unread").asInt(
                hub.path("body").path("data").path("summary").path("totalUnread").asInt(-1))).isZero();
        assertThat(summaryService.sumUnreadChatCount(userId)).isZero();
        assertThat(summaryService.buildChatSummary("ORGANIZATION", orgId, userId).get("total_unread"))
                .isEqualTo(0L);
        assertThat(summaryService.buildOrgUnreadThreads(orgId, userId).get("chat_count")).isEqualTo(0L);
    }

    private void assertShown(Long userId, Long channelId, String name, ScopeType scopeType, Long scopeId)
            throws Exception {
        em.flush();
        em.clear();
        assertThat(listedIds(userId)).contains(channelId);
        assertThat(perform(userId, get("/api/v1/dashboard/chat-hub")).toString()).contains(name);
        assertThat(summaryService.sumUnreadChatCount(userId)).isEqualTo(5L);
        assertThat(summaryService.buildChatSummary(scopeType.name(), scopeId, userId).toString()).contains(name);
    }

    private List<Long> listedIds(Long userId) {
        return listingService.listMyChannels(userId).stream().map(ChannelResponse::getId).toList();
    }

    private List<Integer> sqlCounts(Long userId) throws Exception {
        List<Integer> counts = new ArrayList<>();
        em.flush();
        em.clear();
        counts.add(countSql(() -> listingService.listMyChannels(userId)));
        em.clear();
        AtomicInteger hubCount = new AtomicInteger();
        try (var capture = SqlIntentCounter.captureCurrentThread(sql -> hubCount.incrementAndGet())) {
            assertThat(perform(userId, get("/api/v1/dashboard/chat-hub")).path("status").asInt()).isEqualTo(200);
        }
        counts.add(hubCount.get());
        em.clear();
        counts.add(countSql(() -> summaryService.sumUnreadChatCount(userId)));
        return counts;
    }

    private int countSql(Runnable action) {
        AtomicInteger count = new AtomicInteger();
        try (var capture = SqlIntentCounter.captureCurrentThread(sql -> count.incrementAndGet())) {
            action.run();
        }
        assertThat(count.get()).isPositive();
        return count.get();
    }

    /** status と本文（時刻・追跡 ID 等の可変項目を除く）。 */
    private JsonNode perform(Long userId, MockHttpServletRequestBuilder request) throws Exception {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(userId.toString(), null, List.of()));
        var response = mockMvc.perform(request).andReturn().getResponse();
        String body = response.getContentAsString(StandardCharsets.UTF_8);
        ObjectNode node = objectMapper.createObjectNode();
        node.put("status", response.getStatus());
        JsonNode json = body.isBlank() ? objectMapper.createObjectNode() : objectMapper.readTree(body);
        removeVolatile(json);
        node.set("body", json);
        return node;
    }

    private static void removeVolatile(JsonNode node) {
        if (node instanceof ObjectNode object) {
            object.remove(List.of("timestamp", "traceId", "requestId", "errorId"));
        }
        node.forEach(ChatNonGatedChannelConcealmentContractIT::removeVolatile);
    }

    private Long saveEventChat(EventScopeType scopeType, Long scopeId, String name) {
        boolean team = scopeType == EventScopeType.TEAM;
        Long eventId = eventRepository.save(EventEntity.builder()
                .scopeType(scopeType).scopeId(scopeId)
                .slug("cmp230-" + UUID.randomUUID().toString().substring(0, 20))
                .status(EventStatus.REGISTRATION_OPEN)
                .visibility(EventVisibility.MEMBERS_ONLY)
                .build()).getId();
        return channelRepository.save(ChatChannelEntity.builder()
                .channelType(ChannelType.EVENT_CHAT)
                .teamId(team ? scopeId : null)
                .organizationId(team ? null : scopeId)
                .name(name)
                .lastMessagePreview("秘匿本文" + eventId)
                .lastMessageAt(LocalDateTime.now())
                .sourceType("EVENT")
                .sourceId(eventId)
                .createdBy(1L)
                .build()).getId();
    }

    private void setUpVillage() {
        villageId = villageRepository.save(VillageEntity.builder()
                .slug("cmp230-village-" + System.nanoTime())
                .name("秘匿テスト村")
                .type(VillageType.COMMUNITY)
                .joinPolicy(VillageJoinPolicy.FREE)
                .visibility(VillageVisibility.PUBLIC)
                .bulletinVisibility(VillageBulletinVisibility.MEMBERS_ONLY)
                .build()).getId();
        villageMembershipRepository.save(VillageMembershipEntity.builder()
                .villageId(villageId)
                .subjectType(VillageSubjectType.USER)
                .subjectId(villagerId)
                .role(VillageRole.VILLAGER)
                .joinedAt(LocalDateTime.now())
                .build());
        villageLobbyId = channelRepository.save(ChatChannelEntity.builder()
                .channelType(ChannelType.VILLAGE_LOBBY).villageId(villageId).name("村ロビー秘匿")
                .lastMessagePreview("秘匿本文村").lastMessageAt(LocalDateTime.now())
                .createdBy(villagerId).build()).getId();
    }

    private void setUpTournament() {
        Long tournamentId = tournamentRepository.save(TournamentEntity.builder()
                .organizationId(orgId).name("秘匿大会").format(TournamentFormat.LEAGUE)
                .createdBy(organizerAdminId).build()).getId();
        Long divisionId = divisionRepository.save(TournamentDivisionEntity.builder()
                .tournamentId(tournamentId).name("1部").build()).getId();
        tournamentChatId = saveContactChat(ChannelType.TOURNAMENT_CHAT, "TOURNAMENT",
                ContactSpaceScopeType.TOURNAMENT, tournamentId, "大会チャット秘匿");
        divisionChatId = saveContactChat(ChannelType.TOURNAMENT_DIVISION_CHAT, "TOURNAMENT_DIVISION",
                ContactSpaceScopeType.TOURNAMENT_DIVISION, divisionId, "部門チャット秘匿");
    }

    private Long saveContactChat(ChannelType type, String sourceType, ContactSpaceScopeType scopeType,
                                 Long scopeId, String name) {
        Long channelId = channelRepository.save(ChatChannelEntity.builder()
                .channelType(type).sourceType(sourceType).sourceId(scopeId).name(name)
                .lastMessagePreview("秘匿本文大会").lastMessageAt(LocalDateTime.now())
                .createdBy(organizerAdminId).build()).getId();
        // created_at / updated_at は本番では DB 既定値（insertable=false）。試験スキーマには無いので直接入れる
        em.createNativeQuery("INSERT INTO tournament_contact_space "
                        + "(id, scope_type, scope_id, space_kind, ref_id, is_public, created_at, updated_at) "
                        + "VALUES (UUID_TO_BIN(UUID()), :type, :scope, 'CHAT', :ref, 0, NOW(), NOW())")
                .setParameter("type", scopeType.name()).setParameter("scope", scopeId)
                .setParameter("ref", channelId).executeUpdate();
        return channelId;
    }

    private Long saveChannel(ChannelType type, Long teamId, Long organizationId, String name) {
        return channelRepository.save(ChatChannelEntity.builder()
                .channelType(type).teamId(teamId).organizationId(organizationId).name(name)
                .createdBy(1L).build()).getId();
    }

    private void saveMember(Long channelId, Long userId, ChannelMemberRole role) {
        memberRepository.save(ChatChannelMemberEntity.builder()
                .channelId(channelId).userId(userId).role(role).unreadCount(5).build());
    }

    private void setUnread(Long channelId, Long userId) {
        em.createNativeQuery("UPDATE chat_channel_members SET unread_count = 5 "
                        + "WHERE channel_id = :c AND user_id = :u")
                .setParameter("c", channelId).setParameter("u", userId).executeUpdate();
    }

    private Long insertUser(String prefix) {
        String email = prefix + "-" + UUID.randomUUID().toString().substring(0, 8) + "@example.com";
        var emailColumns = MembershipTestHelper.userEmailColumns(em, email);
        em.createNativeQuery(
                        "INSERT INTO users ("
                                + "email_ciphertext, email_lookup, last_name, first_name, display_name, status, "
                                + "is_searchable, handle_searchable, contact_approval_required, "
                                + "online_visibility, dm_receive_from, encryption_key_version, "
                                + "locale, timezone, reporting_restricted, follow_list_visibility, "
                                + "care_notification_enabled, offline_only, "
                                + "created_at, updated_at) "
                                + "VALUES (:email, :emailLookup, '秘匿', 'テスト', '秘匿テスト', 'ACTIVE', "
                                + "1, 1, 1, 'NOBODY', 'ANYONE', 1, 'ja', 'Asia/Tokyo', 0, 'PUBLIC', 1, 0, "
                                + "NOW(), NOW())")
                .setParameter("email", emailColumns.ciphertext())
                .setParameter("emailLookup", emailColumns.lookup())
                .executeUpdate();
        return MembershipTestHelper.findUserIdByEmail(em, email);
    }
}
