package com.mannschaft.app.supporter;

import com.mannschaft.app.common.MembersOnlyTeamEntryGuard;
import com.mannschaft.app.common.MembersOnlyTeamEntryGuard.SelfRegistrationDecision;
import com.mannschaft.app.support.test.scopecontent.SupporterScopeFixture.Scope;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261010-1128 AC-1128-06: 自己登録の関所 {@link MembersOnlyTeamEntryGuard#lockUsersThenAssertSelfRegistrationAllowed}
 * が、ロックして読んだスコープの状態から判定結果（列挙）を返し、自ら例外を投げないこと（実 MySQL）。
 * 外部応答への変換（{@code VISIBILITY_001} など）は {@code SupporterService#follow} の役目で、
 * {@code SupporterServiceTest.FollowDecisionConversionTest} が固定する。
 *
 * <p><b>コンパイル待ち</b>: {@code MembersOnlyTeamEntryGuard.SelfRegistrationDecision} と、戻り値を持つ関所は実装で作られる。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261010-1128 自己登録の関所の判定結果（AC-1128-06）")
class SupporterSelfRegistrationDecisionIT extends RestrictedSupporterItSupport {

    @Autowired private MembersOnlyTeamEntryGuard guard;

    private SelfRegistrationDecision decide(Scope scope, Long scopeId, Long userId) {
        return tx.execute(t -> guard.lockUsersThenAssertSelfRegistrationAllowed(scope.name(), scopeId, userId));
    }

    private void reset(Scope scope) {
        jdbc.update("UPDATE " + table(scope) + " SET visibility = 'PUBLIC', supporter_enabled = 1, deleted_at = NULL, "
                + "archived_at = NULL, lifecycle_status = 'ACTIVE' WHERE id = ?", fixture.scopeId(scope));
        jdbc.update(scope == Scope.TEAM ? "DELETE FROM team_blocks WHERE team_id = ?"
                : "DELETE FROM organization_blocks WHERE organization_id = ?", fixture.scopeId(scope));
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("AC-1128-06: 状態ごとの判定結果（不在・削除 NOT_FOUND、アーカイブ ARCHIVED、メンバー限定 MEMBERS_ONLY、ブロック、受け入れ OFF、許可）")
    void 判定結果(Scope scope) {
        String restricted = scope == Scope.TEAM ? "SUPPORTERS_AND_ABOVE" : "PRIVATE";
        Long scopeId = fixture.scopeId(scope);
        Long user = newUser();
        List<String> failures = new ArrayList<>();
        record Case(String name, Runnable setup, SelfRegistrationDecision expected) { }
        List<Case> cases = new ArrayList<>();
        cases.add(new Case("PUBLIC × ON", () -> { }, SelfRegistrationDecision.ALLOW_PUBLIC));
        cases.add(new Case("限定公開 × ON", () -> setColumn(scope, "visibility", restricted),
                SelfRegistrationDecision.ALLOW_RESTRICTED));
        cases.add(new Case("PUBLIC × OFF", () -> setColumn(scope, "supporter_enabled", false),
                SelfRegistrationDecision.DISABLED_PUBLIC));
        cases.add(new Case("限定公開 × OFF", () -> {
            setColumn(scope, "visibility", restricted);
            setColumn(scope, "supporter_enabled", false);
        }, SelfRegistrationDecision.DISABLED_RESTRICTED));
        cases.add(new Case("PUBLIC × ブロック", () -> insertBlock(scope, user), SelfRegistrationDecision.BLOCKED_PUBLIC));
        cases.add(new Case("限定公開 × ブロック", () -> {
            setColumn(scope, "visibility", restricted);
            insertBlock(scope, user);
        }, SelfRegistrationDecision.BLOCKED_RESTRICTED));
        cases.add(new Case("アーカイブ", () -> jdbc.update("UPDATE " + table(scope) + " SET archived_at = NOW() WHERE id = ?",
                scopeId), SelfRegistrationDecision.ARCHIVED));
        cases.add(new Case("削除", () -> jdbc.update("UPDATE " + table(scope) + " SET deleted_at = NOW() WHERE id = ?",
                scopeId), SelfRegistrationDecision.NOT_FOUND));
        if (scope == Scope.TEAM) {
            cases.add(new Case("メンバー限定 × ON", () -> setColumn(scope, "visibility", "MEMBERS_AND_ABOVE"),
                    SelfRegistrationDecision.MEMBERS_ONLY));
            cases.add(new Case("メンバー限定 × OFF", () -> {
                setColumn(scope, "visibility", "MEMBERS_AND_ABOVE");
                setColumn(scope, "supporter_enabled", false);
            }, SelfRegistrationDecision.MEMBERS_ONLY));
        }
        for (Case c : cases) {
            reset(scope);
            c.setup().run();
            try {
                SelfRegistrationDecision actual = decide(scope, scopeId, user);
                if (actual != c.expected()) {
                    failures.add(c.name() + ": 期待 " + c.expected() + " / 実際 " + actual);
                }
            } catch (RuntimeException e) {
                failures.add(c.name() + ": 例外を投げた " + e);
            }
        }
        reset(scope);
        assertThat(decide(scope, Long.MAX_VALUE, user)).as("不在").isEqualTo(SelfRegistrationDecision.NOT_FOUND);
        assertThat(failures).isEmpty();
    }
}
