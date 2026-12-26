package com.mannschaft.app.template;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.featuregate.ExtendedScopeView;
import com.mannschaft.app.template.entity.ScopeFeatureDisplayPolicyEntity;
import com.mannschaft.app.template.repository.ScopeFeatureDisplayPolicyRepository;
import com.mannschaft.app.template.service.ScopeFeatureDisplayPolicyService;
import com.mannschaft.app.template.service.ScopeFeatureDisplayPolicyWriter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.when;

/**
 * 陣 A4-7 T4・S6（AC-9）: 一般機能の表示の範囲外キーの表が実ルートの分類（scope-in／scope-out-routes）と一致すること、
 * 閉鎖中の Service の応答に範囲外キーが含まれないこと。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("一般機能の表示の範囲外キー（A4-7 T4 / S6）")
class FeatureDisplayExtendedScopeTest {
    @Mock private AccessControlService access;
    @Mock private ScopeFeatureDisplayPolicyRepository repository;
    @Mock private ScopeFeatureDisplayPolicyWriter writer;
    @Mock private ScopeContentAccessGate scopeContentAccessGate;
    @Mock private ExtendedScopeView extendedScopeView;
    @InjectMocks private ScopeFeatureDisplayPolicyService service;

    @ParameterizedTest
    @EnumSource(FeatureDisplayScope.class)
    @DisplayName("全キーの実ルートが scope-in か scope-out のどちらか一方にあり、範囲外の表は scope-out と完全一致する")
    void 範囲外の表は実ルートの分類と一致する(FeatureDisplayScope scope) {
        Set<String> in = routes("scope-in-routes.txt");
        Set<String> out = routes("scope-out-routes.txt");
        String prefix = scope == FeatureDisplayScope.TEAM ? "/teams/*/" : "/organizations/*/";
        var routeless = FeatureDisplayCatalog.routelessReasons(scope);

        assertThat(FeatureDisplayCatalog.keys(scope)).containsAll(routeless.keySet());
        assertThat(routeless.values()).allSatisfy(reason -> assertThat(reason).isNotBlank());
        for (String key : FeatureDisplayCatalog.keys(scope)) {
            // FE の featureForSidebar と同じ対応（billing だけパスが settings/billing）。
            String expected = prefix + (key.equals("billing") ? "settings/billing" : key);
            if (routeless.containsKey(key)) {
                assertThat(FeatureDisplayCatalog.route(scope, key)).as("%s %s はルート無し", scope, key).isEmpty();
                assertThat(in).as("ルート無しの %s が scope-in にある", key).doesNotContain(expected);
                assertThat(out).as("ルート無しの %s が scope-out にある", key).doesNotContain(expected);
                assertThat(FeatureDisplayCatalog.isExtendedScope(scope, key)).isFalse();
                continue;
            }
            assertThat(FeatureDisplayCatalog.route(scope, key)).as("%s %s の実ルート", scope, key).contains(expected);
            assertThat(in.contains(expected) ^ out.contains(expected))
                    .as("%s は scope-in と scope-out のちょうど一方にある", expected).isTrue();
            assertThat(FeatureDisplayCatalog.isExtendedScope(scope, key))
                    .as("%s %s（%s）の範囲外の判定", scope, key, expected).isEqualTo(out.contains(expected));
        }
    }

    @Test
    @DisplayName("nav と skills などの代表キーの分類")
    void 代表キーの分類() {
        assertThat(FeatureDisplayCatalog.isExtendedScope(FeatureDisplayScope.TEAM, "nav")).isFalse();
        assertThat(FeatureDisplayCatalog.isExtendedScope(FeatureDisplayScope.TEAM, "billing")).isTrue();
        assertThat(FeatureDisplayCatalog.isExtendedScope(FeatureDisplayScope.TEAM, "skills")).isTrue();
        assertThat(FeatureDisplayCatalog.isExtendedScope(FeatureDisplayScope.ORGANIZATION, "translations")).isTrue();
        assertThat(FeatureDisplayCatalog.isExtendedScope(FeatureDisplayScope.ORGANIZATION, "schedule")).isFalse();
    }

    @ParameterizedTest
    @EnumSource(FeatureDisplayScope.class)
    @DisplayName("閉鎖中の GET は、保存値があっても範囲外キーを 0 件にし、残りはカタログ順のまま返す")
    void 閉鎖中の取得は範囲外を除く(FeatureDisplayScope scope) {
        lenient().when(extendedScopeView.isClosed()).thenReturn(true);
        when(access.isSystemAdmin(1L)).thenReturn(true);
        when(repository.findByScopeTypeAndScopeId(scope, 2L)).thenReturn(List.of(
                ScopeFeatureDisplayPolicyEntity.builder().scopeType(scope).scopeId(2L).featureKey("files")
                        .memberVisible(false).supporterVisible(false).updatedBy(1L).build()));

        var response = service.getSettings(1L, scope, 2L);

        assertThat(response.features()).extracting(row -> row.featureKey())
                .containsExactlyElementsOf(FeatureDisplayCatalog.keys(scope).stream()
                        .filter(key -> !FeatureDisplayCatalog.isExtendedScope(scope, key)).toList())
                .doesNotContain("files", "billing", "market");
    }

    private static Set<String> routes(String file) {
        Path relative = Paths.get("docs/features/early_release", file);
        Path path = Files.exists(Paths.get("..").resolve(relative)) ? Paths.get("..").resolve(relative) : relative;
        try {
            return Files.readAllLines(path, StandardCharsets.UTF_8).stream()
                    .map(line -> line.indexOf('#') >= 0 ? line.substring(0, line.indexOf('#')) : line)
                    .map(String::strip).filter(line -> !line.isEmpty())
                    .collect(Collectors.toSet());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
