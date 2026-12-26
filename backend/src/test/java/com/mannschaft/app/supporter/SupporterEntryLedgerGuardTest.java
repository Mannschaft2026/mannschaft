package com.mannschaft.app.supporter;

import com.mannschaft.app.common.architecture.ArchUnitTestTag;
import com.mannschaft.app.common.architecture.ProductionClasses;
import com.mannschaft.app.common.featuregate.RequireFeature;
import com.mannschaft.app.common.security.SelfScopedEndpoint;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.JavaMethod;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.Test;
import org.springframework.web.bind.annotation.GetMapping;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261010-1128 AC-1128-21・21b: 入口 API {@code GET /api/v1/{teams|organizations}/{slug}/supporter-entry} の宣言と台帳の番人。
 *
 * <ul>
 *   <li>両 Controller に {@code getSupporterEntry(String slug)} があり、{@code @GetMapping("/{slug}/supporter-entry")}・
 *       メソッド単位の閉鎖キー {@code @RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")} を持ち、{@code @SelfScopedEndpoint} を付けない
 *       （21b-5）。</li>
 *   <li>Controller で slug を解決しない（{@code resolveTeamId}・{@code resolveOrgId} を呼ばない。G3 の一覧を変えない。21b-3）。
 *       判定は {@code …AccessGate} に委ねる（シグナル (B)。21b-4）。</li>
 *   <li>経路台帳 {@code routes.tsv} にチームの入口 GET が「対象外」で載り、テスト名が実在する（21）。</li>
 * </ul>
 * <p>台帳そのものの番人（{@code EarlyReleaseClosureGuardTest}・{@code ApiGateDeclarationGuardTest}・
 * {@code ScopeContentRouteLedgerCoverageTest}）は、本試練で台帳側を先に更新してあり、実装でメソッドができると緑になる。</p>
 */
@DisplayName("CMP-261010-1128 入口 API の宣言と台帳（AC-1128-21・21b）")
@Tag(ArchUnitTestTag.ARCHUNIT)
class SupporterEntryLedgerGuardTest {

    private static final String TEAM = "com.mannschaft.app.team.controller.TeamController";
    private static final String ORG = "com.mannschaft.app.organization.controller.OrganizationController";

    private static JavaMethod entryMethod(String controller) {
        JavaClasses classes = ProductionClasses.get();
        JavaClass javaClass = classes.get(controller);
        List<JavaMethod> methods = javaClass.getMethods().stream()
                .filter(m -> m.getName().equals("getSupporterEntry")).toList();
        assertThat(methods).as("%s#getSupporterEntry がちょうど 1 つ", controller).hasSize(1);
        return methods.get(0);
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {TEAM, ORG})
    @DisplayName("AC-1128-21b: 入口 GET は @GetMapping(\"/{slug}/supporter-entry\")・@RequireFeature(FEATURE_EXTENDED_SCOPE_ENABLED) を持ち、@SelfScopedEndpoint を付けない")
    void 宣言(String controller) {
        JavaMethod method = entryMethod(controller);
        assertThat(method.isAnnotatedWith(GetMapping.class)).isTrue();
        GetMapping mapping = method.getAnnotationOfType(GetMapping.class);
        Set<String> paths = Set.copyOf(List.of(mapping.value().length > 0 ? mapping.value() : mapping.path()));
        assertThat(paths).containsExactly("/{slug}/supporter-entry");
        assertThat(method.isAnnotatedWith(RequireFeature.class)).as("メソッド単位の閉鎖キー").isTrue();
        assertThat(method.getAnnotationOfType(RequireFeature.class).value())
                .containsExactly("FEATURE_EXTENDED_SCOPE_ENABLED");
        assertThat(method.isAnnotatedWith(SelfScopedEndpoint.class)).as("@SelfScopedEndpoint を付けない").isFalse();
        assertThat(method.getRawParameterTypes().stream().map(JavaClass::getName).toList())
                .containsExactly(String.class.getName());
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {TEAM, ORG})
    @DisplayName("AC-1128-21b: 入口 GET は Controller で slug を解決せず（resolveTeamId・resolveOrgId を呼ばない）、…AccessGate に判定を委ねる")
    void 判定はAccessGate(String controller) {
        JavaMethod method = entryMethod(controller);
        Set<String> calls = method.getMethodCallsFromSelf().stream()
                .map(call -> call.getTargetOwner().getSimpleName() + "#" + call.getName())
                .collect(Collectors.toSet());
        assertThat(calls).as("slug の解決: %s", calls)
                .noneMatch(c -> c.endsWith("#resolveTeamId") || c.endsWith("#resolveOrgId"));
        assertThat(calls).as("AccessGate の呼び出し: %s", calls)
                .anyMatch(c -> c.substring(0, c.indexOf('#')).endsWith("AccessGate"));
    }

    @Test
    @DisplayName("AC-1128-21: 経路台帳にチームの入口 GET が「対象外」で載る（移行済み・テスト名が実在）")
    void 経路台帳() throws IOException {
        Path routes = Paths.get("src/test/resources/scope_content_gate/routes.tsv");
        List<String[]> rows = Files.readAllLines(routes, StandardCharsets.UTF_8).stream()
                .filter(l -> l.startsWith("R-")).map(l -> l.split("\t", -1)).toList();
        List<String[]> entry = rows.stream()
                .filter(r -> r[2].equals("GET /api/v1/teams/{slug}/supporter-entry")).toList();
        assertThat(entry).as("routes.tsv の入口 GET の行").hasSize(1);
        String[] row = entry.get(0);
        assertThat(row[3]).isEqualTo(TEAM + "#getSupporterEntry");
        assertThat(row[4]).isEqualTo("対象外");
        assertThat(row[7]).isEqualTo("移行済み");
        assertThat(row[6]).startsWith("SupporterEntryApiIT#");
        entryMethod(TEAM);
    }
}
