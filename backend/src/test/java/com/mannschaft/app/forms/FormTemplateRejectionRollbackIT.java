package com.mannschaft.app.forms;

import com.mannschaft.app.admin.entity.FeatureFlagEntity;
import com.mannschaft.app.support.test.FeatureFlagTestSupport;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.ScopeLifecycleRaceTestSupport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * 選択肢の拒否（契約書 B14）で、途中まで進んだ作成・更新が DB に残らないことの試練（CMP-261226-0551）。
 *
 * <p>保存の後に項目を検査して拒否する作りでも正しく巻き戻ることは、試験側のトランザクションに合流すると
 * 観測できない。そのため非 {@code @Transactional} で準備データを確定させ、作った行は自分で消す。</p>
 */
@AutoConfigureMockMvc
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("フォームテンプレート 拒否時の巻き戻し（B14）")
class FormTemplateRejectionRollbackIT extends FormContractITSupport {

    private static final Long ADMIN = 926122721L;
    private static final List<Map<String, Object>> BROKEN_FIELDS = List.of(
            Map.of("fieldKey", "ok", "fieldLabel", "正しい項目", "fieldType", "SELECT", "optionsJson", "[\"A\"]"),
            Map.of("fieldKey", "bad", "fieldLabel", "壊れた項目", "fieldType", "SELECT", "optionsJson", "[\"A\""));

    @Autowired private TransactionTemplate tx;
    @Autowired private JdbcTemplate jdbc;

    private Boolean flagBefore;
    private Scope scope;
    private Long scopeId;

    @BeforeEach
    void setUp() {
        flagBefore = featureFlagRepository.findByFlagKey(CLOSURE_KEY)
                .map(FeatureFlagEntity::getIsEnabled).orElse(null);
        FeatureFlagTestSupport.enable(featureFlagRepository, cacheManager, CLOSURE_KEY);
    }

    @AfterEach
    void cleanUp() {
        if (scopeId != null) {
            jdbc.update("DELETE FROM form_template_fields WHERE template_id IN "
                    + "(SELECT id FROM form_templates WHERE scope_type = ? AND scope_id = ?)", scope.path, scopeId);
            jdbc.update("DELETE FROM form_templates WHERE scope_type = ? AND scope_id = ?", scope.path, scopeId);
            tx.executeWithoutResult(status ->
                    ScopeLifecycleRaceTestSupport.deleteOwnedLockIfPresent(em, scope.name(), scopeId));
            jdbc.update("DELETE FROM " + scope.path + " WHERE id = ?", scopeId);
        }
        jdbc.update("DELETE FROM user_roles WHERE user_id = ?", ADMIN);
        jdbc.update("DELETE FROM memberships WHERE user_id = ?", ADMIN);
        jdbc.update("DELETE FROM users WHERE id = ?", ADMIN);
        if (flagBefore == null) {
            jdbc.update("DELETE FROM feature_flags WHERE flag_key = ?", CLOSURE_KEY);
        } else {
            jdbc.update("UPDATE feature_flags SET is_enabled = ? WHERE flag_key = ?", flagBefore, CLOSURE_KEY);
        }
        FeatureFlagTestSupport.clearFlagCaches(cacheManager);
    }

    private void commitScope(Scope target) {
        scope = target;
        scopeId = tx.execute(status -> {
            MembershipTestHelper.insertActiveUser(em, ADMIN);
            Long id = insertScope(target, "巻き戻し");
            joinAsAdmin(target, id, ADMIN);
            return id;
        });
    }

    private String base() {
        return "/api/v1/" + scope.path + "/" + scopeId + "/form-templates";
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("B14: 壊れた選択肢で作成を拒否したら、テンプレートの行は残らない")
    void 作成を拒否したら行が残らない(Scope target) throws Exception {
        commitScope(target);

        Reply reply = send(ADMIN, json(post(base()), Map.of("name", "用紙", "fields", BROKEN_FIELDS)));

        assertRejected(reply, 400, "FORM_023");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM form_templates WHERE scope_type = ? AND scope_id = ?",
                Integer.class, scope.path, scopeId)).isZero();
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("B14: 壊れた選択肢で更新を拒否したら、名前も項目も元のまま")
    void 更新を拒否したら元のまま(Scope target) throws Exception {
        commitScope(target);
        Long template = tx.execute(status -> {
            Long id = saveTemplate(target, scopeId, "元の名前", FormStatus.DRAFT);
            saveField(id, "old", FormFieldType.SELECT, "[\"旧\"]", 0);
            return id;
        });

        Reply reply = send(ADMIN, json(put(base() + "/" + template),
                Map.of("name", "変更後", "fields", BROKEN_FIELDS)));

        assertRejected(reply, 400, "FORM_023");
        assertThat(jdbc.queryForObject("SELECT name FROM form_templates WHERE id = ?", String.class, template))
                .isEqualTo("元の名前");
        assertThat(jdbc.queryForList("SELECT field_key FROM form_template_fields WHERE template_id = ?",
                String.class, template)).containsExactly("old");
    }

    static Stream<Arguments> 公開中に送れない選択肢() {
        return Stream.of(Scope.values()).flatMap(target -> Stream.of("SELECT", "RADIO", "MULTI_SELECT")
                .flatMap(type -> Stream.of("[]", "[\"A\",\"A\"]", "{\"a\":\"A\"}", "")
                        .map(options -> Arguments.of(target, type, options))));
    }

    @ParameterizedTest(name = "{0} {1} [{2}]")
    @MethodSource("公開中に送れない選択肢")
    @DisplayName("B14(D2): 公開中のテンプレートに公開できない選択肢を送る更新は 400 FORM_023 で、名前も項目も元のまま")
    void 公開中は不正な選択肢で更新できない(Scope target, String type, String options) throws Exception {
        commitScope(target);
        Long template = tx.execute(status -> {
            Long id = saveTemplate(target, scopeId, "元の名前", FormStatus.PUBLISHED);
            saveField(id, "old", FormFieldType.SELECT, "[\"旧\"]", 0);
            return id;
        });

        Reply reply = send(ADMIN, json(put(base() + "/" + template), Map.of("name", "変更後", "fields", List.of(
                Map.of("fieldKey", "bad", "fieldLabel", "不正な項目", "fieldType", type, "optionsJson", options)))));

        assertRejected(reply, 400, "FORM_023");
        assertThat(jdbc.queryForObject("SELECT name FROM form_templates WHERE id = ?", String.class, template))
                .isEqualTo("元の名前");
        assertThat(jdbc.queryForList("SELECT CONCAT(field_key, CAST(options_json AS CHAR)) "
                + "FROM form_template_fields WHERE template_id = ?", String.class, template))
                .containsExactly("old[\"旧\"]");
    }
}
