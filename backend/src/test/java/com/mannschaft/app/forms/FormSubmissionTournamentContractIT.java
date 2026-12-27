package com.mannschaft.app.forms;

import com.mannschaft.app.forms.FormSubmissionTestData.Res;
import com.mannschaft.app.forms.FormSubmissionTestData.Scope;
import com.mannschaft.app.tournament.TournamentFormat;
import com.mannschaft.app.tournament.entity.TournamentEntity;
import com.mannschaft.app.tournament.submission.TournamentSubmissionRequirementEntity;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpMethod;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.UnaryOperator;

import static com.mannschaft.app.forms.FormSubmissionTestData.field;
import static com.mannschaft.app.forms.FormSubmissionTestData.storedText;
import static com.mannschaft.app.forms.FormSubmissionTestData.text;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261226-0551 追補 S2・S3・S5: 大会の書類提出は、通常の提出に足す規則（必須・上限・スコープ一致）の影響を受けない。
 *
 * <p>大会の提出はチームのもの（{@code scope_type='TEAM'}）で、テンプレートは主催組織のもの（{@code 'ORGANIZATION'}）。
 * 主催組織と提出チームは同じ番号にしてあるので、番号だけの照合では種別の違いを見落とす。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("大会の書類提出とフォーム提出の規則の契約（S2・S3・S5）")
class FormSubmissionTournamentContractIT extends AbstractFormSubmissionContractIT {

    private static final String TEAM = "TEAM";
    private static final String ORGANIZATION = "ORGANIZATION";
    private final List<Long> tournaments = new ArrayList<>();

    @AfterEach
    void deleteTournaments() {
        data.inTx(() -> {
            for (Long id : tournaments) {
                em.createNativeQuery("DELETE FROM tournament_submission_requirement WHERE tournament_id = :id")
                        .setParameter("id", id).executeUpdate();
                em.createNativeQuery("DELETE FROM tournaments WHERE id = :id").setParameter("id", id).executeUpdate();
            }
            return null;
        });
    }

    /** 主催組織のテンプレート。必須項目 name と任意項目 memo を持ち、上限は1件。 */
    private Long organizerTemplate(UnaryOperator<com.mannschaft.app.forms.entity.FormTemplateEntity
            .FormTemplateEntityBuilder<?, ?>> custom) {
        return data.template(ORGANIZATION, data.scopeId, t -> custom.apply(t.maxSubmissionsPerUser(1)),
                field("name", FormFieldType.TEXT, true), field("memo", FormFieldType.TEXT, false));
    }

    private Long tournamentSubmission(Long templateId, SubmissionStatus status) {
        return data.submission(TEAM, templateId, data.owner, status, UUID.randomUUID(), storedText("memo", "元"));
    }

    private Res submitToTournament(Long tournamentId, UUID requirementId, Long templateId, List<Map<String, Object>> values) {
        return data.call(HttpMethod.POST, data.admin, "/organizations/" + data.scopeId + "/tournaments/" + tournamentId
                        + "/submission-requirements/" + requirementId + "/teams/" + data.scopeId + "/submit",
                Map.of("templateId", templateId, "submitImmediately", true, "values", values));
    }

    private UUID requirement(Long tournamentId, Long templateId) {
        return data.inTx(() -> {
            var requirement = TournamentSubmissionRequirementEntity.builder().tournamentId(tournamentId)
                    .formTemplateId(templateId).title("参加申込書").organizationId(data.scopeId)
                    .createdBy(data.admin).build();
            em.persist(requirement);
            return requirement.getId();
        });
    }

    private Long tournament() {
        Long id = data.inTx(() -> {
            var tournament = TournamentEntity.builder().organizationId(data.scopeId).name("提出契約大会")
                    .format(TournamentFormat.LEAGUE).createdBy(data.admin).build();
            em.persist(tournament);
            return tournament.getId();
        });
        tournaments.add(id);
        return id;
    }

    @Test
    @DisplayName("S2・S3（回帰ガード）: 大会の提出APIは、必須が未入力でも上限に達していても201で提出でき、差戻し後も同じ提出を再提出できる")
    void S2_大会の提出APIは従来どおり() {
        Long templateId = organizerTemplate(t -> t);
        Long tournamentId = tournament();
        data.submission("organizations", templateId, data.admin, SubmissionStatus.SUBMITTED, null);

        Res first = submitToTournament(tournamentId, requirement(tournamentId, templateId), templateId,
                List.of(text("memo", "1件目")));
        UUID secondRequirement = requirement(tournamentId, templateId);
        Res second = submitToTournament(tournamentId, secondRequirement, templateId, List.of(text("memo", "2件目")));

        assertThat(first.status()).as(first.body()).isEqualTo(201);
        assertThat(second.status()).as(second.body()).isEqualTo(201);
        assertThat(data.submissionCount(templateId)).isEqualTo(2);
        Long id = second.data().path("id").asLong();
        data.inTx(() -> em.createNativeQuery("UPDATE form_submissions SET status = 'RETURNED' WHERE id = :id")
                .setParameter("id", id).executeUpdate());

        Res again = submitToTournament(tournamentId, secondRequirement, templateId, List.of(text("memo", "直した")));

        assertThat(again.status()).as(again.body()).isEqualTo(201);
        assertThat(again.data().path("id").asLong()).isEqualTo(id);
        assertThat(data.status(id)).isEqualTo("SUBMITTED");
        assertThat(data.texts(id)).containsExactly("memo=直した");
        assertThat(data.submissionCount(templateId)).as("I1: 差戻しの再提出は数えない").isEqualTo(2);
    }

    @Test
    @DisplayName("I1（回帰ガード）: 大会の提出APIで下書きを再利用して提出すると、提出数が1増える")
    void I1_大会の下書きからの提出は提出数が増える() {
        Long templateId = organizerTemplate(t -> t);
        Long tournamentId = tournament();
        UUID requirementId = requirement(tournamentId, templateId);
        Long draft = data.submission(TEAM, templateId, data.owner, SubmissionStatus.DRAFT, requirementId,
                storedText("memo", "下書き"));

        Res res = submitToTournament(tournamentId, requirementId, templateId, List.of(text("memo", "提出")));

        assertThat(res.status()).as(res.body()).isEqualTo(201);
        assertThat(res.data().path("id").asLong()).isEqualTo(draft);
        assertThat(data.status(draft)).isEqualTo("SUBMITTED");
        assertThat(data.submissionCount(templateId)).isEqualTo(1);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = SubmissionStatus.class, names = {"DRAFT", "RETURNED"})
    @DisplayName("S2・S3（回帰ガード）: 大会の提出は、提出チームのURLのPUT+即時提出・submitで、必須が未入力でも上限到達でも提出できる")
    void S2_通常の経路でも大会の提出は必須と上限の対象外(SubmissionStatus status) {
        Long templateId = organizerTemplate(t -> t);
        data.submission(ORGANIZATION, templateId, data.owner, SubmissionStatus.SUBMITTED, null);
        Long byPut = tournamentSubmission(templateId, status);
        Long bySubmit = tournamentSubmission(templateId, status);

        Res put = data.put(Scope.TEAM, byPut, true, List.of(text("memo", "直した")));
        Res submit = data.submit(Scope.TEAM, bySubmit);

        assertThat(put.status()).as(put.body()).isEqualTo(200);
        assertThat(submit.status()).as(submit.body()).isEqualTo(200);
        assertThat(data.status(byPut)).isEqualTo("SUBMITTED");
        assertThat(data.texts(byPut)).containsExactly("memo=直した");
        assertThat(data.status(bySubmit)).isEqualTo("SUBMITTED");
        // I1: 下書きからの提出だけを数える（差戻しの再提出は数えない）
        assertThat(data.submissionCount(templateId)).isEqualTo(status == SubmissionStatus.DRAFT ? 2 : 0);
    }

    @Test
    @DisplayName("S2（回帰ガード）: 大会の提出済みの編集では、入力してあった必須項目を消しても塞がない")
    void S2_大会の提出済みの編集は必須の対象外() {
        Long templateId = organizerTemplate(t -> t.allowEditAfterSubmit(true));
        Long id = data.submission(TEAM, templateId, data.owner, SubmissionStatus.SUBMITTED, UUID.randomUUID(),
                storedText("name", "元"));

        Res res = data.put(Scope.TEAM, id, false, List.of(text("memo", "直した")));

        assertThat(res.status()).as(res.body()).isEqualTo(200);
        assertThat(data.texts(id)).containsExactly("memo=直した");
    }

    @ParameterizedTest(name = "即時提出={0}")
    @ValueSource(booleans = {false, true})
    @DisplayName("S2: 大会の提出は通常の提出の上限の件数に数えない。上限1で大会の提出済みがあっても、通常の提出を1件作れる")
    void S2_大会の提出は上限の件数に入らない(boolean submitNow) {
        Long templateId = data.template(Scope.ORGANIZATION, t -> t.maxSubmissionsPerUser(1),
                field("name", FormFieldType.TEXT, true));
        tournamentSubmission(templateId, SubmissionStatus.SUBMITTED);

        Res res = data.createSubmission(Scope.ORGANIZATION, templateId, submitNow, List.of(text("name", "値")));

        assertThat(res.status()).as(res.body()).isEqualTo(201);
        assertThat(data.statuses(templateId)).containsExactly("SUBMITTED", submitNow ? "SUBMITTED" : "DRAFT");
    }

    @Test
    @DisplayName("S2（回帰ガード）: 大会の提出も、公開終了後・締切経過後の submit は409（FORM_006・FORM_012）で不変")
    void S2_大会の提出も公開と締切は検査する() {
        for (var condition : Map.of("status = 'CLOSED'", "409 FORM_006",
                "deadline = '2020-01-01 00:00:00'", "409 FORM_012").entrySet()) {
            Long templateId = organizerTemplate(t -> t);
            Long id = tournamentSubmission(templateId, SubmissionStatus.RETURNED);
            data.updateTemplate(templateId, condition.getKey());
            String before = data.dump(templateId);

            assertThat(data.submit(Scope.TEAM, id).error()).isEqualTo(condition.getValue());

            assertThat(data.dump(templateId)).isEqualTo(before);
        }
    }

    private void assertCannotDecide(String scopeType, String action) {
        Long templateId = organizerTemplate(t -> t.requiresApproval(true));
        Long id = tournamentSubmission(templateId, SubmissionStatus.SUBMITTED);
        String before = data.dump(templateId);

        Res res = data.call(HttpMethod.POST, data.admin, "/" + scopeType + "/" + data.scopeId + "/form-templates/"
                + templateId + "/submissions/" + id + "/" + action, null);

        assertThat(res.status()).as(res.body()).isEqualTo(404);
        assertThat(res.code()).as(res.body()).isIn("FORM_001", "FORM_002");
        assertThat(data.dump(templateId)).isEqualTo(before);
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"approve", "reject", "return"})
    @DisplayName("S5: 提出側チームの管理者は、URLの種別を TEAM と書いても自チームの大会の提出を承認・却下・差戻しできない（404・不変）")
    void S5_大会の提出を提出側が自分で承認できない(String action) {
        assertCannotDecide("TEAM", action);
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"approve", "reject", "return"})
    @DisplayName("S5（回帰ガード）: teams のURLでも大会の提出の承認・却下・差戻しは404で不変（提出のスコープ照合を緩めない）")
    void S5_teamsのURLでも承認できない(String action) {
        assertCannotDecide("teams", action);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = SubmissionStatus.class, names = {"SUBMITTED", "APPROVED", "REJECTED", "RETURNED"})
    @DisplayName("M1: 大会の提出も、下書き以外の削除は409 FORM_005で変わらない")
    void M1_大会の提出も下書き以外は削除できない(SubmissionStatus status) {
        Long templateId = organizerTemplate(t -> t);
        Long id = tournamentSubmission(templateId, status);
        String before = data.dump(templateId);

        Res res = data.call(HttpMethod.DELETE, data.owner,
                data.submissionsPath(Scope.TEAM.path, data.scopeId) + "/" + id, null);

        assertThat(res.error()).as(res.body()).isEqualTo("409 FORM_005");
        assertThat(data.dump(templateId)).isEqualTo(before);
    }
}
