package com.mannschaft.app.payment.spi;

import com.mannschaft.app.common.visibility.ScopeKey;
import com.mannschaft.app.common.visibility.UserScopeRoleSnapshot;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 戦役 CMP-261201-2347 陣 A3-2（検分【高】・マスター裁可 2026-12-06）: 閉鎖中の CUSTOM（有料会員限定）を
 * 無料扱いで見せてよいのは所有スコープの所属者（MEMBER 以上）だけ。
 */
@DisplayName("閉鎖中の有料会員限定コンテンツを無料で見せる範囲（陣 A3-2）")
class ClosedPaywallAudienceTest {

    private static final ScopeKey TEAM_1 = new ScopeKey("TEAM", 1L);
    private static final ScopeKey ORG_9 = new ScopeKey("ORGANIZATION", 9L);

    private static final Long VIEWER = 100L;
    private static final Long AUTHOR = 200L;

    /** 作成者でない閲覧者として判定する。 */
    private static boolean free(UserScopeRoleSnapshot snapshot, String scopeType, Long scopeId) {
        return ClosedPaywallAudience.canViewFree(snapshot, VIEWER, AUTHOR, scopeType, scopeId);
    }

    @Test
    @DisplayName("作成者本人は個人コンテンツでも、ロールが無くても可。未認証は不可")
    void 作成者本人は常に可() {
        assertThat(ClosedPaywallAudience.canViewFree(roles(Map.of()), AUTHOR, AUTHOR, null, null)).isTrue();
        assertThat(ClosedPaywallAudience.canViewFree(null, AUTHOR, AUTHOR, "TEAM", 1L)).isTrue();
        assertThat(ClosedPaywallAudience.canViewFree(roles(Map.of()), null, AUTHOR, null, null)).isFalse();
    }

    private static UserScopeRoleSnapshot roles(Map<ScopeKey, String> roleByScope) {
        return new UserScopeRoleSnapshot(false, roleByScope, Map.of(), Set.of(), Set.of());
    }

    @Test
    @DisplayName("所有チームの MEMBER 以上は可、SUPPORTER・非所属・他チームの MEMBER は不可")
    void チームの所属者だけ() {
        assertThat(free(roles(Map.of(TEAM_1, "MEMBER")), "TEAM", 1L)).isTrue();
        assertThat(free(roles(Map.of(TEAM_1, "ADMIN")), "TEAM", 1L)).isTrue();
        assertThat(free(roles(Map.of(TEAM_1, "SUPPORTER")), "TEAM", 1L)).isFalse();
        assertThat(free(roles(Map.of()), "TEAM", 1L)).isFalse();
        assertThat(free(
                roles(Map.of(new ScopeKey("TEAM", 2L), "MEMBER")), "TEAM", 1L)).isFalse();
    }

    @Test
    @DisplayName("組織コンテンツは組織の MEMBER 以上と、配下チームの MEMBER 以上が可")
    void 組織は配下のメンバーも可() {
        assertThat(free(roles(Map.of(ORG_9, "MEMBER")), "ORGANIZATION", 9L)).isTrue();
        UserScopeRoleSnapshot descendant = new UserScopeRoleSnapshot(false, Map.of(), Map.of(), Set.of(), Set.of(),
                Set.of(9L), Map.of(), Map.of(9L, "MEMBER"));
        assertThat(free(descendant, "ORGANIZATION", 9L)).isTrue();
        UserScopeRoleSnapshot descendantSupporter = new UserScopeRoleSnapshot(false, Map.of(), Map.of(), Set.of(),
                Set.of(), Set.of(9L), Map.of(), Map.of(9L, "SUPPORTER"));
        assertThat(free(descendantSupporter, "ORGANIZATION", 9L)).isFalse();
    }

    @Test
    @DisplayName("個人コンテンツ・スナップショットなしは不可")
    void 判定できないものは不可() {
        assertThat(free(roles(Map.of(TEAM_1, "MEMBER")), null, null)).isFalse();
        assertThat(free(null, "TEAM", 1L)).isFalse();
    }

    @Test
    @DisplayName("戦役 Z-A PR4・§3.6: SYSTEM_ADMIN に特権は無い。非所属なら非所属者と同じく不可、所属していれば所属者として可")
    void システム管理者は所属の実態だけで判定する() {
        UserScopeRoleSnapshot sysAdminOutsider = new UserScopeRoleSnapshot(true, Map.of(), Map.of(), Set.of(), Set.of());
        assertThat(free(sysAdminOutsider, "TEAM", 1L)).isFalse();
        assertThat(free(sysAdminOutsider, "ORGANIZATION", 9L)).isFalse();
        assertThat(free(sysAdminOutsider, null, null)).isFalse();
        UserScopeRoleSnapshot sysAdminMember =
                new UserScopeRoleSnapshot(true, Map.of(TEAM_1, "MEMBER"), Map.of(), Set.of(), Set.of());
        assertThat(free(sysAdminMember, "TEAM", 1L)).isTrue();
    }
}
