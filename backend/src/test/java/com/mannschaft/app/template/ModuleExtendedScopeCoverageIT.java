package com.mannschaft.app.template;

import com.mannschaft.app.support.test.AbstractFlywaySchemaIntegrationTest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 番人（陣 A4-7 T1・S2）: Flyway 適用後の {@code module_definitions} の全 slug が、{@link ModuleExtendedScope} の
 * 範囲内・範囲外のどちらか一方の表にだけ載っている。モジュールを足す migration を書いて分類を忘れると赤になる
 * （表に無い slug は閉鎖中に fail-closed で隠れるので、赤にして分類を強制する）。
 */
@DisplayName("モジュールの範囲内・範囲外の分類が Flyway の全 slug を覆う（A4-7 T1 / S2）")
class ModuleExtendedScopeCoverageIT extends AbstractFlywaySchemaIntegrationTest {

    @Autowired
    private JdbcTemplate jdbc;

    @Test
    @DisplayName("module_definitions の全 slug が、範囲内・範囲外のちょうど一方に載る（表に余分な slug も無い）")
    void 全slugがちょうど一方に分類される() {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT slug, module_type, is_active, name FROM module_definitions ORDER BY module_number");
        assertThat(rows).as("Flyway 適用後のモジュールが読めている").isNotEmpty();
        List<String> slugs = rows.stream().map(r -> (String) r.get("slug")).toList();

        Set<String> unclassified = slugs.stream()
                .filter(s -> !ModuleExtendedScope.IN_SCOPE.containsKey(s) && !ModuleExtendedScope.OUT_OF_SCOPE.containsKey(s))
                .collect(Collectors.toCollection(java.util.TreeSet::new));
        Set<String> both = slugs.stream()
                .filter(s -> ModuleExtendedScope.IN_SCOPE.containsKey(s) && ModuleExtendedScope.OUT_OF_SCOPE.containsKey(s))
                .collect(Collectors.toSet());
        Set<String> stale = new HashSet<>(ModuleExtendedScope.IN_SCOPE.keySet());
        stale.addAll(ModuleExtendedScope.OUT_OF_SCOPE.keySet());
        slugs.forEach(stale::remove);

        assertThat(unclassified).as("どちらの表にも無い slug（template/ModuleExtendedScope に分類を足す）。全行: " + rows)
                .isEmpty();
        assertThat(both).as("両方の表にある slug").isEmpty();
        assertThat(stale).as("表にあるが DB に無い slug（表から消す）").isEmpty();
    }
}
