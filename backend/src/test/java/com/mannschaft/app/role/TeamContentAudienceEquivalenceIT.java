package com.mannschaft.app.role;

import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.membership.fanout.TeamFanoutRecipientSource;
import com.mannschaft.app.notification.fanout.FanoutPageRequest;
import com.mannschaft.app.notification.fanout.FanoutRecipient;
import com.mannschaft.app.role.repository.UserRoleRepository;
import com.mannschaft.app.role.service.RoleService;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.scopecontent.ScopeContentFixture;
import com.mannschaft.app.support.test.scopecontent.ScopeContentFixture.Actor;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261124-0159 PR-N: 一斉配信の宛先作成の親チーム上限（F00 §20.5.4・AC-0159-38）。
 *
 * <p>{@link UserRoleRepository#findUserIdsByScope}（宛先の SQL。非公開チームでは正式メンバー以上に絞る）が共通の門の宛先判定
 * {@link ScopeContentAccessGate#filterAccessibleUserIdsInTeam}（区分 (b)）と一致すること（二つ目の判定器にしない）、
 * {@link RoleService#restrictToTeamContentAudience}・{@link TeamFanoutRecipientSource} が非公開チームでサポーター・ゲスト・
 * 在籍の無いロールだけの元管理者を宛先に入れないこと、公開チームでは従来どおりであることを実 MySQL で確かめる。
 * 在籍サポーター・GUEST は是正前データを模したフィクスチャ（不変条件に頼らない）。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261124-0159 PR-N: 一斉配信の宛先の親チーム上限（AC-0159-38）")
class TeamContentAudienceEquivalenceIT extends AbstractMySqlIntegrationTest {

    @Autowired private UserRoleRepository userRoleRepository;
    @Autowired private ScopeContentAccessGate gate;
    @Autowired private RoleService roleService;
    @Autowired private TeamFanoutRecipientSource teamFanoutRecipientSource;
    @Autowired private PlatformTransactionManager transactionManager;
    @PersistenceContext private EntityManager em;

    private TransactionTemplate tx;
    private ScopeContentFixture fixture;
    /** 在籍の無い ADMIN ロールだけの元管理者。 */
    private Long roleOnlyAdmin;
    /** サポーター在籍＋明示の ADMIN ロール（門では正式メンバー以上に数える）。 */
    private Long supporterWithAdminRole;
    /** 明示の GUEST ロール＋MEMBER 種別の在籍（GUEST の付与で在籍ができた人。門は正式メンバー扱いだが宛先からは外す）。 */
    private Long guestWithMembership;

    @BeforeEach
    void setUp() {
        tx = new TransactionTemplate(transactionManager);
        fixture = tx.execute(t -> ScopeContentFixture.create(em));
        roleOnlyAdmin = fixture.user(Actor.OUTSIDER) + 100;
        supporterWithAdminRole = fixture.user(Actor.OUTSIDER) + 101;
        guestWithMembership = fixture.user(Actor.OUTSIDER) + 102;
        tx.executeWithoutResult(t -> {
            MembershipTestHelper.insertActiveUser(em, guestWithMembership);
            MembershipTestHelper.insertMembership(em, guestWithMembership, ScopeType.TEAM, fixture.teamId, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, guestWithMembership, "GUEST", fixture.teamId, null);
            MembershipTestHelper.insertActiveUser(em, roleOnlyAdmin);
            MembershipTestHelper.insertUserRole(em, roleOnlyAdmin, "ADMIN", fixture.teamId, null);
            MembershipTestHelper.insertActiveUser(em, supporterWithAdminRole);
            MembershipTestHelper.insertMembership(em, supporterWithAdminRole, ScopeType.TEAM, fixture.teamId,
                    RoleKind.SUPPORTER);
            MembershipTestHelper.insertUserRole(em, supporterWithAdminRole, "ADMIN", fixture.teamId, null);
        });
    }

    @AfterEach
    void tearDown() {
        tx.executeWithoutResult(t -> {
            List<Long> extra = List.of(roleOnlyAdmin, supporterWithAdminRole, guestWithMembership);
            em.createNativeQuery("DELETE FROM memberships WHERE user_id IN (:ids)").setParameter("ids", extra).executeUpdate();
            em.createNativeQuery("DELETE FROM user_roles WHERE user_id IN (:ids)").setParameter("ids", extra).executeUpdate();
            em.createNativeQuery("DELETE FROM users WHERE id IN (:ids)").setParameter("ids", extra).executeUpdate();
            fixture.delete(em);
        });
    }

    @Test
    @DisplayName("V-0159-38-1: 非公開チームの宛先 SQL は、門の宛先判定（区分 (b)）と一致する（サポーター・ゲスト・在籍の無いロールを入れない）")
    void 非公開チームの宛先は門の宛先判定と一致する() {
        List<Long> candidates = new ArrayList<>(fixture.users.values());
        candidates.add(roleOnlyAdmin);
        candidates.add(supporterWithAdminRole);
        candidates.add(guestWithMembership);
        Set<Long> audience = new HashSet<>(userRoleRepository.findUserIdsByScope("TEAM", fixture.teamId));

        Set<Long> gateAudience = new HashSet<>(gate.filterAccessibleUserIdsInTeam(fixture.teamId, candidates));
        assertThat(gateAudience).as("前提: 門は GUEST の付与でできた MEMBER 種別の在籍を正式メンバーに数える")
                .contains(guestWithMembership);
        gateAudience.remove(guestWithMembership);
        assertThat(audience).as("門の宛先判定から明示の GUEST だけを外したものと一致").isEqualTo(gateAudience);
        assertThat(audience).as("在籍行付きの GUEST は宛先に入らない（回帰）").doesNotContain(guestWithMembership);
        assertThat(audience).contains(fixture.user(Actor.ADMIN), fixture.user(Actor.DEPUTY_ADMIN),
                        fixture.user(Actor.MEMBER), supporterWithAdminRole)
                .doesNotContain(fixture.user(Actor.SUPPORTER), fixture.user(Actor.GUEST), roleOnlyAdmin,
                        fixture.user(Actor.OUTSIDER), fixture.user(Actor.PARENT_ORG_ADMIN));
        assertThat(userRoleRepository.countUserIdsByScope("TEAM", fixture.teamId)).as("COUNT 版も同じ条件")
                .isEqualTo(audience.size());
    }

    @Test
    @DisplayName("V-0159-38-2: 公開チームでは宛先 SQL は従来どおり（サポーター・ゲスト・ロールだけの利用者も母集団に入る）")
    void 公開チームでは従来の母集団と同一() {
        tx.executeWithoutResult(t -> ScopeContentFixture.setTeamVisibility(em, fixture.teamId, "SUPPORTERS_AND_ABOVE"));
        Set<Long> audience = new HashSet<>(userRoleRepository.findUserIdsByScope("TEAM", fixture.teamId));
        assertThat(audience).contains(fixture.user(Actor.ADMIN), fixture.user(Actor.DEPUTY_ADMIN),
                fixture.user(Actor.MEMBER), fixture.user(Actor.SUPPORTER), fixture.user(Actor.GUEST), roleOnlyAdmin,
                supporterWithAdminRole);
        assertThat(userRoleRepository.countUserIdsByScope("TEAM", fixture.teamId)).isEqualTo(audience.size());
        assertThat(userRoleRepository.findUserIdsByScope("ORGANIZATION", fixture.parentOrgId))
                .as("組織スコープは従来どおり").contains(fixture.user(Actor.PARENT_ORG_ADMIN));
    }

    @Test
    @DisplayName("V-0159-38-3: 複数の配信対象（メンバー・サポーター・フォロワー）の和を、非公開チームでは正式メンバー以上だけに絞る。公開チームでは候補のまま")
    void 配信対象の和を非公開チームで絞る() {
        List<Long> candidates = List.of(fixture.user(Actor.MEMBER), fixture.user(Actor.SUPPORTER),
                fixture.user(Actor.OUTSIDER), fixture.user(Actor.MEMBER));

        assertThat(roleService.restrictToTeamContentAudience("TEAM", fixture.teamId, candidates))
                .containsExactly(fixture.user(Actor.MEMBER));

        tx.executeWithoutResult(t -> ScopeContentFixture.setTeamVisibility(em, fixture.teamId, "SUPPORTERS_AND_ABOVE"));
        assertThat(roleService.restrictToTeamContentAudience("TEAM", fixture.teamId, candidates))
                .containsExactly(fixture.user(Actor.MEMBER), fixture.user(Actor.SUPPORTER), fixture.user(Actor.OUTSIDER));
        assertThat(roleService.restrictToTeamContentAudience("ORGANIZATION", fixture.parentOrgId, candidates))
                .containsExactly(fixture.user(Actor.MEMBER), fixture.user(Actor.SUPPORTER), fixture.user(Actor.OUTSIDER));
    }

    @Test
    @DisplayName("V-0159-38-5: チームの fan-out は非公開チームで門の宛先判定と同じ母集団（サポーター在籍＋明示の管理者は入れ、サポーター・在籍行付きの GUEST は入れない）。公開チームでは従来どおり在籍者全員")
    void チームのfanoutは非公開チームでサポーターを入れない() {
        Set<Long> capped = scan();
        assertThat(capped).contains(fixture.user(Actor.ADMIN), fixture.user(Actor.DEPUTY_ADMIN), fixture.user(Actor.MEMBER),
                        supporterWithAdminRole)
                .doesNotContain(fixture.user(Actor.SUPPORTER), fixture.user(Actor.GUEST), roleOnlyAdmin, guestWithMembership);
        assertThat(capped).as("fan-out の母集団は宛先 SQL（＝門の宛先判定から明示の GUEST を外したもの）と同一")
                .isEqualTo(new HashSet<>(userRoleRepository.findUserIdsByScope("TEAM", fixture.teamId)));

        tx.executeWithoutResult(t -> ScopeContentFixture.setTeamVisibility(em, fixture.teamId, "SUPPORTERS_AND_ABOVE"));
        assertThat(scan()).contains(fixture.user(Actor.SUPPORTER), fixture.user(Actor.MEMBER));
    }

    /** キーセットで全ページを走査する（2 件ずつ。ページ境界でも取りこぼさないこと）。 */
    private Set<Long> scan() {
        List<Long> all = new ArrayList<>();
        long cursor = 0L;
        while (true) {
            List<FanoutRecipient> page = teamFanoutRecipientSource.nextPage(new FanoutPageRequest(
                    String.valueOf(fixture.teamId), cursor, 2, false, 0, 1));
            if (page.isEmpty()) {
                return new HashSet<>(all);
            }
            page.forEach(r -> all.add(r.userId()));
            cursor = page.get(page.size() - 1).userId();
        }
    }
}
