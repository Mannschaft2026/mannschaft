package com.mannschaft.app.role;

import com.mannschaft.app.support.test.AbstractFlywaySchemaIntegrationTest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 番人（陣 A4-7 T3a・S5a）: Flyway 適用後の {@code permissions} の全行が、{@link PermissionExtendedScope} の
 * 範囲内・範囲外のどちらか一方の表にだけ載っている。権限を足す migration を書いて分類を忘れると赤になる。
 */
@DisplayName("権限の範囲内・範囲外の分類が Flyway の全権限を覆う（A4-7 T3a / S5a）")
class PermissionExtendedScopeCoverageIT extends AbstractFlywaySchemaIntegrationTest {

    @Autowired
    private JdbcTemplate jdbc;

    @Test
    @DisplayName("permissions の全行が、範囲内・範囲外のちょうど一方に載る（表に余分な名前も無い）")
    void 全権限がちょうど一方に分類される() {
        List<String> names = jdbc.queryForList("SELECT name FROM permissions", String.class);
        assertThat(names).as("Flyway 適用後の権限が読めている").isNotEmpty();

        Set<String> unclassified = names.stream()
                .filter(n -> !PermissionExtendedScope.IN_SCOPE.contains(n) && !PermissionExtendedScope.OUT_OF_SCOPE.contains(n))
                .collect(Collectors.toSet());
        Set<String> both = names.stream()
                .filter(n -> PermissionExtendedScope.IN_SCOPE.contains(n) && PermissionExtendedScope.OUT_OF_SCOPE.contains(n))
                .collect(Collectors.toSet());
        Set<String> stale = new HashSet<>(PermissionExtendedScope.IN_SCOPE);
        stale.addAll(PermissionExtendedScope.OUT_OF_SCOPE);
        stale.removeAll(names);

        assertThat(unclassified).as("どちらの表にも無い権限（role/PermissionExtendedScope に分類を足す）").isEmpty();
        assertThat(both).as("両方の表にある権限").isEmpty();
        assertThat(stale).as("表にあるが DB に無い権限（表から消す）").isEmpty();
    }

    @Test
    @DisplayName("MEMBER の上限（role_permissions）にある範囲外権限は MANAGE_FILES と VIEW_OWN_HOURLY_RATE だけ（既定への戻りを許容する前提）")
    void MEMBERの上限の範囲外権限は2つだけ() {
        List<String> ceiling = jdbc.queryForList(
                "SELECT p.name FROM role_permissions rp JOIN roles r ON r.id = rp.role_id "
                        + "JOIN permissions p ON p.id = rp.permission_id WHERE r.name = 'MEMBER'", String.class);
        assertThat(ceiling.stream().filter(PermissionExtendedScope::isOutOfScope).collect(Collectors.toSet()))
                .as("MEMBER の上限にある範囲外権限（増えたら既定への戻りの許容を見直す。陣立て書 §2-4）")
                .isSubsetOf(Set.of("MANAGE_FILES", "VIEW_OWN_HOURLY_RATE"));
    }
}
