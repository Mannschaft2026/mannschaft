package com.mannschaft.app.timeline.service;

import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.membership.entity.MembershipEntity;
import com.mannschaft.app.membership.repository.MembershipRepository;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.RoleSeedSupport;
import com.mannschaft.app.timeline.PostScopeType;
import com.mannschaft.app.timeline.PostStatus;
import com.mannschaft.app.timeline.PostedAsType;
import com.mannschaft.app.timeline.dto.CreatePostRequest;
import com.mannschaft.app.timeline.dto.PostResponse;
import com.mannschaft.app.timeline.entity.TimelinePostEntity;
import com.mannschaft.app.timeline.repository.TimelinePostRepository;
import com.mannschaft.app.timeline.repository.TimelineRanchTransportRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.parallel.Isolated;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * CMP-261216-0922 AC-4（改）: 牧場ネイティブ経路（{@link TimelineRanchNativeOperationFacade}、parentId==null）でも
 * TEAM・ORG の新規投稿の資格（MEMBER 可・SUPPORTER/GUEST 不可）が成り立つこと、返信は通常経路へフォールバックすることを固定する。
 *
 * <p>ネイティブ経路はアンビエントなトランザクションがあると使われない（{@code Optional.empty()}）ため、本 IT は
 * トランザクションを持たず、主体・所属をコミットしてから呼び、作った行を後始末する（{@link TimelineRanchNativeTransportIT} と同じ型）。</p>
 */
@DisplayName("timeline 牧場ネイティブ経路の新規投稿資格（CMP-261216-0922 AC-4）")
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@TestPropertySource(properties = "ranch.source.timeline.queue-capacity=0")
@Isolated
class TimelineRanchNativeCreateAuthzIT extends AbstractMySqlIntegrationTest {

    @Autowired private UserRepository users;
    @Autowired private MembershipRepository memberships;
    @Autowired private TimelinePostRepository posts;
    @Autowired private TimelineRanchTransportRepository transportRows;
    @Autowired private TimelineRanchNativeOperationFacade operations;
    @Autowired private JdbcTemplate jdbc;

    private Long member;
    private Long supporter;
    private Long outsider;
    private Long guest;
    private final Long team = 72_481L;
    private final Long organization = 82_481L;
    private final List<Long> ownUsers = new ArrayList<>();
    private final List<Long> ownMemberships = new ArrayList<>();
    private final List<Long> ownPosts = new ArrayList<>();

    @BeforeEach
    void fixture() {
        member = user("member");
        supporter = user("supporter");
        outsider = user("outsider");
        join(member, ScopeType.TEAM, team, RoleKind.MEMBER);
        join(member, ScopeType.ORGANIZATION, organization, RoleKind.MEMBER);
        join(supporter, ScopeType.TEAM, team, RoleKind.SUPPORTER);
        join(supporter, ScopeType.ORGANIZATION, organization, RoleKind.SUPPORTER);
        // GUEST は所属（memberships）を持たず、user_roles の GUEST だけを持つ（MembershipTestHelper#insertUserRole と同じ形）
        guest = user("guest");
        guestRole(guest, team, null);
        guestRole(guest, null, organization);
    }

    @AfterEach
    void cleanup() {
        for (Long user : ownUsers) {
            jdbc.update("DELETE FROM user_roles WHERE user_id = ?", user);
            transportRows.deleteForUser(user);
            jdbc.query("SELECT id FROM timeline_posts WHERE user_id = ?", (rs, i) -> rs.getLong(1), user)
                    .forEach(ownPosts::add);
        }
        for (int i = ownPosts.size() - 1; i >= 0; i--) {
            jdbc.update("DELETE FROM timeline_post_attachments WHERE timeline_post_id = ?", ownPosts.get(i));
            jdbc.update("DELETE FROM timeline_posts WHERE id = ?", ownPosts.get(i));
        }
        ownMemberships.forEach(memberships::deleteById);
        ownUsers.forEach(users::deleteById);
    }

    private Long user(String label) {
        Long id = users.saveAndFlush(UserEntity.builder()
                .email(UUID.randomUUID() + "@timeline-0922-" + label + ".invalid")
                .lastName("検証").firstName(label).displayName("検証" + label).isSearchable(false)
                .locale("ja").timezone("UTC").status(UserEntity.UserStatus.ACTIVE).build()).getId();
        ownUsers.add(id);
        return id;
    }

    private void join(Long userId, ScopeType scopeType, Long scopeId, RoleKind kind) {
        ownMemberships.add(memberships.saveAndFlush(MembershipEntity.builder()
                .userId(userId).scopeType(scopeType).scopeId(scopeId).roleKind(kind)
                .joinedAt(LocalDateTime.now()).build()).getId());
    }

    private void guestRole(Long userId, Long teamId, Long organizationId) {
        RoleSeedSupport.ensureCanonical(jdbc, "GUEST");
        Long roleId = jdbc.queryForObject("SELECT id FROM roles WHERE name = 'GUEST'", Long.class);
        jdbc.update("INSERT INTO user_roles (user_id, role_id, team_id, organization_id, created_at, updated_at) "
                + "VALUES (?, ?, ?, ?, NOW(), NOW())", userId, roleId, teamId, organizationId);
    }

    private CreatePostRequest topLevel(String scopeType, Long scopeId) {
        return new CreatePostRequest("牧場経路の新規投稿", scopeType, scopeId, "USER", null, null, null, null, null, null);
    }

    private int postsBy(Long userId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM timeline_posts WHERE user_id = ?", Integer.class, userId);
    }

    @Test
    @DisplayName("AC-4/AC-1 MANAGE_POSTS を持たない MEMBER は TEAM・ORG とも牧場ネイティブ経路で投稿できる")
    void member_postsThroughNativePath() {
        for (var target : List.of(new Object[] {"TEAM", team}, new Object[] {"ORGANIZATION", organization})) {
            Optional<PostResponse> created = operations.create(
                    topLevel((String) target[0], (Long) target[1]), (Long) target[1], member, false);
            assertThat(created).as("ネイティブ経路で保存された（フォールバックではない）").isPresent();
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM timeline_posts WHERE id = ? AND is_ranch_origin_known = TRUE",
                    Integer.class, created.orElseThrow().getId())).isEqualTo(1);
        }
    }

    @Test
    @DisplayName("AC-4/AC-2 SUPPORTER・GUEST・非所属は TEAM・ORG とも牧場ネイティブ経路で 403 COMMON_002・投稿行が増えない")
    void supporter_guest_outsider_deniedOnNativePath() {
        for (Long actor : List.of(supporter, guest, outsider)) {
            for (var target : List.of(new Object[] {"TEAM", team}, new Object[] {"ORGANIZATION", organization})) {
                Throwable thrown = catchThrowable(() -> operations.create(
                        topLevel((String) target[0], (Long) target[1]), (Long) target[1], actor, false));
                assertThat(thrown).isInstanceOf(BusinessException.class);
                assertThat(((BusinessException) thrown).getErrorCode()).isEqualTo(CommonErrorCode.COMMON_002);
                assertThat(postsBy(actor)).isZero();
            }
        }
    }

    @Test
    @DisplayName("AC-4 返信は牧場ネイティブ経路の対象外で、通常経路へフォールバックする（Optional.empty）")
    void reply_fallsBackToRegularPath() {
        TimelinePostEntity parent = posts.saveAndFlush(TimelinePostEntity.builder()
                .scopeType(PostScopeType.TEAM).scopeId(team).userId(member).postedAsType(PostedAsType.USER)
                .content("親投稿").status(PostStatus.PUBLISHED).build());
        ownPosts.add(parent.getId());
        CreatePostRequest reply = new CreatePostRequest("返信", null, (Long) null, "USER", null, parent.getId(),
                null, null, null, null);
        assertThat(operations.create(reply, null, supporter, false)).isEmpty();
        assertThat(postsBy(supporter)).as("フォールバックは呼び出し元（Controller）の通常経路が担う").isZero();
    }
}
