package com.mannschaft.app.forms;

import com.mannschaft.app.forms.FormSubmissionTestData.Res;
import com.mannschaft.app.forms.FormSubmissionTestData.Scope;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.http.HttpMethod;

import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;

import static com.mannschaft.app.forms.FormSubmissionTestData.field;
import static com.mannschaft.app.forms.FormSubmissionTestData.storedText;
import static com.mannschaft.app.forms.FormSubmissionTestData.text;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261226-0551 契約 B9 と追補 S7: 承認・却下・差戻しは「承認制のフォームの SUBMITTED」だけに許す。
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("フォーム提出の承認の契約（B9・S7）")
class FormSubmissionApprovalContractIT extends AbstractFormSubmissionContractIT {

    enum Action {
        APPROVE("approve", "APPROVED"), REJECT("reject", "REJECTED"), RETURN("return", "RETURNED");

        final String path;
        final String result;

        Action(String path, String result) {
            this.path = path;
            this.result = result;
        }
    }

    static Stream<Arguments> scopesAndActions() {
        return Arrays.stream(Scope.values())
                .flatMap(scope -> Arrays.stream(Action.values()).map(action -> Arguments.of(scope, action)));
    }

    private Long template(Scope scope, boolean requiresApproval) {
        return data.template(scope, t -> t.requiresApproval(requiresApproval), field("name", FormFieldType.TEXT, false));
    }

    private Res act(Action action, Long userId, Scope scope, Long templateId, Long id) {
        return data.call(HttpMethod.POST, userId, "/" + scope.path + "/" + data.scopeId + "/form-templates/"
                + templateId + "/submissions/" + id + "/" + action.path, null);
    }

    private void assertConflict(Action action, Scope scope, Long templateId, Long id) {
        String before = data.dump(templateId);
        Res res = act(action, data.admin, scope, templateId, id);
        assertThat(res.error()).as(res.body()).isEqualTo("409 FORM_005");
        assertThat(data.dump(templateId)).isEqualTo(before);
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("scopesAndActions")
    @DisplayName("B9: 承認制でないフォームの提出への承認・却下・差戻しは409 FORM_005で、状態は変わらない")
    void B9_承認制でなければ409で不変(Scope scope, Action action) {
        Long templateId = template(scope, false);
        assertConflict(action, scope, templateId, data.submission(scope, templateId, SubmissionStatus.SUBMITTED));
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("scopesAndActions")
    @DisplayName("B9・S7: 承認済み・却下済みの提出への承認・却下・差戻しは409 FORM_005で、状態は変わらない（却下は最終状態）")
    void B9_確定済みは409で不変(Scope scope, Action action) {
        Long templateId = template(scope, true);
        for (SubmissionStatus status : List.of(SubmissionStatus.APPROVED, SubmissionStatus.REJECTED)) {
            assertConflict(action, scope, templateId, data.submission(scope, templateId, status));
        }
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("scopesAndActions")
    @DisplayName("B9（回帰ガード）: 下書き・差戻し中の提出への承認・却下・差戻しは409 FORM_005で、状態は変わらない")
    void B9_未提出は409で不変(Scope scope, Action action) {
        Long templateId = template(scope, true);
        for (SubmissionStatus status : List.of(SubmissionStatus.DRAFT, SubmissionStatus.RETURNED)) {
            assertConflict(action, scope, templateId, data.submission(scope, templateId, status));
        }
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("scopesAndActions")
    @DisplayName("B9（回帰ガード）: 承認制のフォームのSUBMITTEDなら、ADMINもDEPUTY_ADMINも承認・却下・差戻しでき、値は残る")
    void B9_承認制の提出済みは操作できる(Scope scope, Action action) {
        Long templateId = template(scope, true);
        for (Long operator : List.of(data.admin, data.deputy)) {
            Long id = data.submission(scope, templateId, SubmissionStatus.SUBMITTED, storedText("name", "回答"));

            Res res = act(action, operator, scope, templateId, id);

            assertThat(res.status()).as(res.body()).isEqualTo(200);
            assertThat(data.status(id)).isEqualTo(action.result);
            assertThat(data.texts(id)).containsExactly("name=回答");
        }
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("scopesAndActions")
    @DisplayName("B9（回帰ガード）: 一般メンバーには、承認制でない提出でも403 COMMON_002（状態の409より権限の拒否が先）で、不変")
    void B9_権限の拒否が先(Scope scope, Action action) {
        for (boolean requiresApproval : new boolean[] {true, false}) {
            Long templateId = template(scope, requiresApproval);
            Long id = data.submission(scope, templateId, SubmissionStatus.SUBMITTED);
            String before = data.dump(templateId);

            assertThat(act(action, data.member, scope, templateId, id).error()).isEqualTo("403 COMMON_002");

            assertThat(data.dump(templateId)).isEqualTo(before);
        }
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("B9（回帰ガード）: 差戻しは提出後の編集を許さないフォームでも編集・再提出でき、もう一度承認できる")
    void B9_差戻しは編集と再提出ができる(Scope scope) {
        Long templateId = template(scope, true);
        Long id = data.submission(scope, templateId, SubmissionStatus.SUBMITTED, storedText("name", "元"));
        assertThat(act(Action.RETURN, data.admin, scope, templateId, id).status()).isEqualTo(200);

        assertThat(data.put(scope, id, false, List.of(text("name", "直した"))).status()).isEqualTo(200);
        assertThat(data.status(id)).isEqualTo("RETURNED");
        assertThat(data.submit(scope, id).status()).isEqualTo(200);
        assertThat(act(Action.APPROVE, data.admin, scope, templateId, id).status()).isEqualTo(200);

        assertThat(data.status(id)).isEqualTo("APPROVED");
        assertThat(data.texts(id)).containsExactly("name=直した");
    }
}
