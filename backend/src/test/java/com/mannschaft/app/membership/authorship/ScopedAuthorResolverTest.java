package com.mannschaft.app.membership.authorship;

import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.auth.service.UserProfileLookupService;
import com.mannschaft.app.common.storage.MediaUrlResolver;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.membership.repository.MembershipRepository;
import com.mannschaft.app.membership.repository.MembershipRepository.ActiveScopeUserPair;
import com.mannschaft.app.organization.service.OrganizationMembershipService;
import com.mannschaft.app.organization.service.OrganizationMembershipService.OrgDistributionScopes;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataAccessResourceFailureException;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 名無しさん第1弾（CMP-261222-2300）骨格: {@link ScopedAuthorResolver} の単体試験。
 *
 * <p>呼ぶ取得処理の本数（AC8）、失敗時に本名へ倒れないこと（AC16）、在籍判定の組み立てを固定する。
 * 実 DB での在籍パターンと SQL 本数は {@code ScopedAuthorResolverIT} が固定する。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("名無しさん第1弾 骨格: ScopedAuthorResolver（CMP-261222-2300）")
class ScopedAuthorResolverTest {

    @Mock private UserRepository userRepository;
    @Mock private MembershipRepository membershipRepository;
    @Mock private OrganizationMembershipService organizationMembershipService;
    @Mock private MediaUrlResolver mediaUrlResolver;
    private ScopedAuthorResolver resolver;

    @BeforeEach
    void setUp() {
        // ユーザーの素材は認証ドメインの窓口経由（実クラス。裏の UserRepository を Mock で差す）
        resolver = new ScopedAuthorResolver(new UserProfileLookupService(userRepository),
                membershipRepository, organizationMembershipService, mediaUrlResolver);
    }

    private static final AuthorScope TEAM_1 = AuthorScope.team(1L);
    private static final AuthorScope ORG_9 = AuthorScope.organization(9L);

    @Test
    @DisplayName("AC8: 空集合・null・著者 null だけなら何も引かない（0 本）")
    void 空集合は何も引かない() {
        assertThat(resolver.resolve(List.of(), NameStyle.DISPLAY_NAME).get(TEAM_1, 1L))
                .isEqualTo(AuthorView.ANONYMOUS);
        assertThat(resolver.resolve(null, NameStyle.DISPLAY_NAME).get(TEAM_1, 1L)).isEqualTo(AuthorView.ANONYMOUS);
        resolver.resolve(List.of(new AuthorRef(TEAM_1, null)), NameStyle.DISPLAY_NAME);
        resolver.resolveInScope(TEAM_1, List.of(), NameStyle.DISPLAY_NAME);
        resolver.resolveInScope(TEAM_1, Arrays.asList((Long) null), NameStyle.DISPLAY_NAME);
        verifyNoInteractions(userRepository, membershipRepository, organizationMembershipService, mediaUrlResolver);
    }

    @Test
    @DisplayName("AC8: TEAM だけなら users 1 回・memberships 1 回（配下スコープは引かない）")
    void TEAMだけは二回() {
        users(user(10L, "太郎"), user(11L, "花子"));
        when(organizationMembershipService.resolveOrgDistributionScopes(Set.of())).thenReturn(Map.of());
        when(membershipRepository.findActiveScopeUserPairs(eq(ScopeType.TEAM), anyCollection(), anyCollection()))
                .thenReturn(List.of(pair(ScopeType.TEAM, 1L, 10L)));

        AuthorDirectory dir = resolver.resolveInScope(TEAM_1, List.of(10L, 11L, 10L), NameStyle.DISPLAY_NAME);

        assertThat(dir.get(TEAM_1, 10L)).isEqualTo(AuthorView.named(10L, "太郎", null));
        assertThat(dir.get(TEAM_1, 11L)).isEqualTo(AuthorView.ANONYMOUS);
        verify(userRepository, times(1)).findAllById(anyCollection());
        verify(membershipRepository, times(1)).findActiveScopeUserPairs(any(), anyCollection(), anyCollection());
        verify(membershipRepository, never()).findActiveTeamAndOrganizationUserPairs(any(), any(), any());
    }

    @Test
    @DisplayName("AC8: TEAM と ORG が混ざっても memberships は 1 回（配下スコープ 1 回を足して計 3 回）")
    void 混在は三回() {
        users(user(10L, "太郎"), user(11L, "花子"));
        when(organizationMembershipService.resolveOrgDistributionScopes(Set.of(9L)))
                .thenReturn(Map.of(9L, new OrgDistributionScopes(Set.of(9L), Set.of(5L))));
        when(membershipRepository.findActiveTeamAndOrganizationUserPairs(
                eq(Set.of(1L, 5L)), eq(Set.of(9L)), anyCollection()))
                .thenReturn(List.of(pair(ScopeType.TEAM, 1L, 10L), pair(ScopeType.TEAM, 5L, 11L)));

        AuthorDirectory dir = resolver.resolve(List.of(new AuthorRef(TEAM_1, 10L), new AuthorRef(TEAM_1, 11L),
                new AuthorRef(ORG_9, 10L), new AuthorRef(ORG_9, 11L)), NameStyle.DISPLAY_NAME);

        assertThat(dir.get(TEAM_1, 10L).anonymous()).isFalse();
        assertThat(dir.get(TEAM_1, 11L)).as("チーム 1 には在籍していない").isEqualTo(AuthorView.ANONYMOUS);
        assertThat(dir.get(ORG_9, 10L)).as("組織にも配下チームにも在籍していない").isEqualTo(AuthorView.ANONYMOUS);
        assertThat(dir.get(ORG_9, 11L).displayName()).as("配下チーム 5 の在籍で本名").isEqualTo("花子");
        verify(userRepository, times(1)).findAllById(anyCollection());
        verify(organizationMembershipService, times(1)).resolveOrgDistributionScopes(anyCollection());
        verify(membershipRepository, times(1)).findActiveTeamAndOrganizationUserPairs(any(), any(), any());
        verify(membershipRepository, never()).findActiveScopeUserPairs(any(), any(), any());
    }

    @Test
    @DisplayName("ORG のみで配下チームが無ければ ORGANIZATION 1 種別で引く")
    void ORGのみ() {
        users(user(10L, "太郎"));
        when(organizationMembershipService.resolveOrgDistributionScopes(Set.of(9L)))
                .thenReturn(Map.of(9L, new OrgDistributionScopes(Set.of(9L, 90L), Set.of())));
        when(membershipRepository.findActiveScopeUserPairs(eq(ScopeType.ORGANIZATION), eq(Set.of(9L, 90L)),
                anyCollection())).thenReturn(List.of(pair(ScopeType.ORGANIZATION, 90L, 10L)));

        AuthorDirectory dir = resolver.resolveInScope(ORG_9, List.of(10L), NameStyle.DISPLAY_NAME);

        assertThat(dir.get(ORG_9, 10L).displayName()).as("子孫組織 90 の直属で本名").isEqualTo("太郎");
    }

    @Test
    @DisplayName("退会者（users が引けない）だけなら在籍の判定を撃たずに全員名無し")
    void 退会者だけは在籍を引かない() {
        when(userRepository.findAllById(anyCollection())).thenReturn(List.of());

        AuthorDirectory dir = resolver.resolveInScope(TEAM_1, List.of(10L), NameStyle.DISPLAY_NAME);

        assertThat(dir.get(TEAM_1, 10L)).isEqualTo(AuthorView.ANONYMOUS);
        verifyNoInteractions(membershipRepository, organizationMembershipService);
    }

    @Test
    @DisplayName("FULL_NAME は「姓 名」、アバターは署名付き URL へ解決する")
    void 実名とアバター() {
        UserEntity u = user(10L, "太郎");
        when(u.getLastName()).thenReturn("山田");
        when(u.getFirstName()).thenReturn("太郎");
        when(u.getAvatarUrl()).thenReturn("avatars/10.png");
        when(mediaUrlResolver.resolve("avatars/10.png")).thenReturn("https://signed/10.png");
        users(u);
        when(organizationMembershipService.resolveOrgDistributionScopes(Set.of())).thenReturn(Map.of());
        when(membershipRepository.findActiveScopeUserPairs(eq(ScopeType.TEAM), anyCollection(), anyCollection()))
                .thenReturn(List.of(pair(ScopeType.TEAM, 1L, 10L)));

        AuthorView view = resolver.resolveInScope(TEAM_1, List.of(10L), NameStyle.FULL_NAME).get(TEAM_1, 10L);

        assertThat(view).isEqualTo(new AuthorView(false, 10L, "山田 太郎", "https://signed/10.png"));
    }

    @Test
    @DisplayName("AC16: 在籍の判定で例外が起きたら握りつぶさず上へ投げる（本名へ倒さない）")
    void 判定の例外は投げる() {
        users(user(10L, "太郎"));
        when(organizationMembershipService.resolveOrgDistributionScopes(Set.of())).thenReturn(Map.of());
        when(membershipRepository.findActiveScopeUserPairs(any(), anyCollection(), anyCollection()))
                .thenThrow(new DataAccessResourceFailureException("DB 断"));

        assertThatThrownBy(() -> resolver.resolveInScope(TEAM_1, List.of(10L), NameStyle.DISPLAY_NAME))
                .isInstanceOf(DataAccessResourceFailureException.class);
        verifyNoInteractions(mediaUrlResolver);
    }

    @Test
    @DisplayName("AC16: 配下スコープの取得で例外が起きても上へ投げる")
    void 配下スコープの例外は投げる() {
        users(user(10L, "太郎"));
        when(organizationMembershipService.resolveOrgDistributionScopes(anyCollection()))
                .thenThrow(new DataAccessResourceFailureException("DB 断"));

        assertThatThrownBy(() -> resolver.resolveInScope(ORG_9, List.of(10L), NameStyle.DISPLAY_NAME))
                .isInstanceOf(DataAccessResourceFailureException.class);
    }

    @Test
    @DisplayName("名無しの AuthorView は識別子を持てない・AuthorScope の欠けは拒否する")
    void 値の不変条件() {
        assertThat(AuthorView.ANONYMOUS).isEqualTo(new AuthorView(true, null, null, null));
        assertThatThrownBy(() -> new AuthorView(true, 1L, null, null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AuthorView(true, null, "名前", null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AuthorScope(null, 1L)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AuthorScope(ScopeType.TEAM, null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AuthorRef(null, 1L)).isInstanceOf(IllegalArgumentException.class);
        assertThat(AuthorDirectory.empty().get(null)).isEqualTo(AuthorView.ANONYMOUS);
    }

    private void users(UserEntity... users) {
        when(userRepository.findAllById(anyCollection())).thenReturn(List.of(users));
    }

    private static UserEntity user(Long id, String displayName) {
        UserEntity u = mock(UserEntity.class);
        lenient().when(u.getId()).thenReturn(id);
        lenient().when(u.getDisplayName()).thenReturn(displayName);
        return u;
    }

    private static ActiveScopeUserPair pair(ScopeType type, Long scopeId, Long userId) {
        return new ActiveScopeUserPair() {
            @Override public ScopeType getScopeType() { return type; }
            @Override public Long getScopeId() { return scopeId; }
            @Override public Long getUserId() { return userId; }
        };
    }
}
