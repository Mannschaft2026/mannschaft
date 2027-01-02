package com.mannschaft.app.survey;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.survey.entity.SurveyEntity;
import com.mannschaft.app.survey.entity.SurveyOptionEntity;
import com.mannschaft.app.survey.entity.SurveyQuestionEntity;
import com.mannschaft.app.survey.entity.SurveyResponseEntity;
import com.mannschaft.app.survey.entity.SurveyResultViewerEntity;
import com.mannschaft.app.survey.repository.SurveyOptionRepository;
import com.mannschaft.app.survey.repository.SurveyQuestionRepository;
import com.mannschaft.app.survey.repository.SurveyRepository;
import com.mannschaft.app.survey.repository.SurveyResponseRepository;
import com.mannschaft.app.survey.repository.SurveyResultViewerRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * CMP-261231-0026 試練: 匿名アンケートの結果は「締切後 かつ 回答者5人以上」のときだけ見せる。
 *
 * <p>1人答えるたびに結果と「回答済みの人」が同時に変わると誰の回答か推定できるため、作成者・管理者・
 * 結果閲覧者にも例外を設けない（SYSTEM_ADMIN はもともと部外者と同じ扱い）。記名アンケートの動作は変えない。</p>
 */
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261231-0026: 匿名アンケートの結果は締切後かつ5人以上のときだけ見せる")
class SurveyAnonymousResultsPrivacyIT extends AbstractMySqlIntegrationTest {

    private static final String TEAM_A = "svpriv-team-a";
    private static final String TEAM_B = "svpriv-team-b";
    /** 回答本文の目印。伏せる応答に1文字も現れてはならない。 */
    private static final String SECRET = "SVPRIV秘密";
    private static final String OPTION = "SVPRIV選択肢";

    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private SurveyRepository surveyRepository;
    @Autowired private SurveyQuestionRepository questionRepository;
    @Autowired private SurveyOptionRepository optionRepository;
    @Autowired private SurveyResponseRepository responseRepository;
    @Autowired private SurveyResultViewerRepository viewerRepository;
    @PersistenceContext private EntityManager em;

    private Long teamAId;
    private Long authorId;
    private Long adminId;
    private Long viewerId;
    private Long systemAdminId;
    private Long outsiderId;
    private Long otherTeamAdminId;
    /** 回答者（チームA の一般メンバー）。 */
    private final List<Long> members = new ArrayList<>();

    @BeforeEach
    void setUp() {
        teamAId = insertTeam("SVPRIV チームA", TEAM_A);
        Long teamBId = insertTeam("SVPRIV チームB", TEAM_B);
        authorId = insertUser("svpriv-author@example.com");
        adminId = insertUser("svpriv-admin@example.com");
        viewerId = insertUser("svpriv-viewer@example.com");
        systemAdminId = insertUser("svpriv-sysadmin@example.com");
        outsiderId = insertUser("svpriv-outsider@example.com");
        otherTeamAdminId = insertUser("svpriv-other-admin@example.com");
        for (int i = 0; i < 6; i++) {
            members.add(insertUser("svpriv-member" + i + "@example.com"));
        }
        List<Long> teamAMembers = new ArrayList<>(members);
        teamAMembers.addAll(List.of(authorId, adminId, viewerId));
        for (Long u : teamAMembers) {
            MembershipTestHelper.insertMembership(em, u, ScopeType.TEAM, teamAId, RoleKind.MEMBER);
        }
        MembershipTestHelper.insertUserRole(em, adminId, "ADMIN", teamAId, null);
        MembershipTestHelper.insertUserRole(em, systemAdminId, "SYSTEM_ADMIN", null, null);
        MembershipTestHelper.insertMembership(em, otherTeamAdminId, ScopeType.TEAM, teamBId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, otherTeamAdminId, "ADMIN", teamBId, null);
        flushClear();
    }

    // ── AC-1 締切前 ─────────────────────────────────────────────────────

    @Test
    @DisplayName("AC-1: 締切前は作成者・管理者・結果閲覧者・一般メンバーの誰にも結果を返さない（SYSTEM_ADMIN は部外者と同じ拒否）")
    void ac1_resultsWithheldBeforeCloseForEveryone() throws Exception {
        for (LocalDateTime expiresAt : new LocalDateTime[] {null, future()}) {
            Fixture f = survey(true, SurveyStatus.PUBLISHED, expiresAt, ResultsVisibility.ALWAYS, null);
            answerBy(f, members);

            for (Long u : List.of(authorId, adminId, viewerId, members.get(0))) {
                assertDenied(getAs(u, results(f)), 403, "SURVEY_025");
            }
            assertDenied(getAs(systemAdminId, results(f)), 403, "SURVEY_010");
            for (String path : List.of(breakdown(f), export(f), respondents(f), detail(f))) {
                assertThat(getAs(systemAdminId, path).body()).as(path).doesNotContain(SECRET);
            }
        }
    }

    @Test
    @DisplayName("AC-1: 締切前はチーム別内訳（total も選択肢の集計を含む）も返さない")
    void ac1_breakdownWithheldBeforeClose() throws Exception {
        Fixture f = survey(true, SurveyStatus.PUBLISHED, future(), ResultsVisibility.ALWAYS, null);
        answerBy(f, members);

        assertDenied(getAs(adminId, breakdown(f)), 403, "SURVEY_025");
    }

    @Test
    @DisplayName("AC-1: 締切前の CSV は 200 で概要だけを返し、5人未満とは別の注記を付ける")
    void ac1_csvSummaryOnlyBeforeClose() throws Exception {
        Fixture f = survey(true, SurveyStatus.PUBLISHED, future(), ResultsVisibility.ALWAYS, null);
        answerBy(f, members);
        Fixture few = survey(true, SurveyStatus.CLOSED, null, ResultsVisibility.ALWAYS, null);
        answerBy(few, members.subList(0, 4));

        String fewCsv = csv(authorId, few);
        for (Long u : List.of(authorId, adminId, viewerId)) {
            String csv = csv(u, f);
            assertThat(csv).startsWith("\ufeff項目,値\nアンケート名,").contains("回答者数,6\n", "注記,", "締切後")
                    .doesNotContain(SECRET, OPTION);
            assertThat(note(csv)).isNotEqualTo(note(fewCsv));
        }
    }

    @Test
    @DisplayName("AC-1: 締切前の詳細は viewerCanViewResults=false・理由 BEFORE_CLOSE")
    void ac1_detailBeforeClose() throws Exception {
        Fixture f = survey(true, SurveyStatus.PUBLISHED, future(), ResultsVisibility.ALWAYS, null);
        answerBy(f, members);

        for (Long u : List.of(authorId, adminId, viewerId, members.get(0))) {
            assertDetail(u, f, false, "BEFORE_CLOSE");
        }
    }

    // ── AC-2 締切後と人数 ───────────────────────────────────────────────

    @Test
    @DisplayName("AC-2: 締切後でも4人では伏せ、5人ちょうどで見せる（CLOSED・ARCHIVED・期限切れの公開中）")
    void ac2_thresholdAfterClose() throws Exception {
        for (SurveyStatus status : List.of(SurveyStatus.CLOSED, SurveyStatus.ARCHIVED, SurveyStatus.PUBLISHED)) {
            LocalDateTime expiresAt = status == SurveyStatus.PUBLISHED ? past() : null;
            Fixture f = survey(true, status, expiresAt, ResultsVisibility.ALWAYS, null);
            answerBy(f, members.subList(0, 4));
            assertDenied(getAs(authorId, results(f)), 403, "SURVEY_026");
            assertDenied(getAs(adminId, breakdown(f)), 403, "SURVEY_026");
            assertThat(csv(adminId, f)).contains("回答者数,4\n", "5名未満").doesNotContain(SECRET, OPTION);
            assertDetail(authorId, f, false, "FEW_RESPONDENTS");

            answerBy(f, members.subList(4, 5));
            Result shown = getAs(authorId, results(f));
            assertThat(shown.status()).isEqualTo(200);
            assertThat(shown.body()).contains(SECRET);
            Result total = getAs(adminId, breakdown(f));
            assertThat(total.status()).isEqualTo(200);
            assertThat(total.data().path("total").path("respondentCount").asInt()).isEqualTo(5);
            assertThat(csv(adminId, f)).contains(SECRET);
            assertDetail(authorId, f, true, null);
        }
    }

    @Test
    @DisplayName("AC-2: 締切後5人なら管理者・結果閲覧者・一般メンバーにも従来の権限どおり見せる")
    void ac2_disclosedToAllAuthorized() throws Exception {
        Fixture f = survey(true, SurveyStatus.PUBLISHED, past(), ResultsVisibility.ALWAYS, null);
        answerBy(f, members.subList(0, 5));

        for (Long u : List.of(authorId, adminId, viewerId, members.get(0))) {
            assertThat(getAs(u, results(f)).status()).as("user=%s", u).isEqualTo(200);
        }
        assertDenied(getAs(systemAdminId, results(f)), 403, "SURVEY_010");
    }

    @Test
    @DisplayName("AC-2: 人数は行数ではなく実回答者の DISTINCT で数える")
    void ac2_countsDistinctUsers() throws Exception {
        Fixture f = survey(true, SurveyStatus.CLOSED, null, ResultsVisibility.ALWAYS, null);
        for (Long optionId : f.optionIds()) {
            save(f, f.multiId(), members.get(0), optionId, null);
        }
        answerBy(f, members.subList(1, 4));
        flushClear();

        assertThat(responseRepository.findBySurveyIdOrderByCreatedAtAsc(f.surveyId())).hasSizeGreaterThanOrEqualTo(5);
        assertDenied(getAs(authorId, results(f)), 403, "SURVEY_026");
    }

    @Test
    @DisplayName("AC-2: 回答0人でも例外にならない")
    void ac2_zeroRespondents() throws Exception {
        Fixture open = survey(true, SurveyStatus.PUBLISHED, null, ResultsVisibility.ALWAYS, null);
        Fixture closed = survey(true, SurveyStatus.CLOSED, null, ResultsVisibility.ALWAYS, "svpriv-zero");

        assertDenied(getAs(authorId, results(open)), 403, "SURVEY_025");
        assertDenied(getAs(authorId, results(closed)), 403, "SURVEY_026");
        assertDenied(getAs(adminId, breakdown(closed)), 403, "SURVEY_026");
        assertThat(csv(authorId, closed)).contains("回答者数,0\n");
        assertDetail(authorId, closed, false, "FEW_RESPONDENTS");
        assertThat(getAs(adminId, respondents(closed)).status()).isEqualTo(200);
        assertThat(getAs(adminId, comparison("svpriv-zero")).status()).isEqualTo(200);
    }

    // ── AC-3 時刻 ──────────────────────────────────────────────────────

    @Test
    @DisplayName("AC-3: 匿名の回答者一覧は締切の前後とも回答時刻を返さず、回答の有無は従来どおり返す")
    void ac3_respondentsWithoutTime() throws Exception {
        for (SurveyStatus status : List.of(SurveyStatus.PUBLISHED, SurveyStatus.CLOSED)) {
            Fixture f = survey(true, status, null, ResultsVisibility.ALWAYS, null);
            answerBy(f, members.subList(0, 5));

            for (Long u : List.of(authorId, adminId, viewerId)) {
                Result r = getAs(u, respondents(f));
                assertThat(r.status()).isEqualTo(200);
                List<Long> responded = new ArrayList<>();
                for (JsonNode n : r.data()) {
                    assertThat(n.path("respondedAt").isNull() || n.path("respondedAt").isMissingNode())
                            .as("respondedAt: %s", n).isTrue();
                    if (n.path("hasResponded").asBoolean()) {
                        responded.add(n.path("userId").asLong());
                    }
                }
                assertThat(responded).containsExactlyInAnyOrderElementsOf(members.subList(0, 5));
            }
        }
    }

    @Test
    @DisplayName("AC-3: 匿名の詳細 CSV に回答日時の列が無い（回答者列の「匿名」は残る）")
    void ac3_csvWithoutTimeColumn() throws Exception {
        Fixture f = survey(true, SurveyStatus.CLOSED, null, ResultsVisibility.ALWAYS, null);
        answerBy(f, members.subList(0, 5));

        String csv = csv(authorId, f);
        assertThat(csv).startsWith("\ufeff回答者,Q1_").doesNotContain("回答日時")
                .doesNotContainPattern("\\d{4}-\\d{2}-\\d{2}");
        assertThat(csv.lines().skip(1)).hasSize(5).allMatch(l -> l.startsWith("匿名,"));
    }

    // ── AC-4 並び ──────────────────────────────────────────────────────

    @Test
    @DisplayName("AC-4: 回答者の割り当てと投入順を入れ替えても、結果と CSV の並びが同じ")
    void ac4_orderIndependentOfSubmission() throws Exception {
        List<String> texts = List.of("え", "あ", "う", "お", "い");
        List<String> resultTexts = new ArrayList<>();
        List<String> csvs = new ArrayList<>();
        for (boolean reversed : new boolean[] {false, true}) {
            Fixture f = survey(true, SurveyStatus.CLOSED, null, ResultsVisibility.ALWAYS, null);
            for (int i = 0; i < 5; i++) {
                int n = reversed ? 4 - i : i;
                Long u = members.get(i);
                // 選択肢も選んだ順（行の順）を入れ替える
                List<Long> options = reversed ? List.of(f.optionIds().get(1), f.optionIds().get(0))
                        : List.of(f.optionIds().get(0), f.optionIds().get(1));
                for (Long optionId : options) {
                    save(f, f.multiId(), u, optionId, null);
                }
                save(f, f.textId(), u, null, SECRET + texts.get(n));
                save(f, f.scaleId(), u, null, String.valueOf(5 - n));
            }
            flushClear();
            JsonNode questions = getAs(authorId, results(f)).data().path("questionResults");
            assertThat(strings(questions.get(1).path("textResponses"))).containsExactly(
                    SECRET + "あ", SECRET + "い", SECRET + "う", SECRET + "え", SECRET + "お");
            assertThat(strings(questions.get(2).path("textResponses"))).containsExactly("1", "2", "3", "4", "5");
            resultTexts.add(strings(questions.get(1).path("textResponses")).toString());
            csvs.add(csv(authorId, f));
        }
        assertThat(resultTexts.get(0)).isEqualTo(resultTexts.get(1));
        assertThat(csvs.get(0)).isEqualTo(csvs.get(1));
        // セル内は選択肢の表示順（作成順＝ID 順とは逆に表示順を振ってある）
        assertThat(csvs.get(0)).contains("\"" + OPTION + "先," + OPTION + "後\"");
    }

    // ── AC-5 期限の延長 ─────────────────────────────────────────────────

    @Test
    @DisplayName("AC-5: 匿名は期限を過ぎたら延長できず（409）締切も変わらない。期限前は延長できる")
    void ac5_extendAnonymous() throws Exception {
        LocalDateTime past = past();
        Fixture expired = survey(true, SurveyStatus.PUBLISHED, past, ResultsVisibility.ALWAYS, null);
        for (Long u : List.of(authorId, adminId)) {
            assertDenied(extend(u, expired), 409, "SURVEY_004");
            assertThat(reload(expired).getExpiresAt()).isEqualTo(past);
        }
        // 権限の無い者には状態より先に認可の応答を返す
        assertDenied(extend(members.get(0), expired), 403, "SURVEY_022");

        Fixture open = survey(true, SurveyStatus.PUBLISHED, future(), ResultsVisibility.ALWAYS, null);
        assertThat(extend(authorId, open).status()).isEqualTo(200);
        assertThat(reload(open).getExpiresAt()).isAfter(LocalDateTime.now().plusDays(20));
    }

    // ── AC-6 権限の無い閲覧者 ────────────────────────────────────────────

    @Test
    @DisplayName("AC-6: 部外者・他チームの管理者・未ログインの応答は従来どおりで、伏せた理由を漏らさない")
    void ac6_unauthorizedResponsesUnchanged() throws Exception {
        Fixture before = survey(true, SurveyStatus.PUBLISHED, future(), ResultsVisibility.ALWAYS, null);
        Fixture few = survey(true, SurveyStatus.CLOSED, null, ResultsVisibility.ALWAYS, null);
        answerBy(before, members);
        answerBy(few, members.subList(0, 2));

        for (Fixture f : List.of(before, few)) {
            for (Long u : List.of(outsiderId, otherTeamAdminId)) {
                assertDenied(getAs(u, results(f)), 403, "SURVEY_010");
                assertDenied(getAs(u, breakdown(f)), 403, "COMMON_002");
                assertDenied(getAs(u, export(f)), 403, "SURVEY_010");
                assertDenied(getAs(u, respondents(f)), 403, "SURVEY_013");
                Result detail = getAs(u, detail(f));
                assertThat(detail.status()).isBetween(400, 499);
                assertThat(detail.body()).doesNotContain("resultsWithheldReason", "BEFORE_CLOSE", "FEW_RESPONDENTS");
            }
            for (String path : List.of(results(f), breakdown(f), export(f), respondents(f), detail(f))) {
                assertThat(perform(get(path)).status()).as("未ログイン %s", path).isEqualTo(401);
            }
        }
    }

    @Test
    @DisplayName("AC-6: 本来結果を見られないメンバー（未回答の AFTER_RESPONSE・締切前の AFTER_CLOSE・内訳の権限なし）に理由を返さない")
    void ac6_noReasonForMembersWithoutAccess() throws Exception {
        Long notResponded = members.get(5);
        for (ResultsVisibility v : List.of(ResultsVisibility.AFTER_RESPONSE, ResultsVisibility.AFTER_CLOSE,
                ResultsVisibility.ADMINS_ONLY)) {
            Fixture f = survey(true, SurveyStatus.PUBLISHED, future(), v, null);
            answerBy(f, members.subList(0, 5));

            assertDenied(getAs(notResponded, results(f)), 403, "SURVEY_010");
            assertDenied(getAs(notResponded, breakdown(f)), 403, "COMMON_002");
            assertDetail(notResponded, f, false, null);
        }
    }

    // ── AC-7 記名 ──────────────────────────────────────────────────────

    @Test
    @DisplayName("AC-7: 記名は締切前・1人でも結果が見え、時刻・回答順・CSV・延長は従来どおり")
    void ac7_namedUnchanged() throws Exception {
        Fixture one = survey(false, SurveyStatus.PUBLISHED, future(), ResultsVisibility.ALWAYS, null);
        answerBy(one, members.subList(0, 1));
        for (Long u : List.of(authorId, adminId, viewerId, members.get(0))) {
            assertThat(getAs(u, results(one)).status()).isEqualTo(200);
            assertDetail(u, one, true, null);
        }
        assertThat(getAs(adminId, breakdown(one)).status()).isEqualTo(200);
        assertThat(csv(authorId, one)).contains("匿名性保証のため5名未満の場合は集計詳細を表示していません");

        Fixture f = survey(false, SurveyStatus.PUBLISHED, past(), ResultsVisibility.ALWAYS, null);
        for (int i = 0; i < 5; i++) {
            save(f, f.multiId(), members.get(i), f.optionIds().get(0), null);
            save(f, f.multiId(), members.get(i), f.optionIds().get(1), null);
            save(f, f.textId(), members.get(i), null, SECRET + (9 - i));
        }
        flushClear();
        assertThat(strings(getAs(authorId, results(f)).data().path("questionResults").get(1).path("textResponses")))
                .containsExactly(SECRET + 9, SECRET + 8, SECRET + 7, SECRET + 6, SECRET + 5);
        String csv = csv(authorId, f);
        assertThat(csv).startsWith("\ufeff回答日時,回答者,Q1_").containsPattern("\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2},SVPRIV テスト,")
                .contains("\"" + OPTION + "後," + OPTION + "先\"");
        int withTime = 0;
        for (JsonNode n : getAs(adminId, respondents(f)).data()) {
            if (n.path("hasResponded").asBoolean()) {
                assertThat(n.path("respondedAt").asText("")).isNotBlank();
                withTime++;
            }
        }
        assertThat(withTime).isEqualTo(5);
        assertThat(extend(authorId, f).status()).isEqualTo(200);
        assertThat(reload(f).getExpiresAt()).isAfter(LocalDateTime.now());
    }

    // ── AC-9 シリーズ比較 ────────────────────────────────────────────────

    @Test
    @DisplayName("AC-9: シリーズ比較は伏せる回の集計だけを除き、概要は残す")
    void ac9_seriesExcludesWithheldTrends() throws Exception {
        String series = "svpriv-series-1";
        Fixture a = survey(true, SurveyStatus.CLOSED, null, ResultsVisibility.ALWAYS, series);
        Fixture b = survey(true, SurveyStatus.PUBLISHED, past(), ResultsVisibility.ALWAYS, series);
        Fixture open = survey(true, SurveyStatus.PUBLISHED, future(), ResultsVisibility.ALWAYS, series);
        Fixture few = survey(true, SurveyStatus.CLOSED, null, ResultsVisibility.ALWAYS, series);
        answerBy(a, members);
        answerBy(b, members.subList(0, 5));
        answerBy(open, members);
        answerBy(few, members.subList(0, 4));

        JsonNode data = getAs(adminId, comparison(series)).data();
        assertThat(data.path("surveys")).hasSize(4);
        assertThat(data.path("question_comparisons")).isNotEmpty();
        for (JsonNode q : data.path("question_comparisons")) {
            List<Long> ids = new ArrayList<>();
            q.path("trends").forEach(t -> ids.add(t.path("survey_id").asLong()));
            assertThat(ids).containsExactlyInAnyOrder(a.surveyId(), b.surveyId());
        }
    }

    @Test
    @DisplayName("AC-9: 見せられる回が1回だけになった設問は比較に載せない。記名の回は締切前でも従来どおり載る")
    void ac9_singleRemainingIsNotCompared() throws Exception {
        String series = "svpriv-series-2";
        Fixture closed = survey(true, SurveyStatus.CLOSED, null, ResultsVisibility.ALWAYS, series);
        Fixture open = survey(true, SurveyStatus.PUBLISHED, future(), ResultsVisibility.ALWAYS, series);
        answerBy(closed, members);
        answerBy(open, members);
        JsonNode single = getAs(adminId, comparison(series)).data();
        assertThat(single.path("surveys")).hasSize(2);
        assertThat(single.path("question_comparisons")).isEmpty();

        String named = "svpriv-series-3";
        for (int i = 0; i < 2; i++) {
            answerBy(survey(false, SurveyStatus.PUBLISHED, future(), ResultsVisibility.ALWAYS, named),
                    members.subList(0, 1));
        }
        for (JsonNode q : getAs(adminId, comparison(named)).data().path("question_comparisons")) {
            assertThat(q.path("trends")).hasSize(2);
        }
        assertThat(getAs(adminId, comparison(named)).data().path("question_comparisons")).hasSize(2);
    }

    // ── ヘルパー ────────────────────────────────────────────────────────

    /** 設問は 1=複数選択 / 2=自由記述 / 3=スケール。optionIds は作成順（表示順はその逆）。 */
    private record Fixture(Long surveyId, Long multiId, Long textId, Long scaleId, List<Long> optionIds) {
    }

    private record Result(int status, String body, JsonNode json) {
        JsonNode data() {
            assertThat(status).as(body).isEqualTo(200);
            return json.path("data");
        }
    }

    private Fixture survey(boolean anonymous, SurveyStatus status, LocalDateTime expiresAt,
                           ResultsVisibility visibility, String seriesId) {
        Long id = surveyRepository.save(SurveyEntity.builder()
                .scopeType("TEAM").scopeId(teamAId).title("SVPRIV アンケート").status(status)
                .isAnonymous(anonymous).resultsVisibility(visibility).seriesId(seriesId)
                .expiresAt(expiresAt).publishedAt(LocalDateTime.now().minusDays(10))
                .closedAt(status == SurveyStatus.CLOSED ? LocalDateTime.now() : null)
                .createdBy(authorId).build()).getId();
        viewerRepository.save(SurveyResultViewerEntity.builder().surveyId(id).userId(viewerId).build());
        Long multiId = question(id, QuestionType.MULTIPLE_CHOICE, 1);
        Long textId = question(id, QuestionType.FREE_TEXT, 2);
        Long scaleId = question(id, QuestionType.SCALE, 3);
        Long last = option(multiId, OPTION + "後", 2);
        Long first = option(multiId, OPTION + "先", 1);
        flushClear();
        return new Fixture(id, multiId, textId, scaleId, List.of(last, first));
    }

    private Long question(Long surveyId, QuestionType type, int order) {
        return questionRepository.save(SurveyQuestionEntity.builder().surveyId(surveyId).questionType(type)
                .questionText("SVPRIV 設問" + order).isRequired(false).displayOrder(order).build()).getId();
    }

    private Long option(Long questionId, String text, int order) {
        return optionRepository.save(SurveyOptionEntity.builder()
                .questionId(questionId).optionText(text).displayOrder(order).build()).getId();
    }

    private void answerBy(Fixture f, List<Long> userIds) {
        for (Long u : userIds) {
            save(f, f.multiId(), u, f.optionIds().get(0), null);
            save(f, f.textId(), u, null, SECRET + u);
            save(f, f.scaleId(), u, null, "3");
        }
        flushClear();
    }

    private void save(Fixture f, Long questionId, Long userId, Long optionId, String text) {
        responseRepository.save(SurveyResponseEntity.builder().surveyId(f.surveyId()).questionId(questionId)
                .userId(userId).optionId(optionId).textResponse(text).build());
    }

    private static LocalDateTime past() {
        return LocalDateTime.now().minusHours(1).truncatedTo(ChronoUnit.SECONDS);
    }

    private static LocalDateTime future() {
        return LocalDateTime.now().plusDays(1).truncatedTo(ChronoUnit.SECONDS);
    }

    private static String results(Fixture f) {
        return "/api/v1/surveys/" + f.surveyId() + "/results";
    }

    private static String breakdown(Fixture f) {
        return results(f) + "/team-breakdown";
    }

    private static String detail(Fixture f) {
        return "/api/v1/teams/" + TEAM_A + "/surveys/" + f.surveyId();
    }

    private static String export(Fixture f) {
        return detail(f) + "/results/export";
    }

    private static String respondents(Fixture f) {
        return detail(f) + "/respondents";
    }

    private static String comparison(String seriesId) {
        return "/api/v1/surveys/series/" + seriesId + "/comparison";
    }

    private Result getAs(Long userId, String path) throws Exception {
        return perform(get(path).with(user(String.valueOf(userId))));
    }

    private Result extend(Long userId, Fixture f) throws Exception {
        String body = "{\"new_deadline\":\"" + LocalDateTime.now().plusDays(30).truncatedTo(ChronoUnit.SECONDS) + "\"}";
        return perform(post(detail(f) + "/extend").with(user(String.valueOf(userId)))
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private Result perform(MockHttpServletRequestBuilder request) throws Exception {
        var response = mvc.perform(request).andReturn().getResponse();
        String body = response.getContentAsString(StandardCharsets.UTF_8);
        flushClear();
        return new Result(response.getStatus(), body,
                body.startsWith("{") ? objectMapper.readTree(body) : objectMapper.createObjectNode());
    }

    private String csv(Long userId, Fixture f) throws Exception {
        Result r = getAs(userId, export(f));
        assertThat(r.status()).as(r.body()).isEqualTo(200);
        return r.body();
    }

    private static String note(String csv) {
        return csv.lines().filter(l -> l.startsWith("注記,")).findFirst().orElseThrow();
    }

    private void assertDenied(Result r, int status, String code) {
        assertThat(r.status()).as(r.body()).isEqualTo(status);
        assertThat(r.json().path("error").path("code").asText()).isEqualTo(code);
        assertThat(r.body()).doesNotContain(SECRET, OPTION);
    }

    private void assertDetail(Long userId, Fixture f, boolean canView, String reason) throws Exception {
        JsonNode data = getAs(userId, detail(f)).data();
        assertThat(data.path("viewerCanViewResults").asBoolean()).as("user=%s", userId).isEqualTo(canView);
        JsonNode actual = data.path("resultsWithheldReason");
        assertThat(actual.isMissingNode() || actual.isNull() ? null : actual.asText())
                .as("user=%s", userId).isEqualTo(reason);
    }

    private static List<String> strings(JsonNode array) {
        List<String> values = new ArrayList<>();
        array.forEach(n -> values.add(n.asText()));
        return values;
    }

    private SurveyEntity reload(Fixture f) {
        flushClear();
        return surveyRepository.findById(f.surveyId()).orElseThrow();
    }

    private void flushClear() {
        em.flush();
        em.clear();
    }

    private Long insertUser(String email) {
        var emailColumns = MembershipTestHelper.userEmailColumns(em, email);
        em.createNativeQuery(
                        "INSERT INTO users ("
                                + "email_ciphertext, email_lookup, last_name, first_name, display_name, status, "
                                + "is_searchable, handle_searchable, contact_approval_required, "
                                + "online_visibility, dm_receive_from, encryption_key_version, "
                                + "locale, timezone, reporting_restricted, follow_list_visibility, "
                                + "care_notification_enabled, offline_only, created_at, updated_at) "
                                + "VALUES (:email, :emailLookup, 'SVPRIV', 'テスト', 'SVPRIV テスト', 'ACTIVE', "
                                + "1, 1, 1, 'NOBODY', 'ANYONE', 1, 'ja', 'Asia/Tokyo', 0, 'PUBLIC', "
                                + "1, 0, NOW(), NOW())")
                .setParameter("email", emailColumns.ciphertext())
                .setParameter("emailLookup", emailColumns.lookup())
                .executeUpdate();
        return MembershipTestHelper.findUserIdByEmail(em, email);
    }

    private Long insertTeam(String name, String slug) {
        em.createNativeQuery(
                        "INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, "
                                + "created_at, updated_at) "
                                + "VALUES (:name, 'PUBLIC', 1, 0, 0, :slug, NOW(), NOW())")
                .setParameter("name", name).setParameter("slug", slug).executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM teams WHERE slug = :slug")
                .setParameter("slug", slug).getSingleResult()).longValue();
    }
}
