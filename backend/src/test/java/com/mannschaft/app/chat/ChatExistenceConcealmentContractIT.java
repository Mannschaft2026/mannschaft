package com.mannschaft.app.chat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.chat.entity.ChatChannelEntity;
import com.mannschaft.app.chat.entity.ChatChannelMemberEntity;
import com.mannschaft.app.chat.entity.ChatMessageEntity;
import com.mannschaft.app.chat.repository.ChatChannelMemberRepository;
import com.mannschaft.app.chat.repository.ChatChannelRepository;
import com.mannschaft.app.chat.repository.ChatMessageRepository;
import com.mannschaft.app.chat.service.ChatChannelFacade;
import com.mannschaft.app.common.visibility.perf.SqlIntentCounter;
import com.mannschaft.app.event.EventScopeType;
import com.mannschaft.app.event.entity.EventEntity;
import com.mannschaft.app.event.EventStatus;
import com.mannschaft.app.event.entity.EventVisibility;
import com.mannschaft.app.event.repository.EventRepository;
import com.mannschaft.app.support.test.ExtendedScopeClosed;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import java.util.stream.Stream;
import com.mannschaft.app.support.test.ScopeLifecycleRaceProbe;
import com.mannschaft.app.support.test.ScopeLifecycleRaceTestSupport;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import com.mannschaft.app.team.service.TeamService;
import com.mannschaft.app.organization.service.OrganizationService;
import com.mannschaft.app.organization.entity.OrganizationEntity;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleKind;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.context.transaction.TestTransaction;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.LongFunction;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * CMP-261105-1507: チャットの存在オラクル封鎖とメッセージ削除権限（F04.2 §5）の契約テスト。
 *
 * <p>基準: docs/security/01_authorization_baseline.md §3.3.2。チャンネル ID・メッセージ ID を指定する EP で、
 * そのチャンネルの存在を知り得ない利用者への応答を、不在 ID への応答と status・{@code error.code}・
 * {@code error.message} まで完全に一致させる。一致だけでは両方壊れたとき偽 green になるため、
 * 主要経路は絶対値（404 + CHAT_001 / CHAT_002）も固定する。</p>
 *
 * <p>EP 別許可主体表（越境 = 部外者 / 不在 = 存在しない ID）:</p>
 * <ul>
 *   <li>チャンネル ID 指定系: 越境・不在とも 404 CHAT_001。存在を知り得る利用者
 *       （公開チャンネルのスコープ所属者・スコープ管理者・チャンネルメンバー）の権限不足は 403。</li>
 *   <li>メッセージ ID 指定系: 越境・不在とも 404 CHAT_002（子リソースの不在コード）。</li>
 *   <li>メッセージ削除: 投稿者本人 / チャンネル OWNER・ADMIN / スコープ ADMIN は許可、
 *       チャンネルの一般メンバーは 403 CHAT_007。所属の無い SYSTEM_ADMIN は部外者と同一の 404 CHAT_002
 *       （CMP-261229-2358、docs/security/03 §3.6）。</li>
 * </ul>
 */
@AutoConfigureMockMvc(addFilters = false)
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("chat 存在秘匿・メッセージ削除権限 契約テスト（CMP-261105-1507）")
class ChatExistenceConcealmentContractIT extends AbstractMySqlIntegrationTest {

    private static final long MISSING_ID = 987_654_321L;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private ChatChannelRepository channelRepository;

    @Autowired
    private ChatChannelMemberRepository memberRepository;

    @Autowired
    private ChatMessageRepository messageRepository;

    @Autowired private ChatChannelFacade channelFacade;
    @Autowired private EventRepository eventRepository;
    @Autowired private TeamService teamService;
    @Autowired private OrganizationService organizationService;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private JdbcTemplate jdbc;

    @PersistenceContext
    private EntityManager em;

    private Long teamId;
    /** TEAM_PUBLIC / TEAM_PRIVATE / DM の OWNER。 */
    private Long ownerId;
    /** TEAM_PUBLIC の一般メンバー（チームメンバー）。 */
    private Long plainMemberId;
    /** DM 相手。 */
    private Long dmPartnerId;
    /** チームの ADMIN（どのチャンネルにも未参加）。 */
    private Long teamAdminId;
    /** どこにも属さない部外者。 */
    private Long outsiderId;
    /** どこにも所属しない SYSTEM_ADMIN（CMP-261227-2127）。 */
    private Long systemAdminId;

    private Long teamPublicChannelId;
    private Long teamPrivateChannelId;
    private Long dmChannelId;
    /** DM 内の OWNER の投稿。 */
    private Long dmMessageId;
    /** TEAM_PUBLIC 内の plainMember の投稿。 */
    private Long memberMessageId;
    /** TEAM_PUBLIC 内の OWNER の投稿。 */
    private Long ownerMessageId;

    private TeamOrgFixtureHelper.CommittedTeam committedTeam;

    @BeforeEach
    void setUp() {
        committedTeam = TeamOrgFixtureHelper.commitTeam(transactionManager, em, "存在秘匿チーム");
        teamId = committedTeam.id();
        ownerId = insertUser("conceal-owner@example.com");
        plainMemberId = insertUser("conceal-member@example.com");
        dmPartnerId = insertUser("conceal-partner@example.com");
        teamAdminId = insertUser("conceal-admin@example.com");
        outsiderId = insertUser("conceal-outsider@example.com");
        systemAdminId = insertUser("conceal-sysadmin@example.com");
        MembershipTestHelper.insertUserRole(em, systemAdminId, "SYSTEM_ADMIN", null, null);

        MembershipTestHelper.insertMembership(em, ownerId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, plainMemberId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, teamAdminId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, teamAdminId, "ADMIN", teamId, null);

        teamPublicChannelId = saveChannel(ChannelType.TEAM_PUBLIC, teamId, "秘匿 公開", false);
        teamPrivateChannelId = saveChannel(ChannelType.TEAM_PRIVATE, teamId, "秘匿 非公開", true);
        dmChannelId = saveChannel(ChannelType.DM, null, null, false);

        saveMember(teamPublicChannelId, ownerId, ChannelMemberRole.OWNER);
        saveMember(teamPublicChannelId, plainMemberId, ChannelMemberRole.MEMBER);
        saveMember(teamPrivateChannelId, ownerId, ChannelMemberRole.OWNER);
        saveMember(dmChannelId, ownerId, ChannelMemberRole.OWNER);
        saveMember(dmChannelId, dmPartnerId, ChannelMemberRole.MEMBER);

        dmMessageId = saveMessage(dmChannelId, ownerId, "DM の本文");
        memberMessageId = saveMessage(teamPublicChannelId, plainMemberId, "一般メンバーの投稿");
        ownerMessageId = saveMessage(teamPublicChannelId, ownerId, "OWNER の投稿");

        em.flush();
        em.clear();
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        if (committedTeam != null) {
            committedTeam.rollbackAndDelete(transactionManager, em);
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 1. チャンネル ID 指定系: 部外者の応答 ＝ 不在 ID の応答
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("チャンネルID指定系: 部外者への応答は不在IDと完全一致（404 CHAT_001）")
    class ChannelIdEndpoints {

        @Test
        @DisplayName("GET /channels/{id}/messages（他人のDM）")
        void メッセージ一覧() throws Exception {
            assertConcealedAsChannelNotFound(id -> get("/api/v1/chat/channels/{id}/messages", id), dmChannelId);
        }

        @Test
        @DisplayName("GET /channels/{id}/messages（他チームの非公開チャンネル）")
        void 非公開チャンネルのメッセージ一覧() throws Exception {
            assertConcealedAsChannelNotFound(
                    id -> get("/api/v1/chat/channels/{id}/messages", id), teamPrivateChannelId);
        }

        @Test
        @DisplayName("GET /channels/{id}/messages（他チームの公開チャンネルも部外者には秘匿）")
        void 他チームの公開チャンネルのメッセージ一覧() throws Exception {
            assertConcealedAsChannelNotFound(
                    id -> get("/api/v1/chat/channels/{id}/messages", id), teamPublicChannelId);
        }

        @Test
        @DisplayName("POST /channels/{id}/messages")
        void メッセージ投稿() throws Exception {
            assertConcealedAsChannelNotFound(id -> post("/api/v1/chat/channels/{id}/messages", id)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(json(Map.of("body", "侵入"))), dmChannelId);
        }

        @Test
        @DisplayName("GET /channels/{id}/messages/search")
        void メッセージ検索() throws Exception {
            assertConcealedAsChannelNotFound(id -> get("/api/v1/chat/channels/{id}/messages/search", id)
                    .param("keyword", "本文"), dmChannelId);
        }

        @Test
        @DisplayName("GET /channels/{id}")
        void チャンネル詳細() throws Exception {
            assertConcealedAsChannelNotFound(id -> get("/api/v1/chat/channels/{id}", id), dmChannelId);
        }

        @Test
        @DisplayName("GET /channels/{id}/threads")
        void スレッド一覧() throws Exception {
            assertConcealedAsChannelNotFound(id -> get("/api/v1/chat/channels/{id}/threads", id), dmChannelId);
        }

        @Test
        @DisplayName("PATCH /channels/{id}（チームチャンネル）")
        void チャンネル更新() throws Exception {
            assertConcealedAsChannelNotFound(id -> patch("/api/v1/chat/channels/{id}", id)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(json(Map.of("name", "改名"))), teamPrivateChannelId);
        }

        @Test
        @DisplayName("PATCH /channels/{id}（DM）")
        void DM更新() throws Exception {
            assertConcealedAsChannelNotFound(id -> patch("/api/v1/chat/channels/{id}", id)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(json(Map.of("name", "改名"))), dmChannelId);
        }

        @Test
        @DisplayName("DELETE /channels/{id}")
        void チャンネル削除() throws Exception {
            assertConcealedAsChannelNotFound(id -> delete("/api/v1/chat/channels/{id}", id), teamPrivateChannelId);
        }

        @Test
        @DisplayName("POST /channels/{id}/archive")
        void アーカイブ() throws Exception {
            assertConcealedAsChannelNotFound(
                    id -> post("/api/v1/chat/channels/{id}/archive", id), teamPrivateChannelId);
        }

        @Test
        @DisplayName("DELETE /channels/{id}/archive")
        void アーカイブ解除() throws Exception {
            assertConcealedAsChannelNotFound(
                    id -> delete("/api/v1/chat/channels/{id}/archive", id), teamPrivateChannelId);
        }

        @Test
        @DisplayName("POST /channels/{id}/convert-to-group")
        void グループ変換() throws Exception {
            assertConcealedAsChannelNotFound(
                    id -> post("/api/v1/chat/channels/{id}/convert-to-group", id), dmChannelId);
        }

        @Test
        @DisplayName("POST /channels/{id}/members")
        void メンバー追加() throws Exception {
            assertConcealedAsChannelNotFound(id -> post("/api/v1/chat/channels/{id}/members", id)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(json(Map.of("userIds", List.of(outsiderId)))), teamPrivateChannelId);
        }

        @Test
        @DisplayName("DELETE /channels/{id}/members/{userId}（他人の除外）")
        void メンバー除外() throws Exception {
            assertConcealedAsChannelNotFound(
                    id -> delete("/api/v1/chat/channels/{id}/members/{uid}", id, dmPartnerId), dmChannelId);
        }

        @Test
        @DisplayName("DELETE /channels/{id}/members/{userId}（自分の退出）")
        void 自分の退出() throws Exception {
            assertConcealedAsChannelNotFound(
                    id -> delete("/api/v1/chat/channels/{id}/members/{uid}", id, outsiderId), dmChannelId);
        }

        @Test
        @DisplayName("PATCH /channels/{id}/members/{userId}/role")
        void ロール変更() throws Exception {
            assertConcealedAsChannelNotFound(id -> patch("/api/v1/chat/channels/{id}/members/{uid}/role", id, dmPartnerId)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(json(Map.of("role", "ADMIN"))), dmChannelId);
        }

        @Test
        @DisplayName("POST /channels/{id}/join（他チームの公開チャンネル）")
        void 自己参加() throws Exception {
            assertConcealedAsChannelNotFound(
                    id -> post("/api/v1/chat/channels/{id}/join", id), teamPublicChannelId);
        }

        @Test
        @DisplayName("POST /channels/{id}/join（DM）")
        void DMへの自己参加() throws Exception {
            assertConcealedAsChannelNotFound(id -> post("/api/v1/chat/channels/{id}/join", id), dmChannelId);
        }

        @Test
        @DisplayName("POST /channels/{id}/invite-to-zimmer")
        void Zimmer招待() throws Exception {
            assertConcealedAsChannelNotFound(id -> post("/api/v1/chat/channels/{id}/invite-to-zimmer", id)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(json(Map.of("userIds", List.of(dmPartnerId)))), dmChannelId);
        }

        @Test
        @DisplayName("POST /channels/{id}/invite-to-zimmer（DM以外の種別も漏らさない）")
        void DM以外へのZimmer招待() throws Exception {
            assertConcealedAsChannelNotFound(id -> post("/api/v1/chat/channels/{id}/invite-to-zimmer", id)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(json(Map.of("userIds", List.of(dmPartnerId)))), teamPrivateChannelId);
        }

        @Test
        @DisplayName("PATCH /channels/{id}/inquiry")
        void 問い合わせ設定() throws Exception {
            assertConcealedAsChannelNotFound(id -> patch("/api/v1/chat/channels/{id}/inquiry", id)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(json(Map.of("is_inquiry_channel", true))), teamPrivateChannelId);
        }

        @Test
        @DisplayName("POST /channels/{id}/icon/upload-url")
        void アイコンURL発行() throws Exception {
            assertConcealedAsChannelNotFound(id -> post("/api/v1/chat/channels/{id}/icon/upload-url", id)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(json(Map.of("file_name", "a.png", "content_type", "image/png", "file_size", 100))),
                    teamPrivateChannelId);
        }

        @Test
        @DisplayName("POST /channels/{id}/membership-invite")
        void 承諾型招待() throws Exception {
            assertConcealedAsChannelNotFound(id -> post("/api/v1/chat/channels/{id}/membership-invite", id)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(json(Map.of("scopeType", "TEAM", "scopeId", teamId))), dmChannelId);
        }

        @Test
        @DisplayName("POST /files/upload-url（本文の channelId）")
        void 添付URL発行() throws Exception {
            assertConcealedAsChannelNotFound(id -> post("/api/v1/chat/files/upload-url")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(json(Map.of("channelId", id, "fileName", "a.txt",
                            "contentType", "text/plain", "fileSize", 10))), dmChannelId);
        }

        @Test
        @DisplayName("POST /channels/{id}/read（既読）・PATCH settings・PATCH members/me は不在と同一応答")
        void 個人設定系() throws Exception {
            assertSameAsMissing(id -> post("/api/v1/chat/channels/{id}/read", id), dmChannelId);
            assertSameAsMissing(id -> patch("/api/v1/chat/channels/{id}/settings", id)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(json(Map.of("isMuted", true))), dmChannelId);
            assertSameAsMissing(id -> patch("/api/v1/chat/channels/{id}/members/me", id)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(json(Map.of("isMuted", true))), dmChannelId);
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 2. メッセージ ID 指定系: 部外者の応答 ＝ 不在メッセージ ID の応答
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("メッセージID指定系: 部外者への応答は不在IDと完全一致（404 CHAT_002）")
    class MessageIdEndpoints {

        @Test
        @DisplayName("PATCH /messages/{id}（編集）")
        void 編集() throws Exception {
            assertConcealedAsMessageNotFound(id -> patch("/api/v1/chat/messages/{id}", id)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(json(Map.of("body", "改ざん"))));
        }

        @Test
        @DisplayName("DELETE /messages/{id}（削除）")
        void 削除() throws Exception {
            assertConcealedAsMessageNotFound(id -> delete("/api/v1/chat/messages/{id}", id));
        }

        @Test
        @DisplayName("GET /messages/{id}/thread")
        void スレッド() throws Exception {
            assertConcealedAsMessageNotFound(id -> get("/api/v1/chat/messages/{id}/thread", id));
        }

        @Test
        @DisplayName("POST /messages/{id}/pin")
        void ピン() throws Exception {
            assertConcealedAsMessageNotFound(id -> post("/api/v1/chat/messages/{id}/pin", id)
                    .param("pinned", "true"));
        }

        @Test
        @DisplayName("POST /messages/{id}/forward（転送先が不在でも転送元の秘匿が先）")
        void 転送() throws Exception {
            assertConcealedAsMessageNotFound(id -> post("/api/v1/chat/messages/{id}/forward", id)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(json(Map.of("targetChannelId", MISSING_ID))));
        }

        @Test
        @DisplayName("POST /messages/{id}/reactions")
        void リアクション追加() throws Exception {
            assertConcealedAsMessageNotFound(id -> post("/api/v1/chat/messages/{id}/reactions", id)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(json(Map.of("emoji", "👍"))));
        }

        @Test
        @DisplayName("DELETE /messages/{id}/reactions")
        void リアクション削除() throws Exception {
            assertConcealedAsMessageNotFound(id -> delete("/api/v1/chat/messages/{id}/reactions", id)
                    .param("emoji", "👍"));
        }

        @Test
        @DisplayName("POST /bookmarks（本文の messageId）")
        void ブックマーク() throws Exception {
            assertConcealedAsMessageNotFound(id -> post("/api/v1/chat/bookmarks")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(json(Map.of("messageId", id))));
        }

        @Test
        @DisplayName("POST /messages/{id}/migrate-to-board")
        void 掲示板移行() throws Exception {
            assertConcealedAsMessageNotFound(id -> post("/api/v1/chat/messages/{id}/migrate-to-board", id)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(json(Map.of("boardScopeId", teamId, "scopeType", "TEAM",
                            "categoryId", 1, "title", "移行"))));
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 3. 存在を知り得る利用者の権限不足は 403 のまま（404 に化けない）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("存在を知り得る利用者の権限不足は403のまま")
    class AwareUserStillForbidden {

        @Test
        @DisplayName("チャンネルの一般メンバーが他人のメッセージを編集すると403 CHAT_006")
        void 他人の編集は403() throws Exception {
            setAuthentication(plainMemberId);
            mockMvc.perform(patch("/api/v1/chat/messages/{id}", ownerMessageId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(json(Map.of("body", "改ざん"))))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.error.code").value("CHAT_006"));
        }

        @Test
        @DisplayName("チャンネルの一般メンバーが他人のメッセージを削除すると403 CHAT_007")
        void 他人の削除は403() throws Exception {
            setAuthentication(plainMemberId);
            mockMvc.perform(delete("/api/v1/chat/messages/{id}", ownerMessageId))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.error.code").value("CHAT_007"));
        }

        @Test
        @DisplayName("一般メンバーがメンバー追加すると403 CHAT_005（存在は既知）")
        void 一般メンバーのメンバー追加は403() throws Exception {
            setAuthentication(plainMemberId);
            mockMvc.perform(post("/api/v1/chat/channels/{id}/members", teamPublicChannelId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(json(Map.of("userIds", List.of(teamAdminId)))))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.error.code").value("CHAT_005"));
        }

        @Test
        @DisplayName("同チームの未参加者が公開チャンネルの本文を読むと403 CHAT_005（公開チャンネルの存在は既知）")
        void 公開チャンネルの未参加チームメンバーは403() throws Exception {
            setAuthentication(teamAdminId);
            mockMvc.perform(get("/api/v1/chat/channels/{id}/messages", teamPublicChannelId))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.error.code").value("CHAT_005"));
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 4. メッセージ削除権限（F04.2 §5: 投稿者本人 or チーム/組織 ADMIN or チャンネル OWNER/ADMIN）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("メッセージ削除権限（F04.2 §5）")
    class DeletePermission {

        @Test
        @DisplayName("投稿者本人は自分のメッセージを削除できる（204）")
        void 本人は削除できる() throws Exception {
            setAuthentication(plainMemberId);
            mockMvc.perform(delete("/api/v1/chat/messages/{id}", memberMessageId))
                    .andExpect(status().isNoContent());
        }

        @Test
        @DisplayName("チャンネル OWNER は他人のメッセージを削除できる（204）")
        void チャンネルOWNERは削除できる() throws Exception {
            setAuthentication(ownerId);
            mockMvc.perform(delete("/api/v1/chat/messages/{id}", memberMessageId))
                    .andExpect(status().isNoContent());
        }

        @Test
        @DisplayName("チーム ADMIN はチャンネル未参加でもチームチャンネルの他人のメッセージを削除できる（204）")
        void チームADMINは削除できる() throws Exception {
            setAuthentication(teamAdminId);
            mockMvc.perform(delete("/api/v1/chat/messages/{id}", memberMessageId))
                    .andExpect(status().isNoContent());
        }

        @Test
        @DisplayName("チーム ADMIN でも他人の DM のメッセージは削除できず、不在と同一の404")
        void チームADMINでもDMは秘匿() throws Exception {
            setAuthentication(teamAdminId);
            mockMvc.perform(delete("/api/v1/chat/messages/{id}", dmMessageId))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code").value("CHAT_002"));
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // ヘルパー
    // ═════════════════════════════════════════════════════════════════════

    private void assertConcealedAsChannelNotFound(
            LongFunction<MockHttpServletRequestBuilder> request, Long hiddenChannelId) throws Exception {
        JsonNode hidden = assertSameAsMissing(request, hiddenChannelId);
        assertThat(hidden.path("status").asInt()).as("越境の status").isEqualTo(404);
        assertThat(hidden.path("code").asText()).as("越境の error.code").isEqualTo("CHAT_001");
    }

    private void assertConcealedAsMessageNotFound(
            LongFunction<MockHttpServletRequestBuilder> request) throws Exception {
        JsonNode hidden = assertSameAsMissing(request, dmMessageId);
        assertThat(hidden.path("status").asInt()).as("越境の status").isEqualTo(404);
        assertThat(hidden.path("code").asText()).as("越境の error.code").isEqualTo("CHAT_002");
    }

    /**
     * 部外者が実在 ID を叩いた応答と不在 ID を叩いた応答の status・error.code・error.message が
     * 一致することを検証し、実在 ID 側の要約を返す。
     */
    private JsonNode assertSameAsMissing(
            LongFunction<MockHttpServletRequestBuilder> request, Long hiddenId) throws Exception {
        setAuthentication(outsiderId);
        JsonNode hidden = summarize(mockMvc.perform(request.apply(hiddenId)).andReturn().getResponse());
        setAuthentication(outsiderId);
        JsonNode missing = summarize(mockMvc.perform(request.apply(MISSING_ID)).andReturn().getResponse());
        assertThat(hidden).as("越境（実在ID）と不在IDの応答は status・code・message まで一致すること")
                .isEqualTo(missing);
        assertThat(hidden.path("status").asInt()).as("越境が成功してはならない").isGreaterThanOrEqualTo(400);
        return hidden;
    }

    private JsonNode summarize(MockHttpServletResponse response) throws Exception {
        String body = response.getContentAsString(StandardCharsets.UTF_8);
        JsonNode root = body.isBlank() ? objectMapper.createObjectNode() : objectMapper.readTree(body);
        var node = objectMapper.createObjectNode();
        node.put("status", response.getStatus());
        node.put("code", root.path("error").path("code").asText(null));
        node.put("message", root.path("error").path("message").asText(null));
        return node;
    }

    /** リクエスト本文を JSON 化する（ラムダ内で使うため検査例外を投げない）。 */
    // ═════════════════════════════════════════════════════════════════════
    // CMP-261227-2127: 所属の無い SYSTEM_ADMIN は部外者と同一の応答（docs/security/03 §3.6）
    // ═════════════════════════════════════════════════════════════════════

    private enum HiddenChannel { DM, TEAM_PRIVATE, TEAM_PUBLIC }

    private enum SysAdminOperation {
        DETAIL, MESSAGES, SEARCH, THREADS, POST_MESSAGE, JOIN, ADD_MEMBER, REMOVE_MEMBER, CHANGE_ROLE
    }

    private enum EventChatScope { ORGANIZATION, PUBLIC_TEAM }

    static Stream<Arguments> sysAdminCases() {
        return Stream.of(SysAdminOperation.values())
                .flatMap(op -> Stream.of(HiddenChannel.values()).map(c -> Arguments.of(op, c)));
    }

    @ParameterizedTest(name = "{0} × {1}")
    @MethodSource("sysAdminCases")
    @DisplayName("AC-1・AC-4: 所属なし SYSTEM_ADMIN の応答は部外者・不在IDと完全一致（404 CHAT_001）")
    void システム管理者は部外者と同一(SysAdminOperation operation, HiddenChannel hidden) throws Exception {
        Long channelId = switch (hidden) {
            case DM -> dmChannelId;
            case TEAM_PRIVATE -> teamPrivateChannelId;
            case TEAM_PUBLIC -> teamPublicChannelId;
        };
        assertSysAdminConcealed(id -> sysAdminRequest(operation, id), channelId);
    }

    @Test
    @DisplayName("AC-2: 非公開チームの EVENT_CHAT 詳細は SYSTEM_ADMIN にも不在と同一")
    void 非公開チームのイベントチャット詳細はシステム管理者にも秘匿() throws Exception {
        Long privateTeamId = insertTeam("非公開イベントチーム-" + System.nanoTime());
        em.createNativeQuery("UPDATE teams SET visibility = 'MEMBERS_AND_ABOVE' WHERE id = :id")
                .setParameter("id", privateTeamId).executeUpdate();
        Long channelId = saveEventChat(EventScopeType.TEAM, privateTeamId);
        assertSysAdminConcealed(id -> get("/api/v1/chat/channels/{id}", id), channelId);
    }

    @ParameterizedTest
    @EnumSource(EventChatScope.class)
    @DisplayName("AC-3: 開放中の EVENT_CHAT は詳細も本文も SYSTEM_ADMIN と部外者で同一")
    void 開放中のイベントチャットは部外者と同一(EventChatScope scope) throws Exception {
        assertEventChatSameAsOutsider(scope);
    }

    @ParameterizedTest
    @EnumSource(EventChatScope.class)
    @ExtendedScopeClosed
    @DisplayName("AC-3: 閉鎖中の EVENT_CHAT は詳細も本文も SYSTEM_ADMIN と部外者で同一")
    void 閉鎖中のイベントチャットは部外者と同一(EventChatScope scope) throws Exception {
        assertEventChatSameAsOutsider(scope);
    }

    @Test
    @DisplayName("AC-5: メンバー・スコープADMIN・公開チャンネル未参加者の詳細応答は不変")
    void 所属者の応答は不変() throws Exception {
        Long teammateId = insertUser("conceal-teammate@example.com");
        MembershipTestHelper.insertMembership(em, teammateId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        assertThat(detailAs(ownerId, teamPrivateChannelId).path("status").asInt()).isEqualTo(200);
        assertThat(detailAs(teamAdminId, teamPrivateChannelId).path("code").asText()).isEqualTo("CHAT_005");
        assertThat(detailAs(teammateId, teamPublicChannelId).path("code").asText()).isEqualTo("CHAT_005");
        assertThat(detailAs(teammateId, teamPrivateChannelId).path("code").asText()).isEqualTo("CHAT_001");
    }

    private JsonNode detailAs(Long userId, Long channelId) throws Exception {
        setAuthentication(userId);
        return summarize(mockMvc.perform(get("/api/v1/chat/channels/{id}", channelId)).andReturn().getResponse());
    }

    /** 詳細応答の status・error・data まで含めた比較用の要約（2xx でも中身の差を検出する）。 */
    private JsonNode fullDetailAs(Long userId, Long channelId) throws Exception {
        setAuthentication(userId);
        MockHttpServletResponse response =
                mockMvc.perform(get("/api/v1/chat/channels/{id}", channelId)).andReturn().getResponse();
        var node = (com.fasterxml.jackson.databind.node.ObjectNode) summarize(response);
        node.set("data", objectMapper.readTree(response.getContentAsString(StandardCharsets.UTF_8)).path("data"));
        return node;
    }

    private MockHttpServletRequestBuilder sysAdminRequest(SysAdminOperation operation, long id) {
        return switch (operation) {
            case DETAIL -> get("/api/v1/chat/channels/{id}", id);
            case MESSAGES -> get("/api/v1/chat/channels/{id}/messages", id);
            case SEARCH -> get("/api/v1/chat/channels/{id}/messages/search", id).param("keyword", "本文");
            case THREADS -> get("/api/v1/chat/channels/{id}/threads", id);
            case POST_MESSAGE -> post("/api/v1/chat/channels/{id}/messages", id)
                    .contentType(MediaType.APPLICATION_JSON).content(json(Map.of("body", "侵入")));
            case JOIN -> post("/api/v1/chat/channels/{id}/join", id);
            case ADD_MEMBER -> post("/api/v1/chat/channels/{id}/members", id)
                    .contentType(MediaType.APPLICATION_JSON).content(json(Map.of("userIds", List.of(outsiderId))));
            case REMOVE_MEMBER -> delete("/api/v1/chat/channels/{id}/members/{uid}", id, ownerId);
            case CHANGE_ROLE -> patch("/api/v1/chat/channels/{id}/members/{uid}/role", id, ownerId)
                    .contentType(MediaType.APPLICATION_JSON).content(json(Map.of("role", "ADMIN")));
        };
    }

    /** SYSTEM_ADMIN の応答が、同じ実在IDへの部外者の応答・不在IDの応答と一致し、404 CHAT_001 であること。 */
    private void assertSysAdminConcealed(
            LongFunction<MockHttpServletRequestBuilder> request, Long hiddenChannelId) throws Exception {
        setAuthentication(systemAdminId);
        JsonNode admin = summarize(mockMvc.perform(request.apply(hiddenChannelId)).andReturn().getResponse());
        setAuthentication(systemAdminId);
        JsonNode adminMissing = summarize(mockMvc.perform(request.apply(MISSING_ID)).andReturn().getResponse());
        JsonNode outsider = assertSameAsMissing(request, hiddenChannelId);
        assertAll(
                () -> assertThat(admin).as("SYSTEM_ADMIN と部外者").isEqualTo(outsider),
                () -> assertThat(admin).as("SYSTEM_ADMIN の実在IDと不在ID").isEqualTo(adminMissing),
                () -> assertThat(admin.path("status").asInt()).as("status").isEqualTo(404),
                () -> assertThat(admin.path("code").asText()).as("error.code").isEqualTo("CHAT_001"));
    }

    // ═════════════════════════════════════════════════════════════════════
    // CMP-261229-2358: 所属の無い SYSTEM_ADMIN のチャンネル管理・他人のメッセージ削除も部外者と同一
    // （docs/security/03 §3.6。拒否は書き込み tx より前なので、DB も監査ログも一切動かない）
    // ═════════════════════════════════════════════════════════════════════

    private enum SysAdminAdminOperation { UPDATE, DELETE, ARCHIVE, UNARCHIVE, CONVERT_TO_GROUP, INQUIRY }

    private enum HiddenMessage { TEAM_PUBLIC, DM }

    /** 部長（未参加のチーム ADMIN）・チャンネル OWNER・一般所属者の既存の応答（AC-6・AC-7 の回帰）。 */
    private enum AdminOpRegression {
        TEAM_ADMIN_UPDATE_PRIVATE(200, null),
        TEAM_ADMIN_ARCHIVE_PRIVATE(200, null),
        TEAM_ADMIN_UNARCHIVE_PRIVATE(200, null),
        TEAM_ADMIN_INQUIRY_PRIVATE(200, null),
        DM_OWNER_UPDATE(200, null),
        TEAM_MEMBER_UPDATE_PUBLIC(403, "COMMON_002"),
        TEAM_MEMBER_INQUIRY_PUBLIC(403, "COMMON_002"),
        DM_NON_OWNER_UPDATE(403, "CHAT_005");

        private final int status;
        private final String code;

        AdminOpRegression(int status, String code) {
            this.status = status;
            this.code = code;
        }
    }

    static Stream<Arguments> sysAdminAdminCases() {
        return Stream.of(SysAdminAdminOperation.values())
                .flatMap(op -> Stream.of(HiddenChannel.values())
                        // グループ変換は DM だけの操作
                        .filter(c -> op != SysAdminAdminOperation.CONVERT_TO_GROUP || c == HiddenChannel.DM)
                        .map(c -> Arguments.of(op, c)));
    }

    @ParameterizedTest(name = "{0} × {1}")
    @MethodSource("sysAdminAdminCases")
    @DisplayName("CMP-261229-2358 AC-1・AC-2・AC-5: 所属なし SYSTEM_ADMIN のチャンネル管理は部外者・不在IDと完全一致"
            + "（404 CHAT_001）で、チャンネル行は不変")
    void システム管理者のチャンネル管理は部外者と同一(SysAdminAdminOperation operation, HiddenChannel hidden)
            throws Exception {
        Long channelId = hiddenChannelId(hidden);
        if (operation == SysAdminAdminOperation.UNARCHIVE) {
            archiveChannelRow(channelId); // 解除が成功しうる状態にしておく（成功すれば行の変化で検出する）
        }
        String before = adminOpChannelState(channelId);

        setAuthentication(systemAdminId);
        JsonNode admin = summarize(mockMvc.perform(sysAdminAdminRequest(operation, channelId))
                .andReturn().getResponse());
        String afterAdmin = adminOpChannelState(channelId);
        setAuthentication(systemAdminId);
        JsonNode adminMissing = summarize(mockMvc.perform(sysAdminAdminRequest(operation, MISSING_ID))
                .andReturn().getResponse());
        JsonNode outsider = assertSameAsMissing(id -> sysAdminAdminRequest(operation, id), channelId);

        assertAll(
                () -> assertThat(admin).as("SYSTEM_ADMIN と部外者").isEqualTo(outsider),
                () -> assertThat(admin).as("SYSTEM_ADMIN の実在IDと不在ID").isEqualTo(adminMissing),
                () -> assertThat(admin.path("status").asInt()).as("status").isEqualTo(404),
                () -> assertThat(admin.path("code").asText()).as("error.code").isEqualTo("CHAT_001"),
                () -> assertThat(afterAdmin)
                        .as("name|is_archived|deleted_at|channel_type|is_inquiry_channel は不変")
                        .isEqualTo(before));
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(HiddenMessage.class)
    @DisplayName("CMP-261229-2358 AC-3・AC-5: 所属なし SYSTEM_ADMIN の他人のメッセージ削除は部外者・不在IDと完全一致"
            + "（404 CHAT_002）で、削除されず監査ログも出ない")
    void システム管理者の他人のメッセージ削除は部外者と同一(HiddenMessage hidden) throws Exception {
        Long messageId = hidden == HiddenMessage.DM ? dmMessageId : memberMessageId;
        LongFunction<MockHttpServletRequestBuilder> request = id -> delete("/api/v1/chat/messages/{id}", id);

        JsonNode admin;
        JsonNode adminMissing;
        Object deletedAtAfterAdmin;
        List<String> auditLogs;
        try (ModerationAuditLog audit = ModerationAuditLog.attach()) {
            setAuthentication(systemAdminId);
            admin = summarize(mockMvc.perform(request.apply(messageId)).andReturn().getResponse());
            deletedAtAfterAdmin = messageDeletedAt(messageId);
            setAuthentication(systemAdminId);
            adminMissing = summarize(mockMvc.perform(request.apply(MISSING_ID)).andReturn().getResponse());
            auditLogs = audit.messages();
        }
        JsonNode outsider = assertSameAsMissing(request, messageId);

        assertAll(
                () -> assertThat(admin).as("SYSTEM_ADMIN と部外者").isEqualTo(outsider),
                () -> assertThat(admin).as("SYSTEM_ADMIN の実在IDと不在ID").isEqualTo(adminMissing),
                () -> assertThat(admin.path("status").asInt()).as("status").isEqualTo(404),
                () -> assertThat(admin.path("code").asText()).as("error.code").isEqualTo("CHAT_002"),
                () -> assertThat(deletedAtAfterAdmin).as("chat_messages.deleted_at は NULL のまま").isNull(),
                () -> assertThat(auditLogs).as("CHAT_MESSAGE_DELETED_BY_ADMIN ログは出ない").isEmpty());
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(AdminOpRegression.class)
    @DisplayName("CMP-261229-2358 AC-6・AC-7: 部長・DM の OWNER・一般所属者の管理操作の応答は従来どおり")
    void チャンネル管理の既存の応答は不変(AdminOpRegression scenario) throws Exception {
        Long actor = switch (scenario) {
            case TEAM_ADMIN_UPDATE_PRIVATE, TEAM_ADMIN_ARCHIVE_PRIVATE, TEAM_ADMIN_UNARCHIVE_PRIVATE,
                    TEAM_ADMIN_INQUIRY_PRIVATE -> teamAdminId;
            case DM_OWNER_UPDATE -> ownerId;
            case TEAM_MEMBER_UPDATE_PUBLIC, TEAM_MEMBER_INQUIRY_PUBLIC -> plainMemberId;
            case DM_NON_OWNER_UPDATE -> dmPartnerId;
        };
        SysAdminAdminOperation operation = switch (scenario) {
            case TEAM_ADMIN_ARCHIVE_PRIVATE -> SysAdminAdminOperation.ARCHIVE;
            case TEAM_ADMIN_UNARCHIVE_PRIVATE -> SysAdminAdminOperation.UNARCHIVE;
            case TEAM_ADMIN_INQUIRY_PRIVATE, TEAM_MEMBER_INQUIRY_PUBLIC -> SysAdminAdminOperation.INQUIRY;
            default -> SysAdminAdminOperation.UPDATE;
        };
        Long channelId = switch (scenario) {
            case DM_OWNER_UPDATE, DM_NON_OWNER_UPDATE -> dmChannelId;
            case TEAM_MEMBER_UPDATE_PUBLIC, TEAM_MEMBER_INQUIRY_PUBLIC -> teamPublicChannelId;
            default -> teamPrivateChannelId;
        };
        if (operation == SysAdminAdminOperation.UNARCHIVE) {
            archiveChannelRow(channelId);
        }

        setAuthentication(actor);
        JsonNode response = summarize(mockMvc.perform(sysAdminAdminRequest(operation, channelId))
                .andReturn().getResponse());

        assertAll(
                () -> assertThat(response.path("status").asInt()).as("status: %s", response).isEqualTo(scenario.status),
                () -> assertThat(response.path("code").isNull() ? null : response.path("code").asText())
                        .as("error.code").isEqualTo(scenario.code));
    }

    @Test
    @DisplayName("CMP-261229-2358 AC-6: 部長（未参加のチーム ADMIN）は非公開チャンネルの他人の投稿を削除でき（204）、監査ログが出る")
    void 部長は非公開チャンネルの他人の投稿を削除できる() throws Exception {
        Long messageId = saveMessage(teamPrivateChannelId, ownerId, "非公開チャンネルの投稿");
        em.flush();
        em.clear();
        int status;
        List<String> auditLogs;
        try (ModerationAuditLog audit = ModerationAuditLog.attach()) {
            setAuthentication(teamAdminId);
            status = mockMvc.perform(delete("/api/v1/chat/messages/{id}", messageId)).andReturn().getResponse().getStatus();
            auditLogs = audit.messages();
        }
        Object deletedAt = messageDeletedAt(messageId);
        assertAll(
                () -> assertThat(status).as("status").isEqualTo(204),
                () -> assertThat(deletedAt).as("deleted_at").isNotNull(),
                // ログ採取の仕組みが働いていること（SYSTEM_ADMIN 側の「0 件」を偽 green にしない）
                () -> assertThat(auditLogs).as("CHAT_MESSAGE_DELETED_BY_ADMIN ログ").hasSize(1));
    }

    private Long hiddenChannelId(HiddenChannel hidden) {
        return switch (hidden) {
            case DM -> dmChannelId;
            case TEAM_PRIVATE -> teamPrivateChannelId;
            case TEAM_PUBLIC -> teamPublicChannelId;
        };
    }

    private MockHttpServletRequestBuilder sysAdminAdminRequest(SysAdminAdminOperation operation, long id) {
        return switch (operation) {
            case UPDATE -> patch("/api/v1/chat/channels/{id}", id)
                    .contentType(MediaType.APPLICATION_JSON).content(json(Map.of("name", "乗っ取り")));
            case DELETE -> delete("/api/v1/chat/channels/{id}", id);
            case ARCHIVE -> post("/api/v1/chat/channels/{id}/archive", id);
            case UNARCHIVE -> delete("/api/v1/chat/channels/{id}/archive", id);
            case CONVERT_TO_GROUP -> post("/api/v1/chat/channels/{id}/convert-to-group", id);
            case INQUIRY -> patch("/api/v1/chat/channels/{id}/inquiry", id)
                    .contentType(MediaType.APPLICATION_JSON).content(json(Map.of("is_inquiry_channel", true)));
        };
    }

    private void archiveChannelRow(Long channelId) {
        em.flush();
        em.createNativeQuery("UPDATE chat_channels SET is_archived = 1 WHERE id = :id")
                .setParameter("id", channelId).executeUpdate();
        em.clear();
    }

    /** name|is_archived|deleted_at|channel_type|is_inquiry_channel（管理操作で動きうる列）。 */
    private String adminOpChannelState(Long channelId) {
        em.flush();
        em.clear();
        return em.createNativeQuery("SELECT CAST(CONCAT_WS('|', IFNULL(name, '-'), is_archived + 0, "
                        + "IFNULL(deleted_at, '-'), channel_type, is_inquiry_channel + 0) AS CHAR) "
                        + "FROM chat_channels WHERE id = :id")
                .setParameter("id", channelId).getSingleResult().toString();
    }

    private Object messageDeletedAt(Long messageId) {
        em.flush();
        em.clear();
        return em.createNativeQuery("SELECT deleted_at FROM chat_messages WHERE id = :id")
                .setParameter("id", messageId).getSingleResult();
    }

    /** {@code ChatMessageFacade} の CHAT_MESSAGE_DELETED_BY_ADMIN 監査ログを採取する。 */
    private static final class ModerationAuditLog implements AutoCloseable {
        private final ch.qos.logback.classic.Logger logger;
        private final ch.qos.logback.classic.Level originalLevel;
        private final ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> appender =
                new ch.qos.logback.core.read.ListAppender<>();

        private ModerationAuditLog() {
            logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(
                    com.mannschaft.app.chat.service.ChatMessageFacade.class);
            originalLevel = logger.getLevel();
            logger.setLevel(ch.qos.logback.classic.Level.INFO);
            appender.start();
            logger.addAppender(appender);
        }

        static ModerationAuditLog attach() {
            return new ModerationAuditLog();
        }

        List<String> messages() {
            return appender.list.stream().map(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage)
                    .filter(message -> message.startsWith("CHAT_MESSAGE_DELETED_BY_ADMIN"))
                    .toList();
        }

        @Override
        public void close() {
            logger.detachAppender(appender);
            appender.stop();
            logger.setLevel(originalLevel);
        }
    }

    private void assertEventChatSameAsOutsider(EventChatScope scope) throws Exception {
        Long channelId;
        if (scope == EventChatScope.ORGANIZATION) {
            String suffix = java.util.UUID.randomUUID().toString();
            OrganizationEntity org = OrganizationEntity.builder().name("イベント組織-" + suffix)
                    .slug("ev-" + suffix.substring(0, 8)).orgType(OrganizationEntity.OrgType.OTHER)
                    .visibility(OrganizationEntity.Visibility.PUBLIC)
                    .hierarchyVisibility(OrganizationEntity.HierarchyVisibility.NONE)
                    .supporterEnabled(true).lifecycleStatus(OrganizationEntity.LifecycleStatus.ACTIVE).build();
            em.persist(org);
            em.flush();
            channelId = saveEventChat(EventScopeType.ORGANIZATION, org.getId());
        } else {
            channelId = saveEventChat(EventScopeType.TEAM, teamId);
        }
        JsonNode adminDetail = fullDetailAs(systemAdminId, channelId);
        JsonNode outsiderDetail = fullDetailAs(outsiderId, channelId);
        setAuthentication(systemAdminId);
        JsonNode adminMessages = summarize(mockMvc.perform(
                get("/api/v1/chat/channels/{id}/messages", channelId)).andReturn().getResponse());
        setAuthentication(outsiderId);
        JsonNode outsiderMessages = summarize(mockMvc.perform(
                get("/api/v1/chat/channels/{id}/messages", channelId)).andReturn().getResponse());
        assertAll(
                () -> assertThat(adminDetail).as("詳細").isEqualTo(outsiderDetail),
                () -> assertThat(adminMessages).as("本文").isEqualTo(outsiderMessages),
                () -> assertThat(outsiderMessages.path("code").asText()).as("部外者の本文").isEqualTo("CHAT_001"));
    }

    private Long saveEventChat(EventScopeType scopeType, Long scopeId) {
        Long eventId = eventRepository.saveAndFlush(EventEntity.builder()
                .scopeType(scopeType).scopeId(scopeId)
                .slug("conceal-ev-" + java.util.UUID.randomUUID().toString().substring(0, 8))
                .status(EventStatus.REGISTRATION_OPEN)
                .visibility(EventVisibility.MEMBERS_ONLY)
                .isApprovalRequired(false)
                .build()).getId();
        Long channelId = channelRepository.saveAndFlush(ChatChannelEntity.builder()
                .channelType(ChannelType.EVENT_CHAT)
                .teamId(scopeType == EventScopeType.TEAM ? scopeId : null)
                .organizationId(scopeType == EventScopeType.ORGANIZATION ? scopeId : null)
                .name("秘匿イベントチャット").isPrivate(false)
                .sourceType("EVENT").sourceId(eventId).createdBy(ownerId).build()).getId();
        saveMessage(channelId, ownerId, "イベントの本文");
        em.flush();
        return channelId;
    }

    private String json(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException("リクエスト本文の JSON 化に失敗", e);
        }
    }

    @ParameterizedTest
    @EnumSource(ScopeLifecycleKind.class)
    @DisplayName("CMP-261004-1821 chat更新: 実認可後に親削除が先行commitしたら404でチャンネル不変")
    void scopeLifecycle_削除先行の単一親更新は保存しない(ScopeLifecycleKind kind) throws Exception {
        TestTransaction.end(); // 通常fixtureはrollbackし、この試験専用の小さいfixtureだけをcommitする。
        RaceChannel fixture = raceChannel(kind);
        Map<String, Object> before = channelSnapshot(fixture);
        try (var interception = ScopeLifecycleRaceProbe.afterCall(channelFacade, "channelAccessGuard",
                "requireChannelAdminAccess", args -> ((ChatChannelEntity) args[0]).getId().equals(fixture.channel()),
                () -> {
                    assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
                    deleteRaceParent(fixture);
                })) {
            setAuthentication(fixture.admin());
            var response = mockMvc.perform(patch("/api/v1/chat/channels/{id}", fixture.channel())
                            .contentType(MediaType.APPLICATION_JSON).content(json(Map.of("name", "削除後更新禁止"))))
                    .andReturn().getResponse();
            assertAll(
                    () -> assertThat(interception.invoked()).isTrue(),
                    () -> assertThat(response.getStatus()).isEqualTo(404),
                    () -> assertThat(objectMapper.readTree(response.getContentAsString(StandardCharsets.UTF_8))
                            .path("error").path("code").asText()).isEqualTo("CHAT_001"),
                    () -> assertThat(channelSnapshot(fixture)).isEqualTo(before),
                    () -> assertThat(deletedRaceParents(fixture)).isEqualTo(1L));
        } finally {
            cleanupRaceChannel(fixture);
        }
    }

    @ParameterizedTest
    @EnumSource(ScopeLifecycleKind.class)
    @DisplayName("CMP-261004-1821 chat更新: 保存先行なら実親削除は保存commitまで共通行で待機する")
    void scopeLifecycle_保存先行の単一親更新は削除を待たせる(ScopeLifecycleKind kind) throws Exception {
        TestTransaction.end();
        RaceChannel fixture = raceChannel(kind);
        var executor = Executors.newFixedThreadPool(2);
        try {
            var response = ScopeLifecycleRaceTestSupport.businessBeforeDeletion(executor, transactionManager, em,
                    sql -> sql.startsWith("update chat_channels "), () -> {
                        try {
                            setAuthentication(fixture.admin());
                            return mockMvc.perform(patch("/api/v1/chat/channels/{id}", fixture.channel())
                                            .contentType(MediaType.APPLICATION_JSON)
                                            .content(json(Map.of("name", "保存先行更新"))))
                                    .andReturn().getResponse();
                        } catch (Exception failure) {
                            throw new IllegalStateException(failure);
                        } finally {
                            SecurityContextHolder.clearContext();
                        }
                    }, () -> deleteRaceParent(fixture));
            assertThat(response.getStatus()).isEqualTo(200);
            assertThat(channelSnapshot(fixture).get("name")).isEqualTo("保存先行更新");
        } finally {
            executor.shutdownNow();
            try {
                assertThat(executor.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
            } finally {
                cleanupRaceChannel(fixture);
            }
        }
    }

    private enum MessageWrite {
        SEND(201), EDIT(200), PIN(200), UNPIN(200), DELETE(204),
        ADD_REACTION(201), REMOVE_REACTION(204), BOOKMARK(201);

        private final int successStatus;

        MessageWrite(int successStatus) {
            this.successStatus = successStatus;
        }

        boolean isMessageWrite(String sql) {
            return switch (this) {
                case SEND -> sql.startsWith("insert into chat_messages");
                case ADD_REACTION -> sql.startsWith("insert into chat_message_reactions");
                case REMOVE_REACTION -> sql.startsWith("delete from chat_message_reactions")
                        || sql.startsWith("update chat_messages ");
                case BOOKMARK -> sql.startsWith("insert into chat_message_bookmarks");
                default -> sql.startsWith("update chat_messages ");
            };
        }
    }

    private static Stream<Arguments> messageWrites() {
        return Stream.of(ScopeLifecycleKind.values())
                .flatMap(kind -> Stream.of(MessageWrite.values()).map(write -> Arguments.of(kind, write)));
    }

    @ParameterizedTest
    @MethodSource("messageWrites")
    @DisplayName("親削除が先に確定するとチャットメッセージの書き込みは保存されない")
    void messageLifecycle_deletionFirst(ScopeLifecycleKind kind, MessageWrite write) {
        TestTransaction.end();
        RaceChannel fixture = raceChannel(kind);
        try {
            Long message = seedMessageRace(fixture, write);
            var before = messageRaceRows(fixture);
            AtomicBoolean parentDeleted = new AtomicBoolean();
            MockHttpServletResponse response;
            try (var capture = SqlIntentCounter.captureCurrentThread(sql -> {
                String normalized = sql.toLowerCase(Locale.ROOT).stripLeading();
                if ((write.isMessageWrite(normalized) || normalized.startsWith("insert into scope_lifecycle_locks"))
                        && parentDeleted.compareAndSet(false, true)) {
                    TransactionTemplate tx = new TransactionTemplate(transactionManager);
                    tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
                    tx.executeWithoutResult(status -> deleteRaceParent(fixture));
                }
            })) {
                response = runMessageWrite(fixture, message, write);
            }
            assertAll(
                    () -> assertThat(parentDeleted).isTrue(),
                    () -> assertThat(deletedRaceParents(fixture)).isEqualTo(1),
                    () -> assertThat(response.getStatus()).isEqualTo(404),
                    () -> assertThat(summarize(response).path("code").asText())
                            .isEqualTo(write == MessageWrite.SEND ? "CHAT_001" : "CHAT_002"),
                    () -> assertThat(messageRaceRows(fixture)).isEqualTo(before));
        } finally {
            cleanupRaceChannel(fixture);
        }
    }

    @ParameterizedTest
    @MethodSource("messageWrites")
    @DisplayName("チャットメッセージの保存が先なら親削除は共通行で保存確定を待つ")
    void messageLifecycle_writeFirst(ScopeLifecycleKind kind, MessageWrite write) throws Exception {
        TestTransaction.end();
        RaceChannel fixture = raceChannel(kind);
        try (var executor = Executors.newFixedThreadPool(2)) {
            Long message = seedMessageRace(fixture, write);
            var response = ScopeLifecycleRaceTestSupport.businessBeforeDeletion(executor, transactionManager, em,
                    sql -> write.isMessageWrite(sql.stripLeading()),
                    () -> runMessageWrite(fixture, message, write), () -> deleteRaceParent(fixture));
            assertThat(response.getStatus()).isEqualTo(write.successStatus);
            var rows = messageRaceRows(fixture);
            switch (write) {
                case SEND -> assertThat(rows).extracting(row -> row.get("body")).containsExactly("競合前", "競合後");
                case EDIT -> assertThat(rows.getFirst().get("body")).isEqualTo("競合後");
                case PIN -> assertThat(rows.getFirst().get("is_pinned")).isEqualTo(true);
                case UNPIN -> assertThat(rows.getFirst().get("is_pinned")).isEqualTo(false);
                case DELETE -> assertThat(rows.getFirst().get("deleted_at")).isNotNull();
                case ADD_REACTION -> {
                    assertThat(rows.getFirst().get("reaction_count")).isEqualTo(1);
                    assertThat(rows.getFirst().get("reaction_rows")).isEqualTo(1L);
                }
                case REMOVE_REACTION -> {
                    assertThat(rows.getFirst().get("reaction_count")).isEqualTo(0);
                    assertThat(rows.getFirst().get("reaction_rows")).isEqualTo(0L);
                }
                case BOOKMARK -> assertThat(rows.getFirst().get("bookmark_rows")).isEqualTo(1L);
            }
            assertThat(deletedRaceParents(fixture)).isEqualTo(1);
        } finally {
            cleanupRaceChannel(fixture);
        }
    }

    private Long seedMessageRace(RaceChannel fixture, MessageWrite write) {
        return new TransactionTemplate(transactionManager).execute(status -> {
            saveMember(fixture.channel(), fixture.admin(), ChannelMemberRole.OWNER);
            Long messageId = saveMessage(fixture.channel(), fixture.admin(), "競合前");
            if (write == MessageWrite.UNPIN) {
                messageRepository.findById(messageId).orElseThrow().pin();
            } else if (write == MessageWrite.REMOVE_REACTION) {
                jdbc.update("INSERT INTO chat_message_reactions (message_id,user_id,emoji,created_at) VALUES (?,?,?,NOW())",
                        messageId, fixture.admin(), "👍");
                messageRepository.findById(messageId).orElseThrow().incrementReactionCount();
            }
            return messageId;
        });
    }

    private MockHttpServletResponse runMessageWrite(RaceChannel fixture, Long messageId, MessageWrite write) {
        var request = switch (write) {
            case SEND -> post("/api/v1/chat/channels/{id}/messages", fixture.channel());
            case EDIT -> patch("/api/v1/chat/messages/{id}", messageId);
            case PIN, UNPIN -> post("/api/v1/chat/messages/{id}/pin", messageId)
                    .param("pinned", Boolean.toString(write == MessageWrite.PIN));
            case DELETE -> delete("/api/v1/chat/messages/{id}", messageId);
            case ADD_REACTION -> post("/api/v1/chat/messages/{id}/reactions", messageId);
            case REMOVE_REACTION -> delete("/api/v1/chat/messages/{id}/reactions", messageId).param("emoji", "👍");
            case BOOKMARK -> post("/api/v1/chat/bookmarks");
        };
        Map<String, ?> payload = switch (write) {
            case SEND, EDIT -> Map.of("body", "競合後");
            case ADD_REACTION -> Map.of("emoji", "👍");
            case BOOKMARK -> Map.of("messageId", messageId);
            default -> null;
        };
        if (payload != null) {
            request.contentType(MediaType.APPLICATION_JSON).content(json(payload));
        }
        return performRaceWrite(request, fixture.admin());
    }

    private MockHttpServletResponse performRaceWrite(MockHttpServletRequestBuilder request, Long actor) {
        try {
            setAuthentication(actor);
            return mockMvc.perform(request).andReturn().getResponse();
        } catch (Exception failure) {
            throw new IllegalStateException("チャット書き込みの実HTTP試験に失敗", failure);
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private List<Map<String, Object>> messageRaceRows(RaceChannel fixture) {
        return jdbc.queryForList("""
                SELECT m.body, m.is_pinned, m.deleted_at, m.reaction_count,
                       (SELECT COUNT(*) FROM chat_message_reactions r WHERE r.message_id=m.id) AS reaction_rows,
                       (SELECT COUNT(*) FROM chat_message_bookmarks b WHERE b.message_id=m.id) AS bookmark_rows
                FROM chat_messages m WHERE m.channel_id=? ORDER BY m.id
                """, fixture.channel());
    }

    private static final String RACE_CHANNEL_NAME = "親削除と作成の競合";

    private enum ChannelWrite {
        CREATE(201, "requireChannelCreationScope", "insert into chat_channels"),
        DELETE_CHANNEL(204, "requireChannelAdminAccess", "update chat_channels "),
        ARCHIVE(200, "requireChannelAdminAccess", "update chat_channels "),
        UNARCHIVE(200, "requireChannelAdminAccess", "update chat_channels "),
        INQUIRY(200, "requireInquiryChannelAdmin", "update chat_channels "),
        ADD_MEMBER(201, "requireChannelManagerRole", "insert into chat_channel_members"),
        REMOVE_MEMBER(204, "requireChannelManagerRole", "delete from chat_channel_members"),
        LEAVE(204, "requireMembershipRowOrConceal", "delete from chat_channel_members"),
        JOIN(201, "requireSelfJoinable", "insert into chat_channel_members"),
        CHANGE_ROLE(200, "requireChannelManagerRole", "update chat_channel_members "),
        SETTINGS(200, "requireOwnMemberForWrite", "update chat_channel_members "),
        MY_SETTINGS(200, "requireOwnMemberForWrite", "update chat_channel_members "),
        MARK_READ(204, "requireOwnMemberForWrite", "update chat_channel_members ");

        private final int status;
        private final String authorization;
        private final String dml;

        ChannelWrite(int status, String authorization, String dml) {
            this.status = status;
            this.authorization = authorization;
            this.dml = dml;
        }

        boolean isOwnMemberState() {
            return this == SETTINGS || this == MY_SETTINGS || this == MARK_READ;
        }
    }

    private static Stream<Arguments> channelWrites() {
        return Stream.of(ScopeLifecycleKind.values()).flatMap(kind -> Stream.of(ChannelWrite.values())
                .filter(write -> write != ChannelWrite.INQUIRY || kind == ScopeLifecycleKind.TEAM)
                .map(write -> Arguments.of(kind, write)));
    }

    @ParameterizedTest
    @MethodSource("channelWrites")
    @DisplayName("認可直後の親削除が先に確定したらチャンネル管理の書き込みは保存されない")
    void channelLifecycle_deletionFirst(ScopeLifecycleKind kind, ChannelWrite write) {
        TestTransaction.end();
        RaceChannel fixture = raceChannel(kind);
        Long subject = null;
        try {
            subject = seedChannelRace(fixture, write);
            var before = channelRaceRows(fixture);
            try (var interception = ScopeLifecycleRaceProbe.afterCall(channelFacade, "channelAccessGuard",
                    write.authorization, args -> matchesChannelAuthorization(fixture, write, args),
                    () -> deleteRaceParent(fixture))) {
                var response = runChannelWrite(fixture, subject, write);
                assertAll(
                        () -> assertThat(interception.invoked()).isTrue(),
                        () -> assertThat(deletedRaceParents(fixture)).isEqualTo(1),
                        () -> assertThat(response.getStatus()).isEqualTo(write.isOwnMemberState() ? 400 : 404),
                        () -> assertThat(summarize(response).path("code").asText())
                                .isEqualTo(write.isOwnMemberState() ? "CHAT_003" : "CHAT_001"),
                        () -> assertThat(channelRaceRows(fixture)).isEqualTo(before));
            }
        } finally {
            cleanupChannelWrite(fixture, subject);
        }
    }

    @ParameterizedTest
    @MethodSource("channelWrites")
    @DisplayName("チャンネル管理の保存が先なら親削除は共通行で保存確定を待つ")
    void channelLifecycle_writeFirst(ScopeLifecycleKind kind, ChannelWrite write) throws Exception {
        TestTransaction.end();
        RaceChannel fixture = raceChannel(kind);
        Long subject = null;
        try (var executor = Executors.newFixedThreadPool(2)) {
            Long target = seedChannelRace(fixture, write);
            subject = target;
            var response = ScopeLifecycleRaceTestSupport.businessBeforeDeletion(executor, transactionManager, em,
                    sql -> sql.stripLeading().startsWith(write.dml),
                    () -> runChannelWrite(fixture, target, write), () -> deleteRaceParent(fixture));
            assertThat(response.getStatus()).isEqualTo(write.status);
            var saved = channelRaceRows(fixture);
            switch (write) {
                case CREATE -> {
                    assertThat(saved.created()).hasSize(1);
                    assertThat(jdbc.queryForObject("""
                            SELECT COUNT(*) FROM chat_channel_members WHERE channel_id=? AND user_id=? AND role='OWNER'
                            """, Long.class, saved.created().getFirst(), fixture.admin())).isEqualTo(1L);
                }
                case DELETE_CHANNEL -> assertThat(saved.channel().get("deleted_at")).isNotNull();
                case ARCHIVE -> assertThat(saved.channel().get("is_archived")).isEqualTo(true);
                case UNARCHIVE -> assertThat(saved.channel().get("is_archived")).isEqualTo(false);
                case INQUIRY -> assertThat(saved.channel().get("is_inquiry_channel")).isEqualTo(true);
                case ADD_MEMBER -> assertThat(saved.members()).extracting(row -> row.get("user_id")).contains(target);
                case JOIN -> assertThat(saved.members()).extracting(row -> row.get("user_id")).contains(fixture.admin());
                case REMOVE_MEMBER -> assertThat(saved.members()).extracting(row -> row.get("user_id")).doesNotContain(target);
                case LEAVE -> assertThat(saved.members()).extracting(row -> row.get("user_id")).doesNotContain(fixture.admin());
                case CHANGE_ROLE -> assertThat(saved.members()).anySatisfy(row -> {
                    assertThat(row.get("user_id")).isEqualTo(target);
                    assertThat(row.get("role")).isEqualTo("ADMIN");
                });
                case SETTINGS, MY_SETTINGS -> assertThat(saved.members()).singleElement().satisfies(row ->
                        assertThat(row.get("is_muted")).isEqualTo(true));
                case MARK_READ -> assertThat(saved.members()).singleElement().satisfies(row -> {
                    assertThat(row.get("unread_count")).isEqualTo(0);
                    assertThat(row.get("last_read_at")).isNotNull();
                });
            }
            assertThat(deletedRaceParents(fixture)).isEqualTo(1);
        } finally {
            cleanupChannelWrite(fixture, subject);
        }
    }

    private boolean matchesChannelAuthorization(RaceChannel fixture, ChannelWrite write, Object[] args) {
        if (write == ChannelWrite.CREATE) {
            return fixture.parent().equals(args[fixture.kind() == ScopeLifecycleKind.TEAM ? 1 : 2]);
        }
        if (write.isOwnMemberState()) {
            return fixture.channel().equals(args[0]);
        }
        return ((ChatChannelEntity) args[0]).getId().equals(fixture.channel());
    }

    private Long seedChannelRace(RaceChannel fixture, ChannelWrite write) {
        return new TransactionTemplate(transactionManager).execute(status -> {
            Long subject = insertUser("chat-member-" + java.util.UUID.randomUUID() + "@example.com");
            MembershipTestHelper.insertMembership(em, subject, ScopeType.valueOf(fixture.kind().name()),
                    fixture.parent(), RoleKind.MEMBER);
            if (write != ChannelWrite.JOIN) {
                saveMember(fixture.channel(), fixture.admin(),
                        write == ChannelWrite.LEAVE ? ChannelMemberRole.MEMBER : ChannelMemberRole.OWNER);
            }
            if (write == ChannelWrite.REMOVE_MEMBER || write == ChannelWrite.CHANGE_ROLE) {
                saveMember(fixture.channel(), subject, ChannelMemberRole.MEMBER);
            } else if (write == ChannelWrite.UNARCHIVE) {
                channelRepository.findById(fixture.channel()).orElseThrow().archive();
            } else if (write == ChannelWrite.MARK_READ) {
                em.flush();
                jdbc.update("UPDATE chat_channel_members SET unread_count=5 WHERE channel_id=? AND user_id=?",
                        fixture.channel(), fixture.admin());
            }
            return subject;
        });
    }

    private MockHttpServletResponse runChannelWrite(RaceChannel fixture, Long subject, ChannelWrite write) {
        Long channel = fixture.channel();
        String path = "/api/v1/chat/channels/{id}";
        var request = switch (write) {
            case CREATE -> {
                boolean team = fixture.kind() == ScopeLifecycleKind.TEAM;
                yield post("/api/v1/chat/channels").contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of("channelType", team ? "TEAM_PRIVATE" : "ORG_PRIVATE",
                                team ? "teamId" : "organizationId", fixture.parent(),
                                "name", RACE_CHANNEL_NAME, "isPrivate", true)));
            }
            case DELETE_CHANNEL -> delete(path, channel);
            case ARCHIVE -> post(path + "/archive", channel);
            case UNARCHIVE -> delete(path + "/archive", channel);
            case INQUIRY -> patch(path + "/inquiry", channel).contentType(MediaType.APPLICATION_JSON)
                    .content(json(Map.of("is_inquiry_channel", true)));
            case ADD_MEMBER -> post(path + "/members", channel).contentType(MediaType.APPLICATION_JSON)
                    .content(json(Map.of("userIds", List.of(subject))));
            case REMOVE_MEMBER -> delete(path + "/members/{user}", channel, subject);
            case LEAVE -> delete(path + "/members/{user}", channel, fixture.admin());
            case JOIN -> post(path + "/join", channel);
            case CHANGE_ROLE -> patch(path + "/members/{user}/role", channel, subject)
                    .contentType(MediaType.APPLICATION_JSON).content(json(Map.of("role", "ADMIN")));
            case SETTINGS -> patch(path + "/settings", channel).contentType(MediaType.APPLICATION_JSON)
                    .content(json(Map.of("isMuted", true)));
            case MY_SETTINGS -> patch(path + "/members/me", channel).contentType(MediaType.APPLICATION_JSON)
                    .content(json(Map.of("is_muted", true)));
            case MARK_READ -> post(path + "/read", channel);
        };
        return performRaceWrite(request, fixture.admin());
    }

    private record ChannelRaceState(Map<String, Object> channel, List<Map<String, Object>> members,
                                    List<Long> created) {}

    private ChannelRaceState channelRaceRows(RaceChannel fixture) {
        return new ChannelRaceState(
                jdbc.queryForMap("SELECT deleted_at,is_archived,is_inquiry_channel FROM chat_channels WHERE id=?",
                        fixture.channel()),
                jdbc.queryForList("""
                        SELECT user_id, role, is_muted, unread_count, last_read_at
                        FROM chat_channel_members WHERE channel_id=? ORDER BY user_id
                        """, fixture.channel()),
                createdRaceChannels(fixture));
    }

    private List<Long> createdRaceChannels(RaceChannel fixture) {
        return jdbc.queryForList("SELECT id FROM chat_channels WHERE " + fixture.parentColumn()
                + "=? AND name=? ORDER BY id", Long.class, fixture.parent(), RACE_CHANNEL_NAME);
    }

    private void cleanupChannelWrite(RaceChannel fixture, Long subject) {
        try {
            new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
                for (Long channel : createdRaceChannels(fixture)) {
                    jdbc.update("DELETE FROM chat_channel_members WHERE channel_id=?", channel);
                    jdbc.update("DELETE FROM chat_channels WHERE id=?", channel);
                }
            });
        } finally {
            cleanupChannelWriteFixtures(fixture, subject);
        }
    }

    private void cleanupChannelWriteFixtures(RaceChannel fixture, Long subject) {
        try {
            cleanupRaceChannel(fixture);
        } finally {
            if (subject != null) {
                new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
                    jdbc.update("DELETE FROM memberships WHERE user_id=? AND scope_type=? AND scope_id=?",
                            subject, fixture.kind().name(), fixture.parent());
                    jdbc.update("DELETE FROM users WHERE id=?", subject);
                });
            }
        }
    }

    private enum BoardRaceCase {
        SAME_TEAM(ScopeLifecycleKind.TEAM, ScopeLifecycleKind.TEAM, true, true),
        OTHER_TEAM_SOURCE(ScopeLifecycleKind.TEAM, ScopeLifecycleKind.TEAM, false, true),
        OTHER_TEAM_TARGET(ScopeLifecycleKind.TEAM, ScopeLifecycleKind.TEAM, false, false),
        TEAM_TO_ORG_SOURCE(ScopeLifecycleKind.TEAM, ScopeLifecycleKind.ORGANIZATION, false, true),
        TEAM_TO_ORG_TARGET(ScopeLifecycleKind.TEAM, ScopeLifecycleKind.ORGANIZATION, false, false),
        ORG_TO_TEAM_SOURCE(ScopeLifecycleKind.ORGANIZATION, ScopeLifecycleKind.TEAM, false, true);

        private final ScopeLifecycleKind source;
        private final ScopeLifecycleKind target;
        private final boolean sharedParent;
        private final boolean deleteSource;

        BoardRaceCase(ScopeLifecycleKind source, ScopeLifecycleKind target, boolean sharedParent, boolean deleteSource) {
            this.source = source;
            this.target = target;
            this.sharedParent = sharedParent;
            this.deleteSource = deleteSource;
        }
    }

    private record BoardRaceContent(Long rootMessage, Long category) {}

    @ParameterizedTest
    @EnumSource(BoardRaceCase.class)
    @DisplayName("掲示板移行は元または先の親削除が先に確定したら掲示板・チャットの両方を保存しない")
    void boardLifecycle_deletionFirst(BoardRaceCase scenario) throws Exception {
        TestTransaction.end();
        RaceChannel source = raceChannel(scenario.source);
        RaceChannel target = scenario.sharedParent ? source : raceChannel(scenario.target);
        BoardRaceContent content = null;
        try {
            content = seedBoardRace(source, target);
            RaceChannel parent = scenario.deleteSource ? source : target;
            AtomicBoolean parentDeleted = new AtomicBoolean();
            MockHttpServletResponse response;
            try (var capture = SqlIntentCounter.captureCurrentThread(sql -> {
                String normalized = sql.toLowerCase(Locale.ROOT).stripLeading();
                if ((normalized.startsWith("insert into scope_lifecycle_locks")
                        || normalized.startsWith("insert into bulletin_threads"))
                        && parentDeleted.compareAndSet(false, true)) {
                    TransactionTemplate tx = new TransactionTemplate(transactionManager);
                    tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
                    tx.executeWithoutResult(status -> deleteRaceParent(parent));
                }
            })) {
                response = runBoardRace(source, target, content);
            }
            assertThat(parentDeleted).isTrue();
            assertThat(deletedRaceParents(parent)).isEqualTo(1);
            assertThat(response.getStatus()).isEqualTo(scenario.deleteSource ? 404 : 403);
            assertThat(summarize(response).path("code").asText()).isEqualTo(scenario.deleteSource ? "CHAT_002" : "COMMON_002");
            assertThat(boardRaceThreadIds(content)).isEmpty();
            assertThat(boardRaceNotices(source, content)).isZero();
        } finally {
            cleanupBoardRace(source, target, content);
        }
    }

    @ParameterizedTest
    @EnumSource(BoardRaceCase.class)
    @DisplayName("掲示板移行の保存が先なら元・先の親削除が共通行を待ち、移行と通知がともに確定する")
    void boardLifecycle_writeFirst(BoardRaceCase scenario) throws Exception {
        TestTransaction.end();
        RaceChannel source = raceChannel(scenario.source);
        RaceChannel target = scenario.sharedParent ? source : raceChannel(scenario.target);
        BoardRaceContent content = null;
        try (var executor = Executors.newFixedThreadPool(2)) {
            BoardRaceContent seeded = seedBoardRace(source, target);
            content = seeded;
            RaceChannel parent = scenario.deleteSource ? source : target;
            var response = ScopeLifecycleRaceTestSupport.businessBeforeDeletion(executor, transactionManager, em,
                    sql -> sql.stripLeading().startsWith("insert into bulletin_threads"),
                    () -> runBoardRace(source, target, seeded), () -> deleteRaceParent(parent));
            assertThat(response.getStatus()).isEqualTo(201);
            assertThat(boardRaceThreadIds(seeded)).hasSize(1);
            assertThat(boardRaceNotices(source, seeded)).isEqualTo(1);
            assertThat(deletedRaceParents(parent)).isEqualTo(1);
        } finally {
            cleanupBoardRace(source, target, content);
        }
    }

    private BoardRaceContent seedBoardRace(RaceChannel source, RaceChannel target) {
        return new TransactionTemplate(transactionManager).execute(status -> {
            if (!source.equals(target)) {
                MembershipTestHelper.insertMembership(em, source.admin(), ScopeType.valueOf(target.kind().name()),
                        target.parent(), RoleKind.MEMBER);
                MembershipTestHelper.insertUserRole(em, source.admin(), "ADMIN",
                        target.kind() == ScopeLifecycleKind.TEAM ? target.parent() : null,
                        target.kind() == ScopeLifecycleKind.ORGANIZATION ? target.parent() : null);
            }
            saveMember(source.channel(), source.admin(), ChannelMemberRole.OWNER);
            Long root = saveMessage(source.channel(), source.admin(), "掲示板移行元");
            var category = com.mannschaft.app.bulletin.entity.BulletinCategoryEntity.builder()
                    .scopeType(com.mannschaft.app.bulletin.ScopeType.valueOf(target.kind().name()))
                    .scopeId(target.parent()).name("移行先カテゴリ").postMinRole("MEMBER").createdBy(source.admin()).build();
            em.persist(category);
            em.flush();
            return new BoardRaceContent(root, category.getId());
        });
    }

    private MockHttpServletResponse runBoardRace(RaceChannel source, RaceChannel target, BoardRaceContent content) {
        return performRaceWrite(post("/api/v1/chat/messages/{id}/migrate-to-board", content.rootMessage())
                .contentType(MediaType.APPLICATION_JSON)
                .content(json(Map.of("boardScopeId", target.parent(), "scopeType", target.kind().name(),
                        "categoryId", content.category(), "title", "移行先スレッド", "copyHistory", false))),
                source.admin());
    }

    private List<Long> boardRaceThreadIds(BoardRaceContent content) {
        return jdbc.queryForList("SELECT id FROM bulletin_threads WHERE source_type='CHAT_MIGRATION' AND source_id=?",
                Long.class, content.rootMessage());
    }

    private long boardRaceNotices(RaceChannel source, BoardRaceContent content) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM chat_messages WHERE channel_id=? AND root_id=? AND is_system=1",
                Long.class, source.channel(), content.rootMessage());
    }

    private void cleanupBoardRace(RaceChannel source, RaceChannel target, BoardRaceContent content) {
        try {
            if (content != null) {
                new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
                    jdbc.update("DELETE FROM bulletin_threads WHERE source_type='CHAT_MIGRATION' AND source_id=?",
                            content.rootMessage());
                    jdbc.update("DELETE FROM bulletin_categories WHERE id=?", content.category());
                    if (!source.equals(target)) {
                        jdbc.update("DELETE FROM memberships WHERE user_id=? AND scope_type=? AND scope_id=?",
                                source.admin(), target.kind().name(), target.parent());
                        jdbc.update("DELETE FROM user_roles WHERE user_id=? AND " + target.parentColumn() + "=?",
                                source.admin(), target.parent());
                    }
                });
            }
        } finally {
            try {
                cleanupRaceChannel(source);
            } finally {
                if (!source.equals(target)) {
                    cleanupRaceChannel(target);
                }
            }
        }
    }

    private enum ForwardParent { SOURCE, TARGET }

    @ParameterizedTest
    @EnumSource(ForwardParent.class)
    @DisplayName("CMP-261004-1821 転送元・先の実認可後に親削除が先行すると転送は保存しない")
    void scopeLifecycleForward_削除先行では元先に保存しない(ForwardParent deleted) throws Exception {
        TestTransaction.end();
        RaceChannel source = raceChannel(ScopeLifecycleKind.TEAM);
        RaceChannel target = raceChannel(ScopeLifecycleKind.ORGANIZATION);
        try {
            Long message = seedForwardRace(source, target);
            RaceChannel parent = deleted == ForwardParent.SOURCE ? source : target;
            AtomicBoolean parentDeleted = new AtomicBoolean();
            MockHttpServletResponse response;
            try (var capture = SqlIntentCounter.captureCurrentThread(sql -> {
                String normalized = sql.toLowerCase(java.util.Locale.ROOT).stripLeading();
                if ((normalized.startsWith("insert into chat_messages")
                        || normalized.startsWith("insert into scope_lifecycle_locks"))
                        && parentDeleted.compareAndSet(false, true)) {
                    TransactionTemplate tx = new TransactionTemplate(transactionManager);
                    tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
                    tx.executeWithoutResult(status -> deleteRaceParent(parent));
                }
            })) {
                response = forwardRace(source, target, message);
            }
            String expected = deleted == ForwardParent.SOURCE ? "CHAT_002" : "CHAT_001";
            assertAll(
                    () -> assertThat(parentDeleted).as("認可後の業務TX中に親削除を確定").isTrue(),
                    () -> assertThat(deletedRaceParents(parent)).isEqualTo(1),
                    () -> assertThat(response.getStatus()).isEqualTo(404),
                    () -> assertThat(summarize(response).path("code").asText()).isEqualTo(expected),
                    () -> assertThat(forwardRaceBodies(target, message)).isEmpty());
        } finally {
            cleanForwardRace(source, target);
        }
    }

    @ParameterizedTest
    @EnumSource(ForwardParent.class)
    @DisplayName("CMP-261004-1821 転送の保存先行では元先どちらの親削除も共通行を待つ")
    void scopeLifecycleForward_保存先行では元先の削除を待たせる(ForwardParent deleted) throws Exception {
        TestTransaction.end();
        RaceChannel source = raceChannel(ScopeLifecycleKind.TEAM);
        RaceChannel target = raceChannel(ScopeLifecycleKind.ORGANIZATION);
        try (var executor = Executors.newFixedThreadPool(2)) {
            Long message = seedForwardRace(source, target);
            RaceChannel parent = deleted == ForwardParent.SOURCE ? source : target;
            var response = ScopeLifecycleRaceTestSupport.businessBeforeDeletion(executor, transactionManager, em,
                    sql -> sql.stripLeading().startsWith("insert into chat_messages"),
                    () -> forwardRace(source, target, message), () -> deleteRaceParent(parent));
            assertThat(response.getStatus()).isEqualTo(201);
            assertThat(forwardRaceBodies(target, message)).containsExactly("転送コメント\n\n転送元の本文");
            assertThat(deletedRaceParents(parent)).isEqualTo(1);
        } finally {
            cleanForwardRace(source, target);
        }
    }

    private Long seedForwardRace(RaceChannel source, RaceChannel target) {
        return new TransactionTemplate(transactionManager).execute(status -> {
            MembershipTestHelper.insertMembership(em, source.admin(), ScopeType.valueOf(target.kind().name()),
                    target.parent(), RoleKind.MEMBER);
            saveMember(source.channel(), source.admin(), ChannelMemberRole.OWNER);
            saveMember(target.channel(), source.admin(), ChannelMemberRole.MEMBER);
            return saveMessage(source.channel(), source.admin(), "転送元の本文");
        });
    }

    private MockHttpServletResponse forwardRace(RaceChannel source, RaceChannel target, Long message) {
        try {
            setAuthentication(source.admin());
            return mockMvc.perform(post("/api/v1/chat/messages/{id}/forward", message)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(json(Map.of("targetChannelId", target.channel(), "additionalComment", "転送コメント"))))
                    .andReturn().getResponse();
        } catch (Exception failure) {
            throw new IllegalStateException("実HTTPのチャット転送に失敗", failure);
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private List<String> forwardRaceBodies(RaceChannel target, Long sourceMessage) {
        return jdbc.queryForList("SELECT body FROM chat_messages WHERE channel_id=? AND forwarded_from_id=?",
                String.class, target.channel(), sourceMessage);
    }

    private void cleanForwardRace(RaceChannel source, RaceChannel target) {
        try {
            new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
                jdbc.update("DELETE FROM chat_messages WHERE channel_id = ?", target.channel());
                jdbc.update("DELETE FROM chat_messages WHERE channel_id = ?", source.channel());
                jdbc.update("DELETE FROM memberships WHERE user_id=? AND scope_type=? AND scope_id=?",
                        source.admin(), target.kind().name(), target.parent());
            });
        } finally {
            try {
                cleanupRaceChannel(target);
            } finally {
                cleanupRaceChannel(source);
            }
        }
    }

    private record RaceChannel(Long parent, ScopeLifecycleKind kind, Long admin, Long channel) {
        String parentTable() { return kind == ScopeLifecycleKind.TEAM ? "teams" : "organizations"; }
        String parentColumn() { return kind == ScopeLifecycleKind.TEAM ? "team_id" : "organization_id"; }
        String deletedEvent() { return kind == ScopeLifecycleKind.TEAM ? "TEAM_DELETED" : "ORGANIZATION_DELETED"; }
    }

    private RaceChannel raceChannel(ScopeLifecycleKind kind) {
        return new TransactionTemplate(transactionManager).execute(status -> {
            String suffix = java.util.UUID.randomUUID().toString();
            Long parent;
            if (kind == ScopeLifecycleKind.TEAM) {
                parent = insertTeam("ライフサイクル競合-" + suffix);
            } else {
                OrganizationEntity org = OrganizationEntity.builder().name("ライフサイクル競合-" + suffix)
                        .slug("race-" + suffix.substring(0, 8)).orgType(OrganizationEntity.OrgType.OTHER)
                        .visibility(OrganizationEntity.Visibility.PUBLIC)
                        .hierarchyVisibility(OrganizationEntity.HierarchyVisibility.NONE)
                        .supporterEnabled(true).lifecycleStatus(OrganizationEntity.LifecycleStatus.ACTIVE).build();
                em.persist(org);
                em.flush();
                parent = org.getId();
            }
            Long admin = insertUser("chat-lifecycle-" + suffix + "@example.com");
            MembershipTestHelper.insertMembership(em, admin, ScopeType.valueOf(kind.name()), parent, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, admin, "ADMIN",
                    kind == ScopeLifecycleKind.TEAM ? parent : null,
                    kind == ScopeLifecycleKind.ORGANIZATION ? parent : null);
            Long channel = channelRepository.saveAndFlush(ChatChannelEntity.builder()
                    .channelType(kind == ScopeLifecycleKind.TEAM ? ChannelType.TEAM_PUBLIC : ChannelType.ORG_PUBLIC)
                    .teamId(kind == ScopeLifecycleKind.TEAM ? parent : null)
                    .organizationId(kind == ScopeLifecycleKind.ORGANIZATION ? parent : null)
                    .name("競合前").isPrivate(false).createdBy(admin).build()).getId();
            return new RaceChannel(parent, kind, admin, channel);
        });
    }

    private void deleteRaceParent(RaceChannel fixture) {
        if (fixture.kind() == ScopeLifecycleKind.TEAM) {
            teamService.deleteTeam(fixture.parent(), fixture.admin());
        } else {
            organizationService.deleteOrganization(fixture.parent(), fixture.admin());
        }
    }

    private Map<String, Object> channelSnapshot(RaceChannel fixture) {
        return jdbc.queryForMap("SELECT name, version, updated_at FROM chat_channels WHERE id = ?", fixture.channel());
    }

    private long deletedRaceParents(RaceChannel fixture) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + fixture.parentTable()
                + " WHERE id = ? AND deleted_at IS NOT NULL", Long.class, fixture.parent());
    }

    private void cleanupRaceChannel(RaceChannel fixture) {
        SecurityContextHolder.clearContext();
        try {
            if (deletedRaceParents(fixture) > 0) {
                await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM audit_logs WHERE " + fixture.parentColumn() + " = ? AND event_type = ?",
                        Long.class, fixture.parent(), fixture.deletedEvent())).isPositive());
            }
        } finally {
            new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
                jdbc.update("DELETE FROM chat_channel_members WHERE channel_id = ?", fixture.channel());
                jdbc.update("DELETE FROM chat_message_reactions WHERE message_id IN"
                        + " (SELECT id FROM chat_messages WHERE channel_id = ?)", fixture.channel());
                jdbc.update("DELETE FROM chat_message_bookmarks WHERE message_id IN"
                        + " (SELECT id FROM chat_messages WHERE channel_id = ?)", fixture.channel());
                jdbc.update("DELETE FROM chat_messages WHERE channel_id = ?", fixture.channel());
                jdbc.update("DELETE FROM chat_channels WHERE id = ?", fixture.channel());
                jdbc.update("DELETE FROM user_roles WHERE user_id = ? AND " + fixture.parentColumn() + " = ?",
                        fixture.admin(), fixture.parent());
                jdbc.update("DELETE FROM memberships WHERE user_id = ? AND scope_type = ? AND scope_id = ?",
                        fixture.admin(), fixture.kind().name(), fixture.parent());
                jdbc.update("DELETE FROM audit_logs WHERE " + fixture.parentColumn() + " = ?", fixture.parent());
                jdbc.update("DELETE FROM scope_lifecycle_locks WHERE scope_kind = ? AND scope_id = ?",
                        fixture.kind().name(), fixture.parent());
                jdbc.update("DELETE FROM " + fixture.parentTable() + " WHERE id = ?", fixture.parent());
                jdbc.update("DELETE FROM users WHERE id = ?", fixture.admin());
            });
        }
    }

    private void setAuthentication(Long userId) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(userId.toString(), null, List.of()));
    }

    private Long saveChannel(ChannelType type, Long scopeTeamId, String name, boolean isPrivate) {
        return channelRepository.save(ChatChannelEntity.builder()
                .channelType(type)
                .teamId(scopeTeamId)
                .name(name)
                .isPrivate(isPrivate)
                .createdBy(ownerId)
                .build()).getId();
    }

    private void saveMember(Long channelId, Long userId, ChannelMemberRole role) {
        memberRepository.save(ChatChannelMemberEntity.builder()
                .channelId(channelId).userId(userId).role(role).build());
    }

    private Long saveMessage(Long channelId, Long senderId, String body) {
        return messageRepository.save(ChatMessageEntity.builder()
                .channelId(channelId).senderId(senderId).body(body).build()).getId();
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
                                + "VALUES (:email, :emailLookup, '存在秘匿', 'テスト', '存在秘匿テスト', 'ACTIVE', "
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

    private Long insertTeam(String name) {
        em.createNativeQuery(
                        "INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, "
                                + "created_at, updated_at) "
                                + "VALUES (:name, 'PUBLIC', 1, 0, 0, "
                                + "CONCAT('cc-', LEFT(REPLACE(UUID(),'-',''),8)), NOW(), NOW())")
                .setParameter("name", name)
                .executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM teams WHERE name = :name")
                .setParameter("name", name)
                .getSingleResult()).longValue();
    }
}
