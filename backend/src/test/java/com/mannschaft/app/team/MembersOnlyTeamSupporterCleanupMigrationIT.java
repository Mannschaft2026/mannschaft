package com.mannschaft.app.team;

import com.mannschaft.app.chat.ChannelType;
import com.mannschaft.app.chat.entity.ChatChannelEntity;
import com.mannschaft.app.chat.entity.ChatChannelMemberEntity;
import com.mannschaft.app.chat.repository.ChatChannelMemberRepository;
import com.mannschaft.app.chat.repository.ChatChannelRepository;
import com.mannschaft.app.common.token.SecretTokenVault;
import com.mannschaft.app.filesharing.FileScopeType;
import com.mannschaft.app.filesharing.entity.SharedFileEntity;
import com.mannschaft.app.filesharing.entity.SharedFileLinkEntity;
import com.mannschaft.app.filesharing.entity.SharedFolderEntity;
import com.mannschaft.app.filesharing.repository.SharedFileLinkRepository;
import com.mannschaft.app.filesharing.repository.SharedFileRepository;
import com.mannschaft.app.filesharing.repository.SharedFolderRepository;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.role.entity.InviteTokenEntity;
import com.mannschaft.app.role.entity.PermissionGroupEntity;
import com.mannschaft.app.role.entity.UserPermissionGroupEntity;
import com.mannschaft.app.role.repository.InviteTokenRepository;
import com.mannschaft.app.role.repository.PermissionGroupRepository;
import com.mannschaft.app.role.repository.RoleRepository;
import com.mannschaft.app.role.repository.UserPermissionGroupRepository;
import com.mannschaft.app.signage.entity.SignageAccessTokenEntity;
import com.mannschaft.app.signage.entity.SignageScreenEntity;
import com.mannschaft.app.signage.repository.SignageAccessTokenRepository;
import com.mannschaft.app.signage.repository.SignageScreenRepository;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.scopecontent.ScopeContentFixture;
import com.mannschaft.app.support.test.scopecontent.ScopeContentFixture.Actor;
import com.mannschaft.app.supporter.SupporterApplicationStatus;
import com.mannschaft.app.supporter.entity.SupporterApplicationEntity;
import com.mannschaft.app.supporter.repository.SupporterApplicationRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261124-0159 PR-M: 是正 migration {@code V*__enforce_members_only_team_without_supporters.sql} の番人
 * （F01.2 04「CMP-261124-0159 是正 migration」・AC-0159-65〜68）。
 *
 * <p>実際の migration ファイルを classpath から読み、Testcontainers の実 MySQL へ流す（テスト環境の表は Hibernate が作る）。
 * 非公開チームと公開チーム（SUPPORTERS_AND_ABOVE）に同じ構成の是正前データ（在籍サポーター 2・退出済みサポーター 1・GUEST 2
 * （うち 1 人は GUEST 由来の在籍あり）・MEMBER/ADMIN/DEPUTY_ADMIN・PENDING 申請 2・APPROVED 申請 1・SUPPORTER トークン
 * （有効 1・失効済み 1）・MEMBER トークン 1・チームチャンネルの参加行 3・パーミッショングループ割当 3・共有リンク 2・
 * サイネージのトークン（期限あり 1・期限なし 1））を置き、非公開チームだけが是正されることを確かめる。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261124-0159 PR-M 是正 migration（AC-0159-65〜68）")
class MembersOnlyTeamSupporterCleanupMigrationIT extends AbstractMySqlIntegrationTest {

    private static final String MIGRATION_PATTERN =
            "classpath:db/migration/V*__enforce_members_only_team_without_supporters.sql";

    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private RoleRepository roleRepository;
    @Autowired private InviteTokenRepository inviteTokenRepository;
    @Autowired private SupporterApplicationRepository applicationRepository;
    @Autowired private SharedFolderRepository folderRepository;
    @Autowired private SharedFileRepository fileRepository;
    @Autowired private SharedFileLinkRepository linkRepository;
    @Autowired private SignageScreenRepository screenRepository;
    @Autowired private SignageAccessTokenRepository signageTokenRepository;
    @Autowired private ChatChannelRepository chatChannelRepository;
    @Autowired private ChatChannelMemberRepository chatChannelMemberRepository;
    @Autowired private PermissionGroupRepository permissionGroupRepository;
    @Autowired private UserPermissionGroupRepository userPermissionGroupRepository;
    @PersistenceContext private EntityManager em;

    private TransactionTemplate tx;
    private ScopeContentFixture privateTeam;
    private ScopeContentFixture publicTeam;
    private final List<Long> extraUsers = new ArrayList<>();
    private final List<Long> chatChannels = new ArrayList<>();
    private final List<Long> permissionGroups = new ArrayList<>();

    @BeforeEach
    void setUp() {
        tx = new TransactionTemplate(transactionManager);
        privateTeam = tx.execute(t -> {
            ScopeContentFixture f = ScopeContentFixture.create(em);
            ScopeContentFixture.setTeamVisibility(em, f.teamId, "MEMBERS_AND_ABOVE");
            return f;
        });
        publicTeam = tx.execute(t -> {
            ScopeContentFixture f = ScopeContentFixture.create(em);
            ScopeContentFixture.setTeamVisibility(em, f.teamId, "SUPPORTERS_AND_ABOVE");
            return f;
        });
        seed(privateTeam);
        seed(publicTeam);
        // member_count は是正前の値（在籍実勢と異なる 10）に置く。是正が再集計することを確かめる
        jdbc.update("UPDATE teams SET member_count = 10 WHERE id IN (?, ?)", privateTeam.teamId, publicTeam.teamId);
    }

    @AfterEach
    void tearDown() {
        List<ScopeContentFixture> fixtures = List.of(privateTeam, publicTeam);
        tx.executeWithoutResult(t -> {
            for (Long channel : chatChannels) {
                jdbc.update("DELETE FROM chat_channel_members WHERE channel_id = ?", channel);
                jdbc.update("DELETE FROM chat_channels WHERE id = ?", channel);
            }
            for (Long group : permissionGroups) {
                jdbc.update("DELETE FROM user_permission_groups WHERE group_id = ?", group);
                jdbc.update("DELETE FROM permission_groups WHERE id = ?", group);
            }
            for (ScopeContentFixture f : fixtures) {
                jdbc.update("DELETE FROM shared_file_links WHERE file_id IN (SELECT x.id FROM shared_files x "
                        + "JOIN shared_folders d ON d.id = x.folder_id WHERE d.team_id = ?)", f.teamId);
                jdbc.update("DELETE FROM shared_files WHERE folder_id IN (SELECT id FROM shared_folders "
                        + "WHERE team_id = ?)", f.teamId);
                jdbc.update("DELETE FROM shared_folders WHERE team_id = ?", f.teamId);
                jdbc.update("DELETE FROM signage_access_tokens WHERE screen_id IN (SELECT id FROM signage_screens "
                        + "WHERE scope_type = 'TEAM' AND scope_id = ?)", f.teamId);
                jdbc.update("DELETE FROM signage_screens WHERE scope_type = 'TEAM' AND scope_id = ?", f.teamId);
                jdbc.update("DELETE FROM invite_tokens WHERE team_id = ?", f.teamId);
                jdbc.update("DELETE FROM supporter_applications WHERE scope_type = 'TEAM' AND scope_id = ?", f.teamId);
                jdbc.update("DELETE FROM role_permission_cache_generations WHERE scope_type = 'TEAM' AND scope_id = ?",
                        f.teamId);
            }
            for (ScopeContentFixture f : fixtures) {
                jdbc.update("DELETE FROM member_positions WHERE membership_id IN (SELECT id FROM memberships "
                        + "WHERE scope_type = 'TEAM' AND scope_id = ?)", f.teamId);
            }
            for (Long userId : extraUsers) {
                jdbc.update("DELETE FROM memberships WHERE user_id = ?", userId);
                jdbc.update("DELETE FROM user_roles WHERE user_id = ?", userId);
            }
            for (ScopeContentFixture f : fixtures) {
                f.delete(em);
            }
            for (Long userId : extraUsers) {
                jdbc.update("DELETE FROM users WHERE id = ?", userId);
            }
        });
    }

    // ───────── AC-0159-65 ─────────

    @Test
    @DisplayName("AC-0159-65: 適用すると非公開チームだけが是正され、MEMBER/ADMIN・退出済み行・APPROVED 申請・失効済み/MEMBER トークン・公開チームは不変")
    void 非公開チームだけが是正される() {
        Map<String, Long> publicBefore = state(publicTeam.teamId);
        Map<String, Long> before = state(privateTeam.teamId);
        assertThat(before).as("前提: 是正前データが置かれている").containsEntry("activeSupporters", 3L)
                .containsEntry("guests", 2L).containsEntry("pendingApplications", 2L)
                .containsEntry("activeSupporterTokens", 1L);

        assertThat(runMigration()).as("更新があった").isPositive();

        Map<String, Long> after = state(privateTeam.teamId);
        assertThat(after.get("activeSupporters")).isZero();
        assertThat(after.get("guests")).isZero();
        assertThat(after.get("pendingApplications")).isZero();
        assertThat(after.get("activeSupporterTokens")).isZero();
        assertThat(after.get("leftSupporters")).as("退出済みの 1 行 + 今回外した 3 行（重複在籍を含む）").isEqualTo(4L);
        assertThat(after.get("activeMemberMemberships")).as("GUEST 由来の在籍 1 が終わる。ADMIN・DEPUTY_ADMIN・MEMBER は残る")
                .isEqualTo(3L);
        assertThat(after.get("formalRoles")).as("ADMIN・DEPUTY_ADMIN のロールは不変").isEqualTo(before.get("formalRoles"));
        assertThat(after.get("approvedApplications")).isEqualTo(before.get("approvedApplications"));
        assertThat(after.get("rejectedApplications")).as("PENDING 2 件が REJECTED").isEqualTo(2L);
        assertThat(after.get("revokedSupporterTokens")).as("失効済み 1 + 今回 1").isEqualTo(2L);
        assertThat(after.get("activeMemberTokens")).as("MEMBER トークンは触らない").isEqualTo(before.get("activeMemberTokens"));
        assertThat(after.get("activeLinks")).as("共有リンク 2 が無効").isZero();
        assertThat(after.get("activeSignageTokens")).as("期限あり・期限なしの両方が無効").isZero();
        assertThat(after.get("chatMembers")).as("外した 2 人の参加行が消え MEMBER の 1 行が残る").isEqualTo(1L);
        assertThat(after.get("permissionAssignments")).as("外した 2 人の割当が消え MEMBER の 1 行が残る").isEqualTo(1L);
        assertThat(before.get("activePositions")).as("前提: 現役役職 3").isEqualTo(3L);
        assertThat(after.get("activePositions")).as("サポーター・GUEST 由来の在籍の役職は離任し、ADMIN の役職は残る").isEqualTo(1L);
        assertThat(after.get("endedPositions")).isEqualTo(2L);
        assertThat(before.get("memberCount")).isEqualTo(10L);
        assertThat(after.get("memberCount")).as("在籍実勢（ADMIN・DEPUTY_ADMIN・MEMBER）で再集計").isEqualTo(3L);
        assertThat(after.get("badEndedMemberships")).as("終えた在籍は REMOVED・REVOKED で left_at >= joined_at").isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM role_permission_cache_generations "
                + "WHERE scope_type = 'TEAM' AND scope_id = ?", Long.class, privateTeam.teamId))
                .as("認可キャッシュ世代が進む").isEqualTo(1L);

        assertThat(state(publicTeam.teamId)).as("公開チームの全行は不変").isEqualTo(publicBefore);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM role_permission_cache_generations "
                + "WHERE scope_type = 'TEAM' AND scope_id = ?", Long.class, publicTeam.teamId)).isZero();
    }

    // ───────── AC-0159-66 ─────────

    @Test
    @DisplayName("AC-0159-66: 同じ SQL を 2 回目に流しても更新 0 件で、状態は変わらない（冪等）")
    void 二回目は更新ゼロ() {
        assertThat(runMigration()).isPositive();
        Map<String, Long> afterFirst = state(privateTeam.teamId);
        Map<String, Long> publicAfterFirst = state(publicTeam.teamId);

        assertThat(runMigration()).as("2 回目の更新件数").isZero();

        assertThat(state(privateTeam.teamId)).isEqualTo(afterFirst);
        assertThat(state(publicTeam.teamId)).isEqualTo(publicAfterFirst);
        assertThat(jdbc.queryForObject("SELECT generation FROM role_permission_cache_generations "
                + "WHERE scope_type = 'TEAM' AND scope_id = ?", Long.class, privateTeam.teamId))
                .as("認可キャッシュ世代も 2 回目は進まない").isEqualTo(1L);
    }

    // ───────── AC-0159-67 ─────────

    @Test
    @DisplayName("AC-0159-67: 前後の件数（6 種。サイネージのトークン 期限あり 1・期限なし 1 を含む）が期待値と一致")
    void 前後の件数が期待値と一致する() {
        Map<String, Long> before = state(privateTeam.teamId);
        runMigration();
        Map<String, Long> after = state(privateTeam.teamId);

        Map<String, Long> delta = new LinkedHashMap<>();
        delta.put("退出させたサポーター在籍", before.get("activeSupporters") - after.get("activeSupporters"));
        delta.put("除いた GUEST", before.get("guests") - after.get("guests"));
        delta.put("却下した申請", after.get("rejectedApplications") - before.get("rejectedApplications"));
        delta.put("失効させた SUPPORTER トークン", after.get("revokedSupporterTokens") - before.get("revokedSupporterTokens"));
        delta.put("無効にしたサイネージのトークン", before.get("activeSignageTokens") - after.get("activeSignageTokens"));
        delta.put("無効にした共有リンク", before.get("activeLinks") - after.get("activeLinks"));
        assertThat(delta.values()).as("%s", delta).containsExactly(3L, 2L, 2L, 1L, 2L, 2L);
        assertThat(before.get("memberCount") - after.get("memberCount")).as("member_count の減少（10 → 3）").isEqualTo(7L);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM signage_access_tokens t JOIN signage_screens s "
                + "ON s.id = t.screen_id WHERE s.scope_type = 'TEAM' AND s.scope_id = ? AND t.expired_at IS NULL "
                + "AND t.is_active = FALSE", Long.class, privateTeam.teamId)).as("期限なしも無効").isEqualTo(1L);
    }

    // ───────── AC-0159-68 ─────────

    @Test
    @DisplayName("AC-0159-68: 適用後、非公開チームの不変条件（在籍サポーター 0・GUEST 0・PENDING 0・有効な SUPPORTER トークン 0）が成り立つ")
    void 適用後は不変条件が成り立つ() {
        runMigration();

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM memberships WHERE scope_type = 'TEAM' AND scope_id = ? "
                + "AND role_kind = 'SUPPORTER' AND left_at IS NULL", Long.class, privateTeam.teamId)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM user_roles ur JOIN roles r ON r.id = ur.role_id "
                + "WHERE ur.team_id = ? AND r.name = 'GUEST'", Long.class, privateTeam.teamId)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM supporter_applications WHERE scope_type = 'TEAM' "
                + "AND scope_id = ? AND status = 'PENDING'", Long.class, privateTeam.teamId)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM invite_tokens t JOIN roles r ON r.id = t.role_id "
                + "WHERE t.team_id = ? AND r.name = 'SUPPORTER' AND t.revoked_at IS NULL", Long.class,
                privateTeam.teamId)).isZero();
    }

    // ───────── 実行・集計 ─────────

    /**
     * 実際の migration ファイルを 1 本の接続で文ごとに流し、データを変えた文（UPDATE / DELETE / 認可キャッシュ世代の INSERT）の
     * 更新件数の合計を返す（一時表の作成・投入は数えない）。
     */
    private int runMigration() {
        try {
            Resource[] found = new PathMatchingResourcePatternResolver().getResources(MIGRATION_PATTERN);
            assertThat(found).as("是正 migration は 1 本").hasSize(1);
            String script = new String(found[0].getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            List<String> statements = Arrays.stream(script.split("\\R"))
                    .filter(line -> !line.trim().startsWith("--"))
                    .reduce("", (a, b) -> a + b + "\n")
                    .transform(s -> Arrays.stream(s.split(";")).map(String::trim).filter(x -> !x.isEmpty()).toList());
            return jdbc.execute((ConnectionCallback<Integer>) con -> {
                int effect = 0;
                try (Statement st = con.createStatement()) {
                    for (String sql : statements) {
                        int n = st.executeUpdate(sql);
                        if (sql.startsWith("UPDATE") || sql.startsWith("DELETE")
                                || sql.startsWith("INSERT INTO role_permission_cache_generations")) {
                            effect += n;
                        }
                    }
                }
                return effect;
            });
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private Map<String, Long> state(Long teamId) {
        Map<String, Long> s = new LinkedHashMap<>();
        s.put("activeSupporters", count("SELECT COUNT(*) FROM memberships WHERE scope_type = 'TEAM' AND scope_id = ? "
                + "AND role_kind = 'SUPPORTER' AND left_at IS NULL", teamId));
        s.put("leftSupporters", count("SELECT COUNT(*) FROM memberships WHERE scope_type = 'TEAM' AND scope_id = ? "
                + "AND role_kind = 'SUPPORTER' AND left_at IS NOT NULL", teamId));
        s.put("activeMemberMemberships", count("SELECT COUNT(*) FROM memberships WHERE scope_type = 'TEAM' "
                + "AND scope_id = ? AND role_kind = 'MEMBER' AND left_at IS NULL", teamId));
        s.put("badEndedMemberships", count("SELECT COUNT(*) FROM memberships WHERE scope_type = 'TEAM' AND scope_id = ? "
                + "AND left_at IS NOT NULL AND leave_reason = 'REMOVED' AND (effort_share_disposition IS NULL "
                + "OR effort_share_disposition <> 'REVOKED' OR left_at < joined_at)", teamId));
        s.put("memberCount", count("SELECT member_count FROM teams WHERE id = ?", teamId));
        s.put("activePositions", count("SELECT COUNT(*) FROM member_positions p JOIN memberships m ON m.id = p.membership_id "
                + "WHERE m.scope_type = 'TEAM' AND m.scope_id = ? AND p.ended_at IS NULL", teamId));
        s.put("endedPositions", count("SELECT COUNT(*) FROM member_positions p JOIN memberships m ON m.id = p.membership_id "
                + "WHERE m.scope_type = 'TEAM' AND m.scope_id = ? AND p.ended_at IS NOT NULL AND p.ended_at >= p.started_at",
                teamId));
        s.put("guests", count("SELECT COUNT(*) FROM user_roles ur JOIN roles r ON r.id = ur.role_id "
                + "WHERE ur.team_id = ? AND r.name = 'GUEST'", teamId));
        s.put("formalRoles", count("SELECT COUNT(*) FROM user_roles ur JOIN roles r ON r.id = ur.role_id "
                + "WHERE ur.team_id = ? AND r.name <> 'GUEST'", teamId));
        s.put("pendingApplications", appCount(teamId, "PENDING"));
        s.put("approvedApplications", appCount(teamId, "APPROVED"));
        s.put("rejectedApplications", appCount(teamId, "REJECTED"));
        s.put("activeSupporterTokens", count("SELECT COUNT(*) FROM invite_tokens t JOIN roles r ON r.id = t.role_id "
                + "WHERE t.team_id = ? AND r.name = 'SUPPORTER' AND t.revoked_at IS NULL", teamId));
        s.put("revokedSupporterTokens", count("SELECT COUNT(*) FROM invite_tokens t JOIN roles r ON r.id = t.role_id "
                + "WHERE t.team_id = ? AND r.name = 'SUPPORTER' AND t.revoked_at IS NOT NULL", teamId));
        s.put("activeMemberTokens", count("SELECT COUNT(*) FROM invite_tokens t JOIN roles r ON r.id = t.role_id "
                + "WHERE t.team_id = ? AND r.name = 'MEMBER' AND t.revoked_at IS NULL", teamId));
        s.put("activeLinks", count("SELECT COUNT(*) FROM shared_file_links l JOIN shared_files f ON f.id = l.file_id "
                + "JOIN shared_folders d ON d.id = f.folder_id WHERE d.team_id = ? AND l.is_active = TRUE", teamId));
        s.put("activeSignageTokens", count("SELECT COUNT(*) FROM signage_access_tokens t JOIN signage_screens sc "
                + "ON sc.id = t.screen_id WHERE sc.scope_type = 'TEAM' AND sc.scope_id = ? AND t.is_active = TRUE", teamId));
        s.put("chatMembers", count("SELECT COUNT(*) FROM chat_channel_members m JOIN chat_channels c "
                + "ON c.id = m.channel_id WHERE c.team_id = ?", teamId));
        s.put("permissionAssignments", count("SELECT COUNT(*) FROM user_permission_groups u JOIN permission_groups g "
                + "ON g.id = u.group_id WHERE g.team_id = ?", teamId));
        return s;
    }

    private long appCount(Long teamId, String status) {
        return count("SELECT COUNT(*) FROM supporter_applications WHERE scope_type = 'TEAM' AND scope_id = ? "
                + "AND status = '" + status + "'", teamId);
    }

    private long count(String sql, Long teamId) {
        return jdbc.queryForObject(sql, Long.class, teamId);
    }

    // ───────── 是正前データ ─────────

    private void seed(ScopeContentFixture f) {
        Long admin = f.user(Actor.ADMIN);
        Long supporterA = f.user(Actor.SUPPORTER);
        Long guestRoleOnly = f.user(Actor.GUEST);
        Long member = f.user(Actor.MEMBER);
        Long[] supporterB = new Long[1];
        Long[] guestWithMembership = new Long[1];
        tx.executeWithoutResult(t -> {
            supporterB[0] = newUser();
            MembershipTestHelper.insertMembership(em, supporterB[0], ScopeType.TEAM, f.teamId, RoleKind.SUPPORTER);
            em.flush();
            // 同じ利用者に joined_at の違う有効なサポーター在籍がもう 1 行（重複在籍。一時表の主キー違反で止まらないことの固定）
            jdbc.update("INSERT INTO memberships (user_id, scope_type, scope_id, role_kind, joined_at, created_at, updated_at) "
                    + "SELECT user_id, scope_type, scope_id, role_kind, DATE_SUB(joined_at, INTERVAL 1 DAY), created_at, updated_at "
                    + "FROM memberships WHERE user_id = ? AND scope_type = 'TEAM' AND scope_id = ? AND left_at IS NULL",
                    supporterB[0], f.teamId);
            Long left = newUser();
            MembershipTestHelper.insertMembership(em, left, ScopeType.TEAM, f.teamId, RoleKind.SUPPORTER);
            em.flush();
            jdbc.update("UPDATE memberships SET left_at = joined_at, leave_reason = 'SELF' "
                    + "WHERE user_id = ? AND scope_type = 'TEAM' AND scope_id = ?", left, f.teamId);
            guestWithMembership[0] = newUser();
            MembershipTestHelper.insertMembership(em, guestWithMembership[0], ScopeType.TEAM, f.teamId, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, guestWithMembership[0], "GUEST", f.teamId, null);
            em.flush();
            // 現役役職: サポーター・GUEST 由来の在籍・正式メンバー（ADMIN。離任されない対照）
            for (Long holder : List.of(supporterA, guestWithMembership[0], admin)) {
                jdbc.update("INSERT INTO member_positions (membership_id, position_id, started_at, created_at) "
                        + "SELECT m.id, 1, m.joined_at, m.joined_at FROM memberships m WHERE m.scope_type = 'TEAM' "
                        + "AND m.scope_id = ? AND m.user_id = ? AND m.left_at IS NULL", f.teamId, holder);
            }
            for (SupporterApplicationStatus status : List.of(SupporterApplicationStatus.PENDING,
                    SupporterApplicationStatus.PENDING, SupporterApplicationStatus.APPROVED)) {
                applicationRepository.saveAndFlush(SupporterApplicationEntity.builder()
                        .scopeType("TEAM").scopeId(f.teamId).userId(newUser()).status(status).build());
            }
        });
        inviteToken(f, "SUPPORTER", false);
        inviteToken(f, "SUPPORTER", true);
        inviteToken(f, "MEMBER", false);
        sharedLink(f.teamId);
        sharedLink(f.teamId);
        Long screen = tx.execute(t -> screenRepository.saveAndFlush(SignageScreenEntity.builder()
                .scopeType("TEAM").scopeId(f.teamId).name("是正試練画面").createdBy(1L).build()).getId());
        signageToken(screen, LocalDateTime.now().plusDays(7));
        signageToken(screen, null);

        Long channel = tx.execute(t -> chatChannelRepository.saveAndFlush(ChatChannelEntity.builder()
                .channelType(ChannelType.TEAM_PRIVATE).teamId(f.teamId).name("是正試練の招待制チャンネル")
                .isPrivate(true).createdBy(admin).build()).getId());
        chatChannels.add(channel);
        for (Long userId : List.of(supporterA, guestWithMembership[0], member)) {
            tx.executeWithoutResult(t -> chatChannelMemberRepository.saveAndFlush(
                    ChatChannelMemberEntity.builder().channelId(channel).userId(userId).build()));
        }
        Long group = tx.execute(t -> permissionGroupRepository.saveAndFlush(PermissionGroupEntity.builder()
                .teamId(f.teamId).name("是正試練グループ").targetRole(PermissionGroupEntity.TargetRole.MEMBER)
                .createdBy(admin).build()).getId());
        permissionGroups.add(group);
        for (Long userId : List.of(supporterA, guestRoleOnly, member)) {
            tx.executeWithoutResult(t -> userPermissionGroupRepository.saveAndFlush(
                    UserPermissionGroupEntity.builder().userId(userId).groupId(group).assignedBy(admin).build()));
        }
    }

    private Long newUser() {
        Long id = 9_597_000_000L + ThreadLocalRandom.current().nextLong(0, 900_000_000L);
        MembershipTestHelper.insertActiveUser(em, id);
        extraUsers.add(id);
        return id;
    }

    private void inviteToken(ScopeContentFixture f, String roleName, boolean revoked) {
        Long roleId = roleRepository.findByName(roleName).orElseThrow().getId();
        Long id = tx.execute(t -> inviteTokenRepository.saveAndFlush(InviteTokenEntity.builder()
                .tokenHash(new SecretTokenVault().hash(UUID.randomUUID().toString()))
                .roleId(roleId).teamId(f.teamId).usedCount(0).createdBy(f.user(Actor.ADMIN)).build()).getId());
        if (revoked) {
            jdbc.update("UPDATE invite_tokens SET revoked_at = UTC_TIMESTAMP() WHERE id = ?", id);
        }
    }

    private void sharedLink(Long teamId) {
        tx.executeWithoutResult(t -> {
            SharedFolderEntity folder = folderRepository.save(SharedFolderEntity.builder()
                    .scopeType(FileScopeType.TEAM).teamId(teamId).name("是正試練フォルダ").createdBy(1L).build());
            SharedFileEntity file = fileRepository.save(SharedFileEntity.builder()
                    .folderId(folder.getId()).name("試練.pdf").fileKey("team/" + teamId + "/" + UUID.randomUUID())
                    .fileSize(1024L).contentType("application/pdf").createdBy(1L).build());
            linkRepository.saveAndFlush(SharedFileLinkEntity.builder()
                    .fileId(file.getId()).tokenHash(new SecretTokenVault().hash(UUID.randomUUID().toString()))
                    .createdBy(1L).build());
        });
    }

    private void signageToken(Long screenId, LocalDateTime expiredAt) {
        tx.executeWithoutResult(t -> signageTokenRepository.saveAndFlush(SignageAccessTokenEntity.builder()
                .screenId(screenId).tokenHash(new SecretTokenVault().hash(UUID.randomUUID().toString()))
                .name("試練トークン").expiredAt(expiredAt).createdBy(1L).build()));
    }
}
