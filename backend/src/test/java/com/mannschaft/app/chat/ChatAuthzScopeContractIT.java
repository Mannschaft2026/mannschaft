package com.mannschaft.app.chat;

import com.fasterxml.jackson.databind.ObjectMapper;
import static com.mannschaft.app.support.JsonLongIdMatchers.hasLongId;
import com.mannschaft.app.chat.entity.ChatChannelEntity;
import com.mannschaft.app.chat.entity.ChatChannelMemberEntity;
import com.mannschaft.app.chat.entity.ChatMessageAttachmentEntity;
import com.mannschaft.app.chat.entity.ChatMessageBookmarkEntity;
import com.mannschaft.app.chat.entity.ChatMessageEntity;
import com.mannschaft.app.chat.repository.ChatChannelMemberRepository;
import com.mannschaft.app.chat.repository.ChatChannelRepository;
import com.mannschaft.app.chat.repository.ChatMessageAttachmentRepository;
import com.mannschaft.app.chat.repository.ChatMessageBookmarkRepository;
import com.mannschaft.app.chat.repository.ChatMessageRepository;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleKind;
import com.mannschaft.app.common.storage.PresignedUploadResult;
import com.mannschaft.app.common.storage.R2StorageService;
import com.mannschaft.app.common.storage.acl.StorageAclAttachmentBinding;
import com.mannschaft.app.common.storage.acl.StorageAclContentReference;
import com.mannschaft.app.common.storage.acl.StorageAclMode;
import com.mannschaft.app.common.storage.acl.StorageAclRepository;
import com.mannschaft.app.common.storage.acl.StorageAclScope;
import com.mannschaft.app.common.storage.acl.StorageAclScopeType;
import com.mannschaft.app.common.storage.acl.StorageAclService;
import com.mannschaft.app.common.storage.acl.StorageAclStatus;
import com.mannschaft.app.common.storage.quota.entity.StoragePlanEntity;
import com.mannschaft.app.common.storage.quota.repository.StoragePlanRepository;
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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.transaction.TestTransaction;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.doAnswer;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * F04.2 チャットドメインの認可契約テスト。
 *
 * <p>本 IT は「他人のリソースに到達できないこと」を固定する。判定はすべて
 * {@code ChatChannelAccessGuard}（チャンネル・メンバー・メッセージ・添付の認可を一元化）に集約されており、
 * 本テストはその保証を EP 単位で外形から固定する。</p>
 *
 * <p>対象エンドポイント（{@code Controller#method} 形式・18 本）:</p>
 * <ul>
 *   <li>{@code ChatBookmarkController#listBookmarks} — 自己スコープ。他ユーザーのブックマークは混入しない。</li>
 *   <li>{@code ChatBookmarkController#removeBookmark} — 自己スコープ。他ユーザーのブックマーク行は削除されない。</li>
 *   <li>{@code ChatChannelController#listChannels} — 自己スコープ。参加していないチャンネルは混入しない。</li>
 *   <li>{@code ChatChannelController#createChannel} — スコープ所属を要求し、非公開はスコープ ADMIN 以上を要求する。</li>
 *   <li>{@code ChatChannelController#getChannel} — 現役メンバーであることを要求する（DM 相手情報を含め非メンバーには返さない）。</li>
 *   <li>{@code ChatChannelController#addMembers} — チャンネル OWNER / ADMIN であることを要求する。</li>
 *   <li>{@code ChatChannelController#removeMember} — 他人の除外は OWNER / ADMIN のみ。自分自身の退出はメンバーであれば可能。</li>
 *   <li>{@code ChatChannelController#changeRole} — チャンネル OWNER / ADMIN であることを要求する（自己昇格を封じる）。</li>
 *   <li>{@code ChatChannelController#startConversation} — 相手のブロック設定・DM 受信範囲設定を、参加人数によらず同一判定で保証する。</li>
 *   <li>{@code ChatChannelController#inviteToZimmer} — 招待元 Kabine の現役メンバーであることを要求する。</li>
 *   <li>{@code ChatChannelController#updateSettings} — 自己スコープ。自分のメンバー行のみを更新する。</li>
 *   <li>{@code ChatChannelController#updateMySettings} — 自己スコープ。自分のメンバー行のみを更新する。</li>
 *   <li>{@code ChatChannelController#generateIconUploadUrl} — チャンネル OWNER / ADMIN であることを要求する。</li>
 *   <li>{@code ChatMessageController#editMessage} — 送信者本人であることを要求する。</li>
 *   <li>{@code ChatMessageController#deleteMessage} — 送信者本人であることを要求する。</li>
 *   <li>{@code ChatReadController#markAsRead} — 自己スコープ。自分のメンバー行の未読のみを消す。</li>
 *   <li>{@code ChatUploadController#generateUploadUrl} — 本文投稿と同一判定（チャンネルメンバー）を経てから署名 URL を発行する。</li>
 *   <li>{@code ChatUploadController#generateDownloadUrl} — 対象キーの属するチャンネルの閲覧認可を経てから署名 URL を発行し、
 *       チャットが管理しないキーは fail-closed で拒否する。</li>
 * </ul>
 *
 * <p>拒否時のステータスは実装のエラーコード（{@link ChatErrorCode}）と
 * {@code GlobalExceptionHandler.ERROR_CODE_STATUS_MAP} の対応に従う:</p>
 * <ul>
 *   <li>{@code CHAT_005}（CHANNEL_ACCESS_DENIED）/ {@code CHAT_006}（MESSAGE_EDIT_DENIED）/
 *       {@code CHAT_023}（CHANNEL_ICON_PERMISSION_DENIED）/ {@code COMMON_002}（スコープ権限不足）→ 403</li>
 *   <li>{@code CHAT_003}（MEMBER_NOT_FOUND）→ 400（Severity.WARN 既定。設計書 F04.2_chat.md の
 *       「/members/me」節が「IDOR対策で404と区別せず400に統一」と明記しているため未登録のまま）</li>
 *   <li>{@code CHAT_017}（DM_RECEIVE_RESTRICTED）→ 403（設計書 F04.2_chat.md の
 *       {@code POST /chat/channels/conversations} エラーレスポンス表に明記。認可監査Wave6ロットEで
 *       {@code ERROR_CODE_STATUS_MAP} に登録した）</li>
 * </ul>
 *
 * <p>金型: {@code TodoPersonalScopeContractIT}（{@code @AutoConfigureMockMvc(addFilters=false)} + 実 MySQL +
 * 手動 SecurityContext + {@code @EnabledIf isDockerAvailable}）。未認証は {@code SecurityUtils} の
 * {@code COMMON_000} → 401。</p>
 *
 * <p><b>テスト環境の前提</b>: {@code test} プロファイルはスキーマを Entity 定義から生成し Flyway を通さないため、
 * マスタデータである {@code storage_plans} のデフォルトプランは本テストが自前で用意する
 * （{@link #ensureDefaultStoragePlans()}。値は本番シード {@code V9.069} と同一）。
 * 認可通過後に走る署名 URL 発行はオブジェクトストレージへの外部依存であるため
 * {@link R2StorageService} をモックに差し替え、認可判定の成否だけがステータスに現れるようにする。</p>
 */
@AutoConfigureMockMvc(addFilters = false)
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("F04.2 チャット 認可契約テスト（他人のリソースへ到達しないこと）")
class ChatAuthzScopeContractIT extends AbstractMySqlIntegrationTest {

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

    @Autowired
    private ChatMessageBookmarkRepository bookmarkRepository;

    @Autowired
    private ChatMessageAttachmentRepository attachmentRepository;

    @Autowired
    private StorageAclService storageAclService;

    @Autowired
    private StoragePlanRepository storagePlanRepository;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private StorageAclRepository storageAclRepository;

    @Autowired
    private TeamService teamService;

    @Autowired
    private OrganizationService organizationService;

    @Autowired
    private JdbcTemplate jdbc;

    /**
     * オブジェクトストレージへの署名 URL 発行はテスト環境の外にあるため、決定的な値を返すモックに差し替える。
     * 認可は署名 URL 発行より前段で完結しており、本モックは認可判定に一切関与しない。
     *
     * <p>インターフェース型 {@code @MockitoBean StorageService} ではなく具象型
     * {@code R2StorageService}（bean 名 {@code r2StorageService}）で置換する。
     * インターフェース型で置換すると bean が {@code StorageService$MockitoMock} 型にすり替わり、
     * 同一 context 内で具象 {@code R2StorageService} を注入する消費者
     * （{@code StoragePathMigrationBatchService} 等）の DI が型不一致となって
     * ApplicationContext の起動そのものが失敗する。具象型でモックすれば
     * インターフェース消費者・具象型消費者の双方を満たす
     * （{@code BudgetFlatWriteScopeContractIT} / {@code CirculationExportScopeContractIT} と同一方針）。</p>
     */
    @MockitoBean
    private R2StorageService r2StorageService;

    @PersistenceContext
    private EntityManager em;

    /** チャンネル OWNER 兼メッセージ送信者。チームの一般メンバー。 */
    private Long ownerId;
    /** チャンネルの一般 MEMBER。チームの一般メンバー。 */
    private Long memberId;
    /** どのチャンネル・どのチームにも属さない無関係な他ユーザー（越境元）。 */
    private Long outsiderId;
    /** チームの ADMIN（memberships + user_roles の両方を持つ）。 */
    private Long teamAdminId;
    /** owner をブロックしているユーザー。 */
    private Long blockerId;
    /** DM 受信範囲を TEAM_MEMBERS_ONLY に設定しているユーザー（owner と共通チーム無し）。 */
    private Long dmRestrictedId;

    private Long teamId;

    /** TEAM_PUBLIC チャンネル。メンバーは owner(OWNER) / member(MEMBER)。 */
    private Long teamChannelId;
    /** DM チャンネル（Kabine）。メンバーは owner(OWNER) / member(MEMBER)。 */
    private Long dmChannelId;

    /** teamChannel 内の owner のメッセージ。 */
    private Long ownerMessageId;
    private static final String OWNER_MESSAGE_BODY = "CHATAUTHZ owner の本文";

    /** owner が付けたブックマーク。 */
    private Long ownerBookmarkId;

    /** teamChannel の添付ファイルキー（path variable で扱うためスラッシュ・ドットを含めない）。 */
    private String attachmentFileKey;

    /** 存在しない ID を指すための十分大きい値。 */
    private static final long ABSENT_ID = 9_999_999L;

    private TeamOrgFixtureHelper.CommittedTeam committedTeam;

    @BeforeEach
    void setUp() {
        ensureDefaultStoragePlans();
        stubStorageService();

        String uniq = Long.toString(System.nanoTime(), 36);

        committedTeam = TeamOrgFixtureHelper.commitTeam(transactionManager, em, "CHATAUTHZ チーム");
        teamId = committedTeam.id();

        ownerId = insertUser("chatauthz-owner-" + uniq + "@example.com", "ANYONE");
        memberId = insertUser("chatauthz-member-" + uniq + "@example.com", "ANYONE");
        outsiderId = insertUser("chatauthz-outsider-" + uniq + "@example.com", "ANYONE");
        teamAdminId = insertUser("chatauthz-admin-" + uniq + "@example.com", "ANYONE");
        blockerId = insertUser("chatauthz-blocker-" + uniq + "@example.com", "ANYONE");
        dmRestrictedId = insertUser("chatauthz-restricted-" + uniq + "@example.com", "TEAM_MEMBERS_ONLY");

        MembershipTestHelper.insertMembership(em, ownerId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, memberId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        // ADMIN 判定は user_roles 側の role_name を見るため、memberships と user_roles の両方を入れる。
        MembershipTestHelper.insertMembership(em, teamAdminId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, teamAdminId, "ADMIN", teamId, null);
        // outsider / blocker / dmRestricted はどのスコープにも所属させない。

        // blocker が owner をブロックしている（owner から blocker への会話開始は成立しない）。
        insertUserBlock(blockerId, ownerId);

        teamChannelId = saveChannel(ChannelType.TEAM_PUBLIC, teamId, "CHATAUTHZ チームチャンネル " + uniq, false);
        saveMember(teamChannelId, ownerId, ChannelMemberRole.OWNER, 0);
        saveMember(teamChannelId, memberId, ChannelMemberRole.MEMBER, 5);

        dmChannelId = saveChannel(ChannelType.DM, null, null, false);
        saveMember(dmChannelId, ownerId, ChannelMemberRole.OWNER, 0);
        saveMember(dmChannelId, memberId, ChannelMemberRole.MEMBER, 0);

        ownerMessageId = messageRepository.save(ChatMessageEntity.builder()
                .channelId(teamChannelId)
                .senderId(ownerId)
                .body(OWNER_MESSAGE_BODY)
                .build()).getId();

        ownerBookmarkId = bookmarkRepository.save(ChatMessageBookmarkEntity.builder()
                .messageId(ownerMessageId)
                .userId(ownerId)
                .note("CHATAUTHZ owner のブックマーク")
                .build()).getId();

        attachmentFileKey = "chatauthz-attachment-" + uniq;
        ChatMessageAttachmentEntity attachment = attachmentRepository.save(ChatMessageAttachmentEntity.builder()
                .messageId(ownerMessageId)
                .fileKey(attachmentFileKey)
                .fileName("shiryou.pdf")
                .fileSize(1024L)
                .contentType("application/pdf")
                .build());
        StorageAclScope attachmentScope = StorageAclScope.team(teamId);
        StorageAclContentReference attachmentParent =
                new StorageAclContentReference("CHAT_CHANNEL", teamChannelId.toString());
        storageAclService.registerPending(attachmentFileKey, ownerId, attachmentScope,
                "application/pdf", Duration.ofMinutes(15), attachmentParent);
        storageAclService.claimPending(attachmentFileKey, ownerId, attachmentScope, attachmentParent,
                new StorageAclAttachmentBinding("CHAT_MESSAGE_ATTACHMENT", attachment.getId().toString()));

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
    // 1. ChatBookmarkController#listBookmarks（自己スコープ）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("1. ChatBookmarkController#listBookmarks（ブックマーク一覧・自己スコープ）")
    class ListBookmarks {

        @Test
        @DisplayName("未認証は401")
        void 未認証は401() throws Exception {
            SecurityContextHolder.clearContext();
            mockMvc.perform(get("/api/v1/chat/bookmarks"))
                    .andExpect(status().isUnauthorized());
        }

        @Test
        @DisplayName("他ユーザーのブックマークは混入しない")
        void 他人のブックマークは混入しない() throws Exception {
            setAuth(outsiderId);
            mockMvc.perform(get("/api/v1/chat/bookmarks"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data[*].id", not(hasLongId(ownerBookmarkId))));
        }

        @Test
        @DisplayName("正常系: 本人には自分のブックマークが返る")
        void 本人には自分のブックマークが返る() throws Exception {
            setAuth(ownerId);
            mockMvc.perform(get("/api/v1/chat/bookmarks"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data[*].id", hasLongId(ownerBookmarkId)));
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 2. ChatBookmarkController#removeBookmark（自己スコープ）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("2. ChatBookmarkController#removeBookmark（ブックマーク削除・自己スコープ）")
    class RemoveBookmark {

        @Test
        @DisplayName("未認証は401")
        void 未認証は401() throws Exception {
            SecurityContextHolder.clearContext();
            mockMvc.perform(delete("/api/v1/chat/bookmarks/{messageId}", ownerMessageId))
                    .andExpect(status().isUnauthorized());
        }

        @Test
        @DisplayName("他ユーザーが同じ messageId を指定しても、他人のブックマーク行は消えない")
        void 他人のブックマーク行は消えない() throws Exception {
            setAuth(outsiderId);
            mockMvc.perform(delete("/api/v1/chat/bookmarks/{messageId}", ownerMessageId))
                    .andExpect(status().isNoContent());

            assertThat(bookmarkRepository.findByUserIdAndMessageId(ownerId, ownerMessageId)).isPresent();
        }

        @Test
        @DisplayName("正常系: 本人は自分のブックマークを削除できる")
        void 本人は自分のブックマークを削除できる() throws Exception {
            setAuth(ownerId);
            mockMvc.perform(delete("/api/v1/chat/bookmarks/{messageId}", ownerMessageId))
                    .andExpect(status().isNoContent());

            assertThat(bookmarkRepository.findByUserIdAndMessageId(ownerId, ownerMessageId)).isEmpty();
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 3. ChatChannelController#listChannels（自己スコープ）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("3. ChatChannelController#listChannels（チャンネル一覧・自己スコープ）")
    class ListChannels {

        @Test
        @DisplayName("未認証は401")
        void 未認証は401() throws Exception {
            SecurityContextHolder.clearContext();
            mockMvc.perform(get("/api/v1/chat/channels"))
                    .andExpect(status().isUnauthorized());
        }

        @Test
        @DisplayName("参加していないチャンネルは混入しない")
        void 非参加チャンネルは混入しない() throws Exception {
            setAuth(outsiderId);
            mockMvc.perform(get("/api/v1/chat/channels"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data[*].id", not(hasItem(teamChannelId.intValue()))))
                    .andExpect(jsonPath("$.data[*].id", not(hasItem(dmChannelId.intValue()))));
        }

        @Test
        @DisplayName("正常系: 参加中のチャンネルが返る")
        void 参加中チャンネルが返る() throws Exception {
            setAuth(memberId);
            mockMvc.perform(get("/api/v1/chat/channels"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data[*].id", hasItem(teamChannelId.intValue())));
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 4. ChatChannelController#createChannel（スコープ所属・非公開は ADMIN 以上）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("4. ChatChannelController#createChannel（チャンネル作成・スコープ所属を要求）")
    class CreateChannel {

        @Test
        @DisplayName("未認証は401")
        void 未認証は401() throws Exception {
            SecurityContextHolder.clearContext();
            mockMvc.perform(post("/api/v1/chat/channels")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(json(Map.of(
                                    "channelType", "TEAM_PUBLIC",
                                    "teamId", teamId,
                                    "name", "CHATAUTHZ 未認証作成"))))
                    .andExpect(status().isUnauthorized());
        }

        @Test
        @DisplayName("非所属ユーザーが他チームの teamId を指定した TEAM_PUBLIC 作成は403（チャンネルも作られない）")
        void 非所属の越境作成は403() throws Exception {
            setAuth(outsiderId);
            String name = "CHATAUTHZ 越境作成チャンネル";
            mockMvc.perform(post("/api/v1/chat/channels")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(json(Map.of(
                                    "channelType", "TEAM_PUBLIC",
                                    "teamId", teamId,
                                    "name", name))))
                    .andExpect(status().isForbidden());

            assertThat(channelRepository.existsByTeamIdAndNameAndDeletedAtIsNull(teamId, name)).isFalse();
        }

        @Test
        @DisplayName("チーム所属の一般メンバーによる TEAM_PRIVATE 作成は403（非公開は ADMIN 以上）")
        void 一般メンバーの非公開作成は403() throws Exception {
            setAuth(memberId);
            String name = "CHATAUTHZ 非公開チャンネル";
            mockMvc.perform(post("/api/v1/chat/channels")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(json(Map.of(
                                    "channelType", "TEAM_PRIVATE",
                                    "teamId", teamId,
                                    "name", name))))
                    .andExpect(status().isForbidden());

            assertThat(channelRepository.existsByTeamIdAndNameAndDeletedAtIsNull(teamId, name)).isFalse();
        }

        @Test
        @DisplayName("チーム所属の一般メンバーによる isPrivate=true の作成は403（非公開は ADMIN 以上）")
        void 一般メンバーのisPrivate作成は403() throws Exception {
            setAuth(memberId);
            String name = "CHATAUTHZ isPrivate チャンネル";
            mockMvc.perform(post("/api/v1/chat/channels")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(json(Map.of(
                                    "channelType", "TEAM_PUBLIC",
                                    "teamId", teamId,
                                    "name", name,
                                    "isPrivate", true))))
                    .andExpect(status().isForbidden());

            assertThat(channelRepository.existsByTeamIdAndNameAndDeletedAtIsNull(teamId, name)).isFalse();
        }

        @Test
        @DisplayName("正常系: チーム所属メンバーは TEAM_PUBLIC を201で作成できる")
        void 所属メンバーの公開作成は201() throws Exception {
            setAuth(memberId);
            String name = "CHATAUTHZ 所属メンバーの公開チャンネル";
            mockMvc.perform(post("/api/v1/chat/channels")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(json(Map.of(
                                    "channelType", "TEAM_PUBLIC",
                                    "teamId", teamId,
                                    "name", name))))
                    .andExpect(status().isCreated());
        }

        @Test
        @DisplayName("正常系: チーム ADMIN は TEAM_PRIVATE を201で作成できる")
        void ADMINの非公開作成は201() throws Exception {
            setAuth(teamAdminId);
            String name = "CHATAUTHZ ADMIN の非公開チャンネル";
            mockMvc.perform(post("/api/v1/chat/channels")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(json(Map.of(
                                    "channelType", "TEAM_PRIVATE",
                                    "teamId", teamId,
                                    "name", name))))
                    .andExpect(status().isCreated());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 5. ChatChannelController#getChannel（現役メンバー限定）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("5. ChatChannelController#getChannel（チャンネル詳細・現役メンバー限定）")
    class GetChannel {

        @Test
        @DisplayName("未認証は401")
        void 未認証は401() throws Exception {
            SecurityContextHolder.clearContext();
            mockMvc.perform(get("/api/v1/chat/channels/{channelId}", dmChannelId))
                    .andExpect(status().isUnauthorized());
        }

        @Test
        @DisplayName("非メンバーが他人の DM を指定→403（DM 相手の情報を返さない）")
        void 非メンバーのDM閲覧は404() throws Exception {
            setAuth(outsiderId);
            mockMvc.perform(get("/api/v1/chat/channels/{channelId}", dmChannelId))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.data").doesNotExist());
        }

        @Test
        @DisplayName("非メンバーがチームチャンネルを指定→403")
        void 非メンバーのチームチャンネル閲覧は404() throws Exception {
            setAuth(outsiderId);
            mockMvc.perform(get("/api/v1/chat/channels/{channelId}", teamChannelId))
                    .andExpect(status().isNotFound());
        }

        @Test
        @DisplayName("正常系: メンバーは200で詳細を取得できる")
        void メンバーは200() throws Exception {
            setAuth(memberId);
            mockMvc.perform(get("/api/v1/chat/channels/{channelId}", dmChannelId))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.id").value(dmChannelId.intValue()));
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 6. ChatChannelController#addMembers（OWNER / ADMIN 限定）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("6. ChatChannelController#addMembers（メンバー追加・OWNER/ADMIN 限定）")
    class AddMembers {

        @Test
        @DisplayName("未認証は401")
        void 未認証は401() throws Exception {
            SecurityContextHolder.clearContext();
            mockMvc.perform(post("/api/v1/chat/channels/{channelId}/members", teamChannelId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(json(Map.of("userIds", List.of(outsiderId)))))
                    .andExpect(status().isUnauthorized());
        }

        @Test
        @DisplayName("一般 MEMBER による追加は403（メンバー行も増えない）")
        void 一般メンバーの追加は403() throws Exception {
            setAuth(memberId);
            mockMvc.perform(post("/api/v1/chat/channels/{channelId}/members", teamChannelId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(json(Map.of("userIds", List.of(outsiderId)))))
                    .andExpect(status().isForbidden());

            assertThat(memberRepository.existsByChannelIdAndUserId(teamChannelId, outsiderId)).isFalse();
        }

        @Test
        @DisplayName("非メンバーによる追加は不在と同一の404")
        void 非メンバーの追加は404() throws Exception {
            setAuth(outsiderId);
            mockMvc.perform(post("/api/v1/chat/channels/{channelId}/members", teamChannelId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(json(Map.of("userIds", List.of(outsiderId)))))
                    .andExpect(status().isNotFound());

            assertThat(memberRepository.existsByChannelIdAndUserId(teamChannelId, outsiderId)).isFalse();
        }

        @Test
        @DisplayName("正常系: OWNER は201でメンバーを追加できる")
        void OWNERの追加は201() throws Exception {
            setAuth(ownerId);
            mockMvc.perform(post("/api/v1/chat/channels/{channelId}/members", teamChannelId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(json(Map.of("userIds", List.of(teamAdminId)))))
                    .andExpect(status().isCreated());

            assertThat(memberRepository.existsByChannelIdAndUserId(teamChannelId, teamAdminId)).isTrue();
        }

        @Test
        @DisplayName("異常系: OWNERでもチーム非所属者は追加できない")
        void OWNERでもチーム非所属者の追加は403() throws Exception {
            setAuth(ownerId);
            mockMvc.perform(post("/api/v1/chat/channels/{channelId}/members", teamChannelId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(json(Map.of("userIds", List.of(outsiderId)))))
                    .andExpect(status().isForbidden());

            assertThat(memberRepository.existsByChannelIdAndUserId(teamChannelId, outsiderId)).isFalse();
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 7. ChatChannelController#removeMember（他人の除外は OWNER/ADMIN 限定）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("7. ChatChannelController#removeMember（メンバー除外・他人の除外は OWNER/ADMIN 限定）")
    class RemoveMember {

        @Test
        @DisplayName("未認証は401")
        void 未認証は401() throws Exception {
            SecurityContextHolder.clearContext();
            mockMvc.perform(delete("/api/v1/chat/channels/{channelId}/members/{userId}",
                            teamChannelId, memberId))
                    .andExpect(status().isUnauthorized());
        }

        @Test
        @DisplayName("一般 MEMBER が他人をキック→403（対象のメンバー行は残る）")
        void 一般メンバーのキックは403() throws Exception {
            setAuth(memberId);
            mockMvc.perform(delete("/api/v1/chat/channels/{channelId}/members/{userId}",
                            teamChannelId, ownerId))
                    .andExpect(status().isForbidden());

            assertThat(memberRepository.existsByChannelIdAndUserId(teamChannelId, ownerId)).isTrue();
        }

        @Test
        @DisplayName("非メンバーが他人をキック→403")
        void 非メンバーのキックは404() throws Exception {
            setAuth(outsiderId);
            mockMvc.perform(delete("/api/v1/chat/channels/{channelId}/members/{userId}",
                            teamChannelId, memberId))
                    .andExpect(status().isNotFound());

            assertThat(memberRepository.existsByChannelIdAndUserId(teamChannelId, memberId)).isTrue();
        }

        @Test
        @DisplayName("正常系: 自分自身の退出は204で成立する")
        void 自分自身の退出は204() throws Exception {
            setAuth(memberId);
            mockMvc.perform(delete("/api/v1/chat/channels/{channelId}/members/{userId}",
                            teamChannelId, memberId))
                    .andExpect(status().isNoContent());

            assertThat(memberRepository.existsByChannelIdAndUserId(teamChannelId, memberId)).isFalse();
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 8. ChatChannelController#changeRole（OWNER / ADMIN 限定）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("8. ChatChannelController#changeRole（ロール変更・OWNER/ADMIN 限定）")
    class ChangeRole {

        @Test
        @DisplayName("未認証は401")
        void 未認証は401() throws Exception {
            SecurityContextHolder.clearContext();
            mockMvc.perform(patch("/api/v1/chat/channels/{channelId}/members/{userId}/role",
                            teamChannelId, memberId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"role\":\"OWNER\"}"))
                    .andExpect(status().isUnauthorized());
        }

        @Test
        @DisplayName("一般 MEMBER が自分を OWNER に昇格→403（ロールは MEMBER のまま）")
        void 一般メンバーの自己昇格は403() throws Exception {
            setAuth(memberId);
            mockMvc.perform(patch("/api/v1/chat/channels/{channelId}/members/{userId}/role",
                            teamChannelId, memberId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"role\":\"OWNER\"}"))
                    .andExpect(status().isForbidden());

            ChatChannelMemberEntity intact = memberRepository
                    .findByChannelIdAndUserId(teamChannelId, memberId).orElseThrow();
            assertThat(intact.getRole()).isEqualTo(ChannelMemberRole.MEMBER);
        }

        @Test
        @DisplayName("正常系: OWNER は他メンバーのロールを200で変更できる")
        void OWNERのロール変更は200() throws Exception {
            setAuth(ownerId);
            mockMvc.perform(patch("/api/v1/chat/channels/{channelId}/members/{userId}/role",
                            teamChannelId, memberId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"role\":\"ADMIN\"}"))
                    .andExpect(status().isOk());

            ChatChannelMemberEntity changed = memberRepository
                    .findByChannelIdAndUserId(teamChannelId, memberId).orElseThrow();
            assertThat(changed.getRole()).isEqualTo(ChannelMemberRole.ADMIN);
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 9. ChatChannelController#startConversation（相手の受信可否を人数によらず同一判定）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("9. ChatChannelController#startConversation（会話開始・相手の受信設定を保証）")
    class StartConversation {

        @Test
        @DisplayName("未認証は401")
        void 未認証は401() throws Exception {
            SecurityContextHolder.clearContext();
            mockMvc.perform(post("/api/v1/chat/channels/conversations")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(json(Map.of("userIds", List.of(memberId)))))
                    .andExpect(status().isUnauthorized());
        }

        @Test
        @DisplayName("相手が自分をブロックしている場合は403（チャンネルも作られない）")
        void ブロックされている相手への会話開始は403() throws Exception {
            setAuth(ownerId);
            int before = memberRepository.findByUserId(blockerId).size();

            mockMvc.perform(post("/api/v1/chat/channels/conversations")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(json(Map.of("userIds", List.of(blockerId)))))
                    .andExpect(status().isForbidden());

            assertThat(memberRepository.findByUserId(blockerId)).hasSize(before);
        }

        @Test
        @DisplayName("Zimmer（2名以上）でも相手の DM 受信範囲設定で拒否される403（1対1と同一判定）"
            + "（設計書 F04.2_chat.md 「エラーレスポンス」表: 403=相手ユーザーにブロックされている/"
            + "DM受信制限に抵触。認可監査Wave6ロットEで CHAT_017 に 403 を登録した）")
        void Zimmerでも受信範囲設定で拒否される() throws Exception {
            setAuth(ownerId);
            int before = memberRepository.findByUserId(dmRestrictedId).size();

            mockMvc.perform(post("/api/v1/chat/channels/conversations")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(json(Map.of("userIds", List.of(dmRestrictedId, teamAdminId)))))
                    .andExpect(status().isForbidden());

            assertThat(memberRepository.findByUserId(dmRestrictedId)).hasSize(before);
        }

        @Test
        @DisplayName("正常系: 受信可能な相手との会話は成立する")
        void 受信可能な相手との会話は成立する() throws Exception {
            setAuth(ownerId);
            mockMvc.perform(post("/api/v1/chat/channels/conversations")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(json(Map.of("userIds", List.of(teamAdminId)))))
                    .andExpect(status().isCreated());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 10. ChatChannelController#inviteToZimmer（招待元 Kabine のメンバー限定）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("10. ChatChannelController#inviteToZimmer（Kabine からの招待・招待元メンバー限定）")
    class InviteToZimmer {

        @Test
        @DisplayName("未認証は401")
        void 未認証は401() throws Exception {
            SecurityContextHolder.clearContext();
            mockMvc.perform(post("/api/v1/chat/channels/{channelId}/invite-to-zimmer", dmChannelId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(json(Map.of("userIds", List.of(teamAdminId)))))
                    .andExpect(status().isUnauthorized());
        }

        @Test
        @DisplayName("対象 Kabine の非メンバーによる招待は不在と同一の404（Zimmer も作られない）")
        void 非メンバーの招待は404() throws Exception {
            setAuth(outsiderId);
            int before = memberRepository.findByUserId(teamAdminId).size();

            mockMvc.perform(post("/api/v1/chat/channels/{channelId}/invite-to-zimmer", dmChannelId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(json(Map.of("userIds", List.of(teamAdminId)))))
                    .andExpect(status().isNotFound());

            assertThat(memberRepository.findByUserId(teamAdminId)).hasSize(before);
        }

        @Test
        @DisplayName("正常系: Kabine のメンバーは201で Zimmer を作成できる")
        void Kabineメンバーの招待は201() throws Exception {
            setAuth(ownerId);
            mockMvc.perform(post("/api/v1/chat/channels/{channelId}/invite-to-zimmer", dmChannelId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(json(Map.of("userIds", List.of(teamAdminId)))))
                    .andExpect(status().isCreated());

            assertThat(memberRepository.findByUserId(teamAdminId)).isNotEmpty();
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 11. ChatChannelController#updateSettings（自己スコープ）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("11. ChatChannelController#updateSettings（チャンネル個人設定・自己スコープ）")
    class UpdateSettings {

        @Test
        @DisplayName("未認証は401")
        void 未認証は401() throws Exception {
            SecurityContextHolder.clearContext();
            mockMvc.perform(patch("/api/v1/chat/channels/{channelId}/settings", teamChannelId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"isMuted\":true}"))
                    .andExpect(status().isUnauthorized());
        }

        @Test
        @DisplayName("非メンバーは弾かれ、他人の設定行は書き換わらない")
        void 非メンバーは弾かれ他人の設定は不変() throws Exception {
            setAuth(outsiderId);
            mockMvc.perform(patch("/api/v1/chat/channels/{channelId}/settings", teamChannelId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"isMuted\":true,\"isPinned\":true}"))
                    .andExpect(status().isBadRequest());

            ChatChannelMemberEntity intact = memberRepository
                    .findByChannelIdAndUserId(teamChannelId, memberId).orElseThrow();
            assertThat(intact.getIsMuted()).isFalse();
            assertThat(intact.getIsPinned()).isFalse();
        }

        @Test
        @DisplayName("正常系: メンバーは自分の設定行のみ200で更新できる")
        void メンバーは自分の設定のみ更新できる() throws Exception {
            setAuth(memberId);
            mockMvc.perform(patch("/api/v1/chat/channels/{channelId}/settings", teamChannelId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"isMuted\":true}"))
                    .andExpect(status().isOk());

            assertThat(memberRepository.findByChannelIdAndUserId(teamChannelId, memberId)
                    .orElseThrow().getIsMuted()).isTrue();
            assertThat(memberRepository.findByChannelIdAndUserId(teamChannelId, ownerId)
                    .orElseThrow().getIsMuted()).isFalse();
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 12. ChatChannelController#updateMySettings（自己スコープ）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("12. ChatChannelController#updateMySettings（自分の個人設定更新・自己スコープ）")
    class UpdateMySettings {

        @Test
        @DisplayName("未認証は401")
        void 未認証は401() throws Exception {
            SecurityContextHolder.clearContext();
            mockMvc.perform(patch("/api/v1/chat/channels/{channelId}/members/me", teamChannelId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"is_muted\":true}"))
                    .andExpect(status().isUnauthorized());
        }

        @Test
        @DisplayName("非メンバーは弾かれ、他人の設定行は書き換わらない")
        void 非メンバーは弾かれ他人の設定は不変() throws Exception {
            setAuth(outsiderId);
            mockMvc.perform(patch("/api/v1/chat/channels/{channelId}/members/me", teamChannelId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"is_muted\":true,\"is_pinned\":true}"))
                    .andExpect(status().isBadRequest());

            ChatChannelMemberEntity intact = memberRepository
                    .findByChannelIdAndUserId(teamChannelId, memberId).orElseThrow();
            assertThat(intact.getIsMuted()).isFalse();
            assertThat(intact.getIsPinned()).isFalse();
        }

        @Test
        @DisplayName("正常系: メンバーは自分の設定行のみ200で更新できる")
        void メンバーは自分の設定のみ更新できる() throws Exception {
            setAuth(memberId);
            mockMvc.perform(patch("/api/v1/chat/channels/{channelId}/members/me", teamChannelId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"is_pinned\":true}"))
                    .andExpect(status().isOk());

            assertThat(memberRepository.findByChannelIdAndUserId(teamChannelId, memberId)
                    .orElseThrow().getIsPinned()).isTrue();
            assertThat(memberRepository.findByChannelIdAndUserId(teamChannelId, ownerId)
                    .orElseThrow().getIsPinned()).isFalse();
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 13. ChatChannelController#generateIconUploadUrl（OWNER / ADMIN 限定）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("13. ChatChannelController#generateIconUploadUrl（アイコン署名URL・OWNER/ADMIN 限定）")
    class GenerateIconUploadUrl {

        @Test
        @DisplayName("未認証は401")
        void 未認証は401() throws Exception {
            SecurityContextHolder.clearContext();
            mockMvc.perform(post("/api/v1/chat/channels/{channelId}/icon/upload-url", teamChannelId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(iconRequestJson()))
                    .andExpect(status().isUnauthorized());
        }

        @Test
        @DisplayName("一般 MEMBER は403")
        void 一般メンバーは403() throws Exception {
            setAuth(memberId);
            mockMvc.perform(post("/api/v1/chat/channels/{channelId}/icon/upload-url", teamChannelId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(iconRequestJson()))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.data").doesNotExist());
        }

        @Test
        @DisplayName("非メンバーは不在と同一の404")
        void 非メンバーは404() throws Exception {
            setAuth(outsiderId);
            mockMvc.perform(post("/api/v1/chat/channels/{channelId}/icon/upload-url", teamChannelId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(iconRequestJson()))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.data").doesNotExist());
        }

        @Test
        @DisplayName("正常系: OWNER は200で署名URLを取得できる")
        void OWNERは200() throws Exception {
            setAuth(ownerId);
            mockMvc.perform(post("/api/v1/chat/channels/{channelId}/icon/upload-url", teamChannelId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(iconRequestJson()))
                    .andExpect(status().isOk());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 14. ChatMessageController#editMessage（送信者本人限定）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("14. ChatMessageController#editMessage（メッセージ編集・送信者本人限定）")
    class EditMessage {

        @Test
        @DisplayName("未認証は401")
        void 未認証は401() throws Exception {
            SecurityContextHolder.clearContext();
            mockMvc.perform(patch("/api/v1/chat/messages/{messageId}", ownerMessageId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"body\":\"改竄\"}"))
                    .andExpect(status().isUnauthorized());
        }

        @Test
        @DisplayName("同一チャンネルの他メンバーによる編集は403（本文は書き換わらない）")
        void 他メンバーの編集は403() throws Exception {
            setAuth(memberId);
            mockMvc.perform(patch("/api/v1/chat/messages/{messageId}", ownerMessageId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"body\":\"改竄\"}"))
                    .andExpect(status().isForbidden());

            assertThat(messageRepository.findById(ownerMessageId).orElseThrow().getBody())
                    .isEqualTo(OWNER_MESSAGE_BODY);
        }

        @Test
        @DisplayName("非メンバーによる編集は不在と同一の404（本文は書き換わらない）")
        void 非メンバーの編集は404() throws Exception {
            setAuth(outsiderId);
            mockMvc.perform(patch("/api/v1/chat/messages/{messageId}", ownerMessageId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"body\":\"改竄\"}"))
                    .andExpect(status().isNotFound());

            assertThat(messageRepository.findById(ownerMessageId).orElseThrow().getBody())
                    .isEqualTo(OWNER_MESSAGE_BODY);
        }

        @Test
        @DisplayName("正常系: 送信者本人は200で編集できる")
        void 送信者本人は200() throws Exception {
            setAuth(ownerId);
            mockMvc.perform(patch("/api/v1/chat/messages/{messageId}", ownerMessageId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"body\":\"CHATAUTHZ 本人の編集後\"}"))
                    .andExpect(status().isOk());

            assertThat(messageRepository.findById(ownerMessageId).orElseThrow().getBody())
                    .isEqualTo("CHATAUTHZ 本人の編集後");
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 15. ChatMessageController#deleteMessage（送信者本人限定）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("15. ChatMessageController#deleteMessage（メッセージ削除・送信者本人限定）")
    class DeleteMessage {

        @Test
        @DisplayName("未認証は401")
        void 未認証は401() throws Exception {
            SecurityContextHolder.clearContext();
            mockMvc.perform(delete("/api/v1/chat/messages/{messageId}", ownerMessageId))
                    .andExpect(status().isUnauthorized());
        }

        @Test
        @DisplayName("同一チャンネルの他メンバーによる削除は403（論理削除もされない）")
        void 他メンバーの削除は403() throws Exception {
            setAuth(memberId);
            mockMvc.perform(delete("/api/v1/chat/messages/{messageId}", ownerMessageId))
                    .andExpect(status().isForbidden());

            // @Transactional 内では findById が 1 次キャッシュに当たるため entity の状態を見る。
            assertThat(messageRepository.findById(ownerMessageId).orElseThrow().getDeletedAt()).isNull();
        }

        @Test
        @DisplayName("非メンバーによる削除は不在と同一の404（論理削除もされない）")
        void 非メンバーの削除は404() throws Exception {
            setAuth(outsiderId);
            mockMvc.perform(delete("/api/v1/chat/messages/{messageId}", ownerMessageId))
                    .andExpect(status().isNotFound());

            assertThat(messageRepository.findById(ownerMessageId).orElseThrow().getDeletedAt()).isNull();
        }

        @Test
        @DisplayName("正常系: 送信者本人は204で論理削除できる")
        void 送信者本人は204() throws Exception {
            setAuth(ownerId);
            mockMvc.perform(delete("/api/v1/chat/messages/{messageId}", ownerMessageId))
                    .andExpect(status().isNoContent());

            assertThat(messageRepository.findById(ownerMessageId).orElseThrow().getDeletedAt()).isNotNull();
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 16. ChatReadController#markAsRead（自己スコープ）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("16. ChatReadController#markAsRead（既読・自己スコープ）")
    class MarkAsRead {

        @Test
        @DisplayName("未認証は401")
        void 未認証は401() throws Exception {
            SecurityContextHolder.clearContext();
            mockMvc.perform(post("/api/v1/chat/channels/{channelId}/read", teamChannelId))
                    .andExpect(status().isUnauthorized());
        }

        @Test
        @DisplayName("非メンバーは弾かれ、他人の未読カウントは変わらない")
        void 非メンバーは弾かれ他人の未読は不変() throws Exception {
            setAuth(outsiderId);
            mockMvc.perform(post("/api/v1/chat/channels/{channelId}/read", teamChannelId))
                    .andExpect(status().isBadRequest());

            assertThat(memberRepository.findByChannelIdAndUserId(teamChannelId, memberId)
                    .orElseThrow().getUnreadCount()).isEqualTo(5);
        }

        @Test
        @DisplayName("正常系: メンバーは自分の未読のみ204でリセットできる")
        void メンバーは自分の未読のみリセットできる() throws Exception {
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM chat_unread_cutover WHERE id = 1", Integer.class)).isZero();
            jdbc.update("UPDATE chat_channel_members SET unread_count = 3 WHERE channel_id = ? AND user_id = ?",
                    teamChannelId, ownerId);
            java.time.LocalDateTime before = jdbc.queryForObject("SELECT UTC_TIMESTAMP()", java.time.LocalDateTime.class);
            setAuth(memberId);
            mockMvc.perform(post("/api/v1/chat/channels/{channelId}/read", teamChannelId))
                    .andExpect(status().isNoContent());

            assertThat(jdbc.queryForObject("SELECT unread_count FROM chat_channel_members WHERE channel_id = ? AND user_id = ?",
                    Integer.class, teamChannelId, memberId)).isZero();
            assertThat(jdbc.queryForObject("SELECT unread_count FROM chat_channel_members WHERE channel_id = ? AND user_id = ?",
                    Integer.class, teamChannelId, ownerId)).isEqualTo(3);
            // native既読UPDATE後の契約は、準備時の管理行ではなくDBから読み直して検証する。
            em.clear();
            ChatChannelMemberEntity refreshed = memberRepository.findByChannelIdAndUserId(teamChannelId, memberId).orElseThrow();
            assertThat(refreshed.getUnreadCount()).isZero();
            java.time.LocalDateTime after = jdbc.queryForObject("SELECT UTC_TIMESTAMP()", java.time.LocalDateTime.class);
            java.time.LocalDateTime actual = jdbc.queryForObject(
                    "SELECT last_read_at FROM chat_channel_members WHERE channel_id = ? AND user_id = ?",
                    java.time.LocalDateTime.class, teamChannelId, memberId);
            assertThat(actual).isBetween(before, after);
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 17. ChatUploadController#generateUploadUrl（投稿認可を経てから署名）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("17. ChatUploadController#generateUploadUrl（アップロード署名URL・投稿認可を要求）")
    class GenerateUploadUrl {

        @Test
        @DisplayName("未認証は401")
        void 未認証は401() throws Exception {
            SecurityContextHolder.clearContext();
            mockMvc.perform(post("/api/v1/chat/files/upload-url")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(uploadRequestJson(teamChannelId)))
                    .andExpect(status().isUnauthorized());
        }

        @Test
        @DisplayName("非メンバーが他人のチャンネル ID を指定→403（署名 URL を返さない）")
        void 非メンバーの署名URL取得は404() throws Exception {
            setAuth(outsiderId);
            mockMvc.perform(post("/api/v1/chat/files/upload-url")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(uploadRequestJson(teamChannelId)))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.data").doesNotExist());
        }

        @Test
        @DisplayName("非メンバーが他人の DM チャンネル ID を指定→403")
        void 非メンバーのDM指定は404() throws Exception {
            setAuth(outsiderId);
            mockMvc.perform(post("/api/v1/chat/files/upload-url")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(uploadRequestJson(dmChannelId)))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.data").doesNotExist());
        }

        @Test
        @DisplayName("正常系: メンバーは200で署名URLを取得できる")
        void メンバーは200() throws Exception {
            setAuth(memberId);
            mockMvc.perform(post("/api/v1/chat/files/upload-url")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(uploadRequestJson(teamChannelId)))
                    .andExpect(status().isOk());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 18. ChatUploadController#generateDownloadUrl（閲覧認可を経てから署名）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("18. ChatUploadController#generateDownloadUrl（ダウンロード署名URL・閲覧認可を要求）")
    class GenerateDownloadUrl {

        @Test
        @DisplayName("未認証は401")
        void 未認証は401() throws Exception {
            SecurityContextHolder.clearContext();
            mockMvc.perform(get("/api/v1/chat/files/{fileKey}/download-url", attachmentFileKey))
                    .andExpect(status().isUnauthorized());
        }

        @Test
        @DisplayName("非メンバーが他人のチャンネルの添付キーを指定→403（署名 URL を返さない）")
        void 非メンバーの添付ダウンロードは404() throws Exception {
            setAuth(outsiderId);
            mockMvc.perform(get("/api/v1/chat/files/{fileKey}/download-url", attachmentFileKey))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.data").doesNotExist());
        }

        @Test
        @DisplayName("チャットが管理していない任意のキーは404（存在を秘匿する）")
        void 管理外キーは404() throws Exception {
            setAuth(memberId);
            mockMvc.perform(get("/api/v1/chat/files/{fileKey}/download-url",
                            "chatauthz-unmanaged-key-" + ABSENT_ID))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.data").doesNotExist());
        }

        @Test
        @DisplayName("正常系: 当該チャンネルのメンバーは200で署名URLを取得できる")
        void メンバーは200() throws Exception {
            setAuth(memberId);
            mockMvc.perform(get("/api/v1/chat/files/{fileKey}/download-url", attachmentFileKey))
                    .andExpect(status().isOk());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // ヘルパー（金型 TodoPersonalScopeContractIT より写経）
    // ═════════════════════════════════════════════════════════════════════

    private String json(Map<String, ?> body) throws Exception {
        return objectMapper.writeValueAsString(body);
    }

    /**
     * {@code storage_plans} のスコープ別デフォルトプランを用意する（値は本番シード {@code V9.069} と同一）。
     *
     * <p>ストレージサブスクリプションの自動払い出しは {@code REQUIRES_NEW} の独立トランザクションで走り、
     * テストメソッドのトランザクション内の未コミット行を参照できない。そのため本 seed も
     * {@code REQUIRES_NEW} でコミットして、払い出しから確実に見えるようにする。
     * 既存行があるときは作らないため、テスト間で重複しない。</p>
     */
    private void ensureDefaultStoragePlans() {
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        tx.executeWithoutResult(status -> {
            ensureDefaultStoragePlan("ORGANIZATION", "フリー（組織）", 53_687_091_200L);
            ensureDefaultStoragePlan("TEAM", "フリー（チーム）", 5_368_709_120L);
            ensureDefaultStoragePlan("PERSONAL", "フリー（個人）", 1_073_741_824L);
        });
    }

    private void ensureDefaultStoragePlan(String scopeLevel, String name, long includedBytes) {
        if (storagePlanRepository
                .findFirstByScopeLevelAndIsDefaultTrueAndDeletedAtIsNull(scopeLevel).isPresent()) {
            return;
        }
        storagePlanRepository.save(StoragePlanEntity.builder()
                .name(name)
                .scopeLevel(scopeLevel)
                .includedBytes(includedBytes)
                .maxBytes(includedBytes)
                .priceMonthly(BigDecimal.ZERO)
                .isDefault(true)
                .sortOrder((short) 1)
                .build());
    }

    private static String iconRequestJson() {
        return "{\"file_name\":\"icon.png\",\"content_type\":\"image/png\",\"file_size\":1024}";
    }

    private static String uploadRequestJson(Long channelId) {
        return "{\"channelId\":" + channelId
                + ",\"fileName\":\"shiryou.pdf\""
                + ",\"contentType\":\"application/pdf\""
                + ",\"fileSize\":1024}";
    }

    private enum UploadKind {
        ATTACHMENT("application/pdf"),
        ICON("image/png");

        private final String contentType;

        UploadKind(String contentType) {
            this.contentType = contentType;
        }

        MockHttpServletRequestBuilder request(Long channelId) {
            return switch (this) {
                case ATTACHMENT -> post("/api/v1/chat/files/upload-url").content(uploadRequestJson(channelId));
                case ICON -> post("/api/v1/chat/channels/{channelId}/icon/upload-url", channelId)
                        .content(iconRequestJson());
            };
        }
    }

    private record UploadRace(ScopeLifecycleKind kind, Long parent, String slug, Long owner, Long channel) {
        String parentTable() {
            return kind == ScopeLifecycleKind.TEAM ? "teams" : "organizations";
        }

        String parentColumn() {
            return kind == ScopeLifecycleKind.TEAM ? "team_id" : "organization_id";
        }

        String key() {
            return "chat/" + kind.name() + "/" + parent + "/" + slug + "/upload";
        }

        String url() {
            return "https://storage.test.invalid/upload/" + key();
        }
    }

    private static Stream<Arguments> uploadsByScope() {
        return Stream.of(ScopeLifecycleKind.values())
                .flatMap(kind -> Stream.of(UploadKind.values()).map(upload -> Arguments.of(kind, upload)));
    }

    @ParameterizedTest
    @MethodSource("uploadsByScope")
    @DisplayName("署名中に親削除が先に確定すると URL を返さず PENDING ACL を登録しない")
    void uploadLifecycle_deletionFirst(ScopeLifecycleKind kind, UploadKind upload) throws Exception {
        TestTransaction.end();
        var fixture = commitUploadRace(kind);
        try {
            stubRaceSigner(fixture, () -> deleteUploadParent(fixture));

            var response = runUploadRace(fixture, upload);
            var body = objectMapper.readTree(response.getContentAsString(StandardCharsets.UTF_8));
            assertThat(deletedUploadParents(fixture)).isEqualTo(1L);
            assertThat(response.getStatus()).isEqualTo(404);
            assertThat(body.path("error").path("code").asText()).isEqualTo("CHAT_001");
            assertThat(body.path("data").isMissingNode() || body.path("data").isNull()).isTrue();
            assertThat(storageAclRepository.findByFileKey(fixture.key())).isEmpty();
        } finally {
            cleanupUploadRace(fixture);
        }
    }

    @ParameterizedTest
    @MethodSource("uploadsByScope")
    @DisplayName("PENDING ACL 登録が先なら親削除は同じ共通ロックで登録確定を待つ")
    void uploadLifecycle_registrationFirst(ScopeLifecycleKind kind, UploadKind upload) throws Exception {
        TestTransaction.end();
        var fixture = commitUploadRace(kind);
        try (var executor = Executors.newFixedThreadPool(2)) {
            stubRaceSigner(fixture, () -> {});

            var response = ScopeLifecycleRaceTestSupport.businessBeforeDeletion(executor, transactionManager, em,
                    sql -> sql.stripLeading().startsWith("insert into storage_acls"),
                    () -> runUploadRace(fixture, upload), () -> deleteUploadParent(fixture));

            assertThat(response.getStatus()).isEqualTo(200);
            var data = objectMapper.readTree(response.getContentAsString(StandardCharsets.UTF_8)).path("data");
            assertThat(data.path("uploadUrl").asText()).isEqualTo(fixture.url());
            assertThat(data.path("fileKey").asText()).isEqualTo(fixture.key());
            assertThat(deletedUploadParents(fixture)).isEqualTo(1L);
            var acl = storageAclRepository.findByFileKey(fixture.key()).orElseThrow();
            assertThat(acl.getStatus()).isEqualTo(StorageAclStatus.PENDING);
            assertThat(acl.getAclMode()).isEqualTo(StorageAclMode.CONTENT_BOUND);
            assertThat(acl.getOwnerId()).isEqualTo(fixture.owner());
            assertThat(acl.getScopeType()).isEqualTo(StorageAclScopeType.valueOf(kind.name()));
            assertThat(acl.getScopeKey()).isEqualTo(fixture.parent().toString());
            assertThat(acl.getContentType()).isEqualTo(upload.contentType);
            assertThat(acl.getParentContentReferenceType()).isEqualTo("CHAT_CHANNEL");
            assertThat(acl.getParentContentReferenceKey()).isEqualTo(fixture.channel().toString());
            assertThat(acl.getAttachmentBindingType()).isNull();
            assertThat(acl.getAttachmentBindingKey()).isNull();
        } finally {
            cleanupUploadRace(fixture);
        }
    }

    private UploadRace commitUploadRace(ScopeLifecycleKind kind) {
        return new TransactionTemplate(transactionManager).execute(status -> {
            var slug = "upload-race-" + UUID.randomUUID().toString().substring(0, 16);
            boolean team = kind == ScopeLifecycleKind.TEAM;
            Long parent;
            if (team) {
                parent = TeamOrgFixtureHelper.insertTeam(em, slug, slug);
            } else {
                var organization = OrganizationEntity.builder().name(slug).slug(slug)
                        .orgType(OrganizationEntity.OrgType.OTHER)
                        .visibility(OrganizationEntity.Visibility.PUBLIC)
                        .hierarchyVisibility(OrganizationEntity.HierarchyVisibility.NONE)
                        .supporterEnabled(true).lifecycleStatus(OrganizationEntity.LifecycleStatus.ACTIVE).build();
                em.persist(organization);
                em.flush();
                parent = organization.getId();
            }
            Long owner = insertUser(slug + "@example.com", "ANYONE");
            MembershipTestHelper.insertMembership(em, owner, ScopeType.valueOf(kind.name()), parent, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, owner, "ADMIN", team ? parent : null, team ? null : parent);
            Long channel = channelRepository.saveAndFlush(ChatChannelEntity.builder()
                    .channelType(team ? ChannelType.TEAM_PUBLIC : ChannelType.ORG_PUBLIC)
                    .teamId(team ? parent : null).organizationId(team ? null : parent)
                    .name(slug).createdBy(owner).isPrivate(false).build()).getId();
            saveMember(channel, owner, ChannelMemberRole.OWNER, 0);
            return new UploadRace(kind, parent, slug, owner, channel);
        });
    }

    private void stubRaceSigner(UploadRace fixture, Runnable duringSigning) {
        doAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive())
                    .as("署名処理中は DB トランザクションを持たない").isFalse();
            String generatedKey = invocation.getArgument(0);
            assertThat(generatedKey).startsWith("chat/" + fixture.kind().name() + "/" + fixture.parent() + "/");
            duringSigning.run();
            Duration ttl = invocation.getArgument(2);
            return new PresignedUploadResult(fixture.url(), fixture.key(), ttl.toSeconds());
        }).when(r2StorageService).generateUploadUrl(any(), any(), any());
    }

    private MockHttpServletResponse runUploadRace(UploadRace fixture, UploadKind upload) {
        try {
            setAuth(fixture.owner());
            return mockMvc.perform(upload.request(fixture.channel()).contentType(MediaType.APPLICATION_JSON))
                    .andReturn().getResponse();
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private void deleteUploadParent(UploadRace fixture) {
        if (fixture.kind() == ScopeLifecycleKind.TEAM) {
            teamService.deleteTeam(fixture.parent(), fixture.owner());
        } else {
            organizationService.deleteOrganization(fixture.parent(), fixture.owner());
        }
    }

    private long deletedUploadParents(UploadRace fixture) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + fixture.parentTable()
                        + " WHERE id = ? AND slug = ? AND deleted_at IS NOT NULL",
                Long.class, fixture.parent(), fixture.slug());
    }

    private void cleanupUploadRace(UploadRace fixture) {
        try {
            if (deletedUploadParents(fixture) > 0) {
                await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM audit_logs WHERE " + fixture.parentColumn() + " = ? AND event_type = ?",
                        Long.class, fixture.parent(), fixture.kind().name() + "_DELETED")).isPositive());
            }
        } finally {
            new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
                jdbc.update("DELETE FROM storage_acls WHERE file_key = ?", fixture.key());
                jdbc.update("DELETE FROM storage_subscriptions WHERE scope_type = ? AND scope_id = ?",
                        fixture.kind().name(), fixture.parent());
                jdbc.update("DELETE FROM chat_channel_members WHERE channel_id = ?", fixture.channel());
                jdbc.update("DELETE FROM chat_channels WHERE id = ?", fixture.channel());
                jdbc.update("DELETE FROM user_roles WHERE user_id = ? AND " + fixture.parentColumn() + " = ?",
                        fixture.owner(), fixture.parent());
                jdbc.update("DELETE FROM memberships WHERE user_id = ? AND scope_type = ? AND scope_id = ?",
                        fixture.owner(), fixture.kind().name(), fixture.parent());
                jdbc.update("DELETE FROM audit_logs WHERE " + fixture.parentColumn() + " = ?", fixture.parent());
                ScopeLifecycleRaceTestSupport.deleteOwnedLockIfPresent(em, fixture.kind().name(), fixture.parent());
                jdbc.update("DELETE FROM " + fixture.parentTable() + " WHERE id = ? AND slug = ?",
                        fixture.parent(), fixture.slug());
                jdbc.update("DELETE FROM users WHERE id = ?", fixture.owner());
            });
        }
    }

    /** 署名 URL 発行が決定的な値を返すようにする（認可通過後に外部依存でステータスが揺れないようにする）。 */
    private void stubStorageService() {
        given(r2StorageService.generateUploadUrl(any(), any(), any()))
                .willAnswer(invocation -> new PresignedUploadResult(
                        "https://storage.test.invalid/upload/" + invocation.getArgument(0),
                        invocation.getArgument(0), 900L));
        given(r2StorageService.generateDownloadUrl(any(), any()))
                .willAnswer(invocation ->
                        "https://storage.test.invalid/download/" + invocation.getArgument(0));
    }

    private Long saveChannel(ChannelType channelType, Long teamIdOrNull, String name, boolean isPrivate) {
        return channelRepository.save(ChatChannelEntity.builder()
                .channelType(channelType)
                .teamId(teamIdOrNull)
                .name(name)
                .isPrivate(isPrivate)
                .createdBy(ownerId)
                .build()).getId();
    }

    private void saveMember(Long channelId, Long userId, ChannelMemberRole role, int unreadCount) {
        memberRepository.save(ChatChannelMemberEntity.builder()
                .channelId(channelId)
                .userId(userId)
                .role(role)
                .unreadCount(unreadCount)
                .build());
    }

    private void setAuth(Long userId) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(userId.toString(), null, List.of()));
    }

    private void insertUserBlock(Long blockerUserId, Long blockedUserId) {
        em.createNativeQuery(
                        "INSERT INTO user_blocks (blocker_id, blocked_id, created_at) "
                                + "VALUES (:blocker, :blocked, NOW())")
                .setParameter("blocker", blockerUserId)
                .setParameter("blocked", blockedUserId)
                .executeUpdate();
    }

    private Long insertUser(String email, String dmReceiveFrom) {
        var emailColumns = MembershipTestHelper.userEmailColumns(em, email);
        em.createNativeQuery(
                        "INSERT INTO users ("
                                + "email_ciphertext, email_lookup, last_name, first_name, display_name, status, "
                                + "is_searchable, handle_searchable, contact_approval_required, "
                                + "online_visibility, dm_receive_from, encryption_key_version, "
                                + "locale, timezone, reporting_restricted, follow_list_visibility, "
                                + "care_notification_enabled, offline_only, "
                                + "created_at, updated_at) "
                                + "VALUES (:ciphertext, :lookup, 'CHATAUTHZ', 'テスト', 'CHATAUTHZ テスト', 'ACTIVE', "
                                + "1, 1, 1, "
                                + "'NOBODY', :dm, 1, "
                                + "'ja', 'Asia/Tokyo', 0, 'PUBLIC', "
                                + "1, 0, "
                                + "NOW(), NOW())")
                .setParameter("ciphertext", emailColumns.ciphertext())
                .setParameter("lookup", emailColumns.lookup())
                .setParameter("dm", dmReceiveFrom)
                .executeUpdate();
        return MembershipTestHelper.findUserIdByEmail(em, email);
    }
}
