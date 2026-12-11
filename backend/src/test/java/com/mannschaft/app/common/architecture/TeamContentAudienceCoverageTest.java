package com.mannschaft.app.common.architecture;

import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.JavaMethodCall;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261124-0159 PR-N: 一斉配信の宛先作成の番人（F00 §20.5.4・§20.6 {@code TeamContentAudienceCoverageTest}・AC-0159-38）。
 *
 * <p>非公開チームの絞り込みを含まない「生の宛先の母集団」（{@link #RAW_SOURCES}）を呼ぶ本番メソッドは、
 * <b>同じメソッドの中で</b>非公開チーム用の絞り込み（{@link #RESTRICTIONS}）も呼ぶこと。どちらも呼ばないメソッドは、
 * 理由付きの許可リスト（テキスト {@code team_content_audience/allowlist.tsv}。{@code クラス#メソッド<TAB>理由}）に
 * 載っているものだけを認める。宛先をチームの中身の通知・fan-out へ渡す新しい経路が、絞り込みを経ずに増えると赤になる。
 * 絞り込み済みの母集団（{@code UserRoleRepository#findTeamContentAudienceUserIdsByScope}・
 * {@code MembershipRepository#findMemberAndAboveTeamUserIdsByKeysetExcluding}）はそのまま使ってよい。</p>
 *
 * <p>許可リストの行がコードに無くなったら（呼び出しが消えた・絞り込みを足した）、その行も赤（余剰の検出）。
 * 呼び出し元の単位は {@link ScopeContentAccessGateCoverageTest#keyOf}（ラムダは外側のメソッドに寄せる）。</p>
 */
@Tag(ArchUnitTestTag.ARCHUNIT)
@DisplayName("CMP-261124-0159 PR-N: 一斉配信の宛先作成の番人（AC-0159-38）")
class TeamContentAudienceCoverageTest {

    static final Path ALLOWLIST = Paths.get("src", "test", "resources", "team_content_audience", "allowlist.tsv");

    /** 生の宛先の母集団（非公開チームの絞り込みを含まない）。所有クラス#メソッド名。 */
    static final Set<String> RAW_SOURCES = Set.of(
            "com.mannschaft.app.role.repository.UserRoleRepository#findUserIdsByScope",
            "com.mannschaft.app.role.repository.UserRoleRepository#findDistributionUserIdsForOrgTeamsAudienceKeyset",
            "com.mannschaft.app.role.service.RoleService#listScopeRoleHolderIds",
            "com.mannschaft.app.membership.repository.MembershipRepository#findActiveUserIdsByScopeKeyset",
            "com.mannschaft.app.membership.service.MembershipService#getActiveUserIdsInScopes",
            "com.mannschaft.app.common.AccessControlService#listActiveMemberIds");

    /** 非公開チーム用の絞り込み（同じメソッドで呼べば生の母集団を使ってよい）。 */
    static final Set<String> RESTRICTIONS = Set.of(
            "com.mannschaft.app.role.service.RoleService#restrictToTeamContentAudience",
            "com.mannschaft.app.common.ScopeContentAccessGate#filterAccessibleUserIdsInTeam",
            "com.mannschaft.app.common.ScopeContentAccessGate#findUserIdsBeyondTeamContentCap",
            "com.mannschaft.app.common.MembersOnlyTeamQuery#findMembersOnlyTeamIds");

    /** 呼び出し元メソッドごとの、呼んでいる生の母集団と絞り込みの有無。 */
    record Usage(Set<String> rawSources, boolean restricted) { }

    @Test
    @DisplayName("V-0159-38-6: 生の宛先の母集団を呼ぶメソッドは、同じメソッドで非公開チームの絞り込みを呼ぶか、理由付きの許可リストに載っている")
    void 生の母集団は絞り込みか許可リストを経る() {
        Map<String, Usage> usages = collect(ProductionClasses.get());
        assertThat(usages).as("走査が壊れて 0 件で緑になる偽 green の防止").isNotEmpty();
        assertThat(violations(usages, allowlist())).as("絞り込みを経ない宛先作成（許可リストに理由付きで載せるか絞り込む）")
                .isEmpty();
    }

    @Test
    @DisplayName("V-0159-38-7: 許可リストの各行はコードに実在する（絞り込みを足した・呼び出しが消えた行は消す）")
    void 許可リストに余剰が無い() {
        assertThat(stale(collect(ProductionClasses.get()), allowlist())).isEmpty();
    }

    static Map<String, Usage> collect(JavaClasses classes) {
        Map<String, Set<String>> raw = new TreeMap<>();
        Set<String> restricted = new TreeSet<>();
        for (JavaClass javaClass : classes) {
            for (JavaMethodCall call : javaClass.getMethodCallsFromSelf()) {
                String target = call.getTargetOwner().getName() + "#" + call.getName();
                String caller = ScopeContentAccessGateCoverageTest.keyOf(call.getOrigin());
                if (RAW_SOURCES.contains(target)) {
                    raw.computeIfAbsent(caller, k -> new TreeSet<>()).add(target);
                } else if (RESTRICTIONS.contains(target)) {
                    restricted.add(caller);
                }
            }
        }
        Map<String, Usage> result = new TreeMap<>();
        raw.forEach((caller, targets) -> result.put(caller, new Usage(targets, restricted.contains(caller))));
        return result;
    }

    static List<String> violations(Map<String, Usage> usages, Map<String, String> allowlist) {
        List<String> errors = new ArrayList<>();
        usages.forEach((caller, usage) -> {
            if (!usage.restricted() && !allowlist.containsKey(caller)) {
                errors.add(caller + " → " + usage.rawSources());
            }
        });
        return errors;
    }

    static List<String> stale(Map<String, Usage> usages, Map<String, String> allowlist) {
        List<String> errors = new ArrayList<>();
        allowlist.forEach((caller, reason) -> {
            Usage usage = usages.get(caller);
            if (usage == null) {
                errors.add("許可リストの行がコードに無い（生の母集団を呼んでいない）: " + caller);
            } else if (usage.restricted()) {
                errors.add("許可リストの行は絞り込み済み（行を消す）: " + caller);
            }
            if (reason.isBlank()) {
                errors.add("許可リストの理由が空: " + caller);
            }
        });
        return errors;
    }

    static Map<String, String> allowlist() {
        Map<String, String> map = new TreeMap<>();
        for (String line : ScopeContentAccessGateCoverageTest.readLines(ALLOWLIST)) {
            if (line.isBlank() || line.startsWith("#")) {
                continue;
            }
            String[] cols = line.split("\t", -1);
            map.put(cols[0].strip(), cols.length > 1 ? cols[1].strip() : "");
        }
        return map;
    }

    @Nested
    @DisplayName("自己検査")
    class SelfCheck {

        private final Map<String, Usage> usages = Map.of(
                "com.mannschaft.app.x.XService#notify", new Usage(Set.of("RAW"), false),
                "com.mannschaft.app.y.YService#notify", new Usage(Set.of("RAW"), true));

        @Test
        @DisplayName("V-0159-38-8: 絞り込みを経ない呼び出しは赤、許可リストに載せると緑、許可リストの余剰・絞り込み済みの行・空の理由も赤")
        void 番人の自己検査() {
            assertThat(violations(usages, Map.of())).containsExactly("com.mannschaft.app.x.XService#notify → [RAW]");
            assertThat(violations(usages, Map.of("com.mannschaft.app.x.XService#notify", "理由"))).isEmpty();
            assertThat(stale(usages, Map.of("com.mannschaft.app.z.ZService#gone", "理由"))).hasSize(1);
            assertThat(stale(usages, Map.of("com.mannschaft.app.y.YService#notify", "理由"))).hasSize(1);
            assertThat(stale(usages, Map.of("com.mannschaft.app.x.XService#notify", ""))).hasSize(1);
        }
    }
}
