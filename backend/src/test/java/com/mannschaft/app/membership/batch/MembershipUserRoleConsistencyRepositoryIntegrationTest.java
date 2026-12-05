package com.mannschaft.app.membership.batch;

import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.membership.entity.MembershipEntity;
import com.mannschaft.app.membership.repository.MembershipRepository;
import com.mannschaft.app.role.entity.UserRoleEntity;
import com.mannschaft.app.role.repository.UserRoleRepository;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.PageRequest;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link MembershipRepository#countOnlyInMemberships()} /
 * {@link UserRoleRepository#countOnlyInUserRoles()} / {@link UserRoleRepository#sampleOnlyInUserRoles} 結合テスト。
 *
 * <p>{@link MembershipConsistencyChecker} が全件ロード＋アプリ側集合演算から SQL 側の
 * {@code NOT EXISTS} 相関サブクエリへ載せ替えたことに伴い、JOIN 条件（TEAM/ORGANIZATION の
 * scope_type 分岐・DISTINCT）が実 DB 上で意図通り差分を検出できることを検証する
 * （モックでは JPQL/native SQL の正しさを検証できないため）。</p>
 *
 * <p><b>データ分離</b>: 結合テストは JVM 内で 1 つの MySQL コンテナを共有し、先に走った別クラスが
 * commit した memberships / user_roles の行（例: ExtendedScopeClosureIT の MEMBER 所属 2 行）が残りうる。
 * 差分クエリは本番のバッチと同じくテーブル全体を数えるため、件数は「本テスト開始時点の基準値からの増分」で、
 * サンプルは「本テストが作った user_id の行」に絞って検証する（他クラスの行の有無に結果を左右させない）。
 * ID も他試験の自動採番・固定 ID と衝突しない高位の値を使う。</p>
 */
@Transactional
@DisplayName("membership/user_roles 整合性差分クエリ 結合テスト")
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class MembershipUserRoleConsistencyRepositoryIntegrationTest extends AbstractMySqlIntegrationTest {

    @Autowired
    private MembershipRepository membershipRepository;

    @Autowired
    private UserRoleRepository userRoleRepository;

    /** 他試験の自動採番・固定 ID と衝突しない高位の基準値。 */
    private static final long U = 927_120_000L;
    private static final long S = 927_130_000L;

    private long baseOnlyInMemberships;
    private long baseOnlyInUserRoles;

    @BeforeEach
    void captureBaseline() {
        baseOnlyInMemberships = membershipRepository.countOnlyInMemberships();
        baseOnlyInUserRoles = userRoleRepository.countOnlyInUserRoles();
    }

    private long onlyInMembershipsAdded() {
        return membershipRepository.countOnlyInMemberships() - baseOnlyInMemberships;
    }

    private long onlyInUserRolesAdded() {
        return userRoleRepository.countOnlyInUserRoles() - baseOnlyInUserRoles;
    }

    /** サンプルのうち本テストが作った user_id の行だけ（全件が 1 ページに収まる pageSize で取る）。 */
    private List<UserRoleRepository.OnlyInUserRolesRow> ownSamples(Long... userIds) {
        List<Long> own = List.of(userIds);
        int pageSize = (int) Math.max(1, userRoleRepository.countOnlyInUserRoles());
        return userRoleRepository.sampleOnlyInUserRoles(PageRequest.of(0, pageSize)).stream()
                .filter(r -> own.contains(r.getUserId()))
                .toList();
    }

    private MembershipEntity persistMembership(Long userId, ScopeType scopeType, Long scopeId, boolean active) {
        MembershipEntity.MembershipEntityBuilder<?, ?> builder = MembershipEntity.builder()
                .userId(userId)
                .scopeType(scopeType)
                .scopeId(scopeId)
                .joinedAt(LocalDateTime.now().minusDays(30));
        if (!active) {
            builder.leftAt(LocalDateTime.now().minusDays(1));
        }
        return membershipRepository.save(builder.build());
    }

    private UserRoleEntity persistUserRoleTeam(Long userId, Long teamId) {
        return userRoleRepository.save(UserRoleEntity.builder()
                .userId(userId)
                .roleId(1L)
                .teamId(teamId)
                .build());
    }

    private UserRoleEntity persistUserRoleOrg(Long userId, Long orgId) {
        return userRoleRepository.save(UserRoleEntity.builder()
                .userId(userId)
                .roleId(1L)
                .organizationId(orgId)
                .build());
    }

    @Test
    @DisplayName("完全一致: 両方0件")
    void 完全一致_両差分0件() {
        persistMembership(U + 1, ScopeType.TEAM, S + 1, true);
        persistUserRoleTeam(U + 1, S + 1);

        assertThat(onlyInMembershipsAdded()).isZero();
        assertThat(onlyInUserRolesAdded()).isZero();
    }

    @Test
    @DisplayName("memberships のみに存在する行は countOnlyInMemberships に計上される")
    void memberships側のみ_countOnlyInMembershipsに計上() {
        persistMembership(U + 2, ScopeType.ORGANIZATION, S + 2, true);
        // user_roles 側は何も無い

        assertThat(onlyInMembershipsAdded()).isEqualTo(1L);
        assertThat(onlyInUserRolesAdded()).isZero();
    }

    @Test
    @DisplayName("user_roles のみに存在する行は countOnlyInUserRoles に計上され、サンプルにも含まれる")
    void userRoles側のみ_countOnlyInUserRolesに計上() {
        persistUserRoleTeam(U + 3, S + 3);
        // memberships 側は何も無い

        assertThat(onlyInMembershipsAdded()).isZero();
        assertThat(onlyInUserRolesAdded()).isEqualTo(1L);

        List<UserRoleRepository.OnlyInUserRolesRow> samples = ownSamples(U + 3);
        assertThat(samples).hasSize(1);
        assertThat(samples.get(0).getUserId()).isEqualTo(U + 3);
        assertThat(samples.get(0).getScopeType()).isEqualTo("TEAM");
        assertThat(samples.get(0).getScopeId()).isEqualTo(S + 3);
    }

    @Test
    @DisplayName("left_at 設定済み（退会済み）の memberships 行はアクティブ扱いされず、user_roles 側のみ扱いになる")
    void 退会済みmembershipsは非アクティブ扱い() {
        persistMembership(U + 4, ScopeType.TEAM, S + 4, false); // 退会済み
        persistUserRoleTeam(U + 4, S + 4);

        assertThat(onlyInMembershipsAdded()).isZero();
        assertThat(onlyInUserRolesAdded()).isEqualTo(1L);
    }

    @Test
    @DisplayName("ORGANIZATION スコープの scope_type 分岐が正しく判定される（TEAM 行と混同しない）")
    void ORGANIZATIONスコープ判定() {
        // TEAM側で一致・ORGANIZATION側は user_roles のみ
        persistMembership(U + 5, ScopeType.TEAM, S + 5, true);
        persistUserRoleTeam(U + 5, S + 5);
        persistUserRoleOrg(U + 6, S + 6);

        assertThat(onlyInMembershipsAdded()).isZero();
        assertThat(onlyInUserRolesAdded()).isEqualTo(1L);

        List<UserRoleRepository.OnlyInUserRolesRow> samples = ownSamples(U + 5, U + 6);
        assertThat(samples).extracting(UserRoleRepository.OnlyInUserRolesRow::getScopeType)
                .containsExactly("ORGANIZATION");
    }

    @Test
    @DisplayName("サンプル取得は Pageable の pageSize で件数上限が掛かる")
    void サンプル取得は上限件数で打ち切られる() {
        for (long i = 0; i < 5; i++) {
            persistUserRoleTeam(U + 100 + i, S + 100 + i);
        }

        assertThat(onlyInUserRolesAdded()).isEqualTo(5L);
        List<UserRoleRepository.OnlyInUserRolesRow> samples =
                userRoleRepository.sampleOnlyInUserRoles(PageRequest.of(0, 3));
        assertThat(samples).hasSize(3);
    }
}
