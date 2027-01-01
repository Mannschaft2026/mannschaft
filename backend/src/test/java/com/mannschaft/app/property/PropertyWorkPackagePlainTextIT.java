package com.mannschaft.app.property;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.RoleSeedSupport;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * 物件履歴パッケージの題名・説明・経緯を平文のまま扱う契約（CMP-261229-1251 / CMP-261228-0834、F09.13 §6.6）。
 *
 * <p>AC-5（事故起点の自動生成）は {@code IncidentConfirmPackageIsolationIT}、AC-8（既存データの復元）は
 * {@code FlywayExistingDataPropertyWorkPackagePlainTextMigrationTest} が受け持つ。</p>
 *
 * <p>更新の書き込みはコミット時に流れるため、テスト側ではトランザクションを張らず、実際にコミットさせて確かめる。
 * Security フィルタは基底の設定どおり有効のまま通す。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("物件履歴パッケージ: 題名・説明・経緯を平文のまま扱う")
class PropertyWorkPackagePlainTextIT extends AbstractMySqlIntegrationTest {

    private static final List<String> TEXT_FIELDS = List.of("title", "description", "incidentNarrative");

    /** 記号・実体参照に見える文字列・タグに見える文字列・改行・タブ・連続空白・NBSP・サロゲートペア。 */
    private static final String SYMBOLS =
            "C & D < E > F \"q\" 'a' &amp; <b>x</b>\n二行目\r\n\t字下げ  空白2つ\u00a0NBSP 😀";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private PlatformTransactionManager txManager;

    @PersistenceContext
    private EntityManager em;

    private TransactionTemplate tx;
    private Long adminId;
    private Long memberId;
    private Long otherAdminId;
    private Long teamId;
    private Long otherTeamId;

    @BeforeEach
    void setUp() {
        tx = new TransactionTemplate(txManager);
        tx.executeWithoutResult(s -> {
            RoleSeedSupport.ensureCanonical(em, "ADMIN");
            long n = System.nanoTime();
            teamId = TeamOrgFixtureHelper.insertTeam(em, "物件平文チーム", "pwp-a-" + n);
            otherTeamId = TeamOrgFixtureHelper.insertTeam(em, "物件平文他チーム", "pwp-b-" + n);
            adminId = insertUser("pwp-admin-" + n + "@example.com");
            memberId = insertUser("pwp-member-" + n + "@example.com");
            otherAdminId = insertUser("pwp-other-" + n + "@example.com");
            MembershipTestHelper.insertMembership(em, adminId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, adminId, "ADMIN", teamId, null);
            MembershipTestHelper.insertMembership(em, memberId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
            MembershipTestHelper.insertMembership(em, otherAdminId, ScopeType.TEAM, otherTeamId, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, otherAdminId, "ADMIN", otherTeamId, null);
        });
    }

    @AfterEach
    void cleanUp() {
        tx.executeWithoutResult(s -> {
            for (Long id : List.of(teamId, otherTeamId)) {
                delete("DELETE FROM audit_logs WHERE team_id = :id", id);
                delete("DELETE FROM property_work_packages WHERE scope_id = :id AND scope_type = 'TEAM'", id);
            }
            for (Long id : List.of(adminId, memberId, otherAdminId)) {
                delete("DELETE FROM timeline_posts WHERE user_id = :id", id);
                delete("DELETE FROM user_roles WHERE user_id = :id", id);
                delete("DELETE FROM memberships WHERE user_id = :id", id);
                delete("DELETE FROM users WHERE id = :id", id);
            }
            delete("DELETE FROM teams WHERE id = :id", teamId);
            delete("DELETE FROM teams WHERE id = :id", otherTeamId);
        });
    }

    // ── AC-1 入力と完全一致 ─────────────────────────────────

    @Test
    @DisplayName("AC-1: 作成した記号・改行・空白が、DB と GET 応答で入力と完全一致する")
    void 作成した文字がそのまま残る() throws Exception {
        Long id = createdId(create(allTexts(SYMBOLS)));

        assertTexts(id, SYMBOLS);
    }

    @Test
    @DisplayName("AC-1: 更新した記号・改行・空白が、DB と GET 応答で入力と完全一致する")
    void 更新した文字がそのまま残る() throws Exception {
        Long id = createdId(create(allTexts("元の値")));

        assertThat(update(id, allTexts(SYMBOLS)).getStatus()).isEqualTo(200);

        assertTexts(id, SYMBOLS);
    }

    // ── AC-2 上限は入力した文字数で数える ─────────────────────────

    static Stream<Arguments> withinLimit() {
        return Stream.of(
                Arguments.of("題名 あ196字＋&", "title", "あ".repeat(196) + "&"),
                Arguments.of("題名 & 200字", "title", "&".repeat(200)),
                Arguments.of("説明 あ 10,000字", "description", "あ".repeat(10_000)),
                Arguments.of("説明 & 10,000字", "description", "&".repeat(10_000)),
                Arguments.of("説明 <a> の繰り返し 9,999字", "description", "<a>".repeat(3_333)),
                Arguments.of("経緯 & 5,000字", "incidentNarrative", "&".repeat(5_000)));
    }

    static Stream<Arguments> overLimit() {
        return Stream.of(
                Arguments.of("題名 あ 201字", "title", "あ".repeat(201)),
                Arguments.of("題名 & 201字", "title", "&".repeat(201)),
                Arguments.of("説明 あ 10,001字", "description", "あ".repeat(10_001)),
                Arguments.of("経緯 あ 5,001字", "incidentNarrative", "あ".repeat(5_001)));
    }

    @ParameterizedTest(name = "AC-2: 作成・更新 {0} は通る")
    @MethodSource("withinLimit")
    void 上限ちょうどまでは通る(String label, String field, String value) throws Exception {
        Long id = createdId(create(Map.of(field, value)));
        assertThat(stored(id, field)).isEqualTo(value);

        Long updated = createdId(create(allTexts("元の値")));
        assertThat(update(updated, Map.of(field, value)).getStatus()).isEqualTo(200);
        assertThat(stored(updated, field)).isEqualTo(value);
    }

    @ParameterizedTest(name = "AC-2: 作成 {0} は 400 で行が増えない")
    @MethodSource("overLimit")
    void 上限を超える作成は入力エラー(String label, String field, String value) throws Exception {
        assertPropertyInputError(create(Map.of(field, value)), field);

        assertThat(packageCount(teamId)).isZero();
    }

    @ParameterizedTest(name = "AC-2: 更新 {0} は 400 で元の値が残る")
    @MethodSource("overLimit")
    void 上限を超える更新は入力エラー(String label, String field, String value) throws Exception {
        Long id = createdId(create(allTexts("元の値")));

        assertPropertyInputError(update(id, Map.of(field, value)), field);

        assertTexts(id, "元の値");
    }

    // ── AC-3 見える文字の無い題名 ─────────────────────────────

    @ParameterizedTest(name = "AC-3: 題名「{0}」は作成・更新とも 400")
    @ValueSource(strings = {"<b></b>", "   ", "\u3000", "<!-- x -->", "<script></script>",
            "<br/>", "<div class=\"a>b\"> </div>"})
    void 見える文字の無い題名は保存しない(String title) throws Exception {
        assertPropertyInputError(create(Map.of("title", title)), "title");
        assertThat(packageCount(teamId)).isZero();

        Long id = createdId(create(allTexts("元の値")));
        assertPropertyInputError(update(id, Map.of("title", title)), "title");
        assertTexts(id, "元の値");
    }

    @Test
    @DisplayName("AC-3: 題名が null の作成は 400 で行が増えない")
    void 題名がnullの作成は入力エラー() throws Exception {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("title", null);

        MockHttpServletResponse response = create(fields);

        assertThat(response.getStatus()).isEqualTo(400);
        assertThat(errorCode(response)).isEqualTo("COMMON_001");
        assertThat(errorFields(response)).containsExactly("title");
        assertThat(packageCount(teamId)).isZero();
    }

    @ParameterizedTest(name = "AC-3: 題名「{0}」は作成・更新とも通る")
    @ValueSource(strings = {"<A棟>", "<B1F>", "<3", "a < b", "<A棟 外壁塗装", "<B1F", "</A棟>", "<!重要>",
            "&nbsp;", "&#32;", "<script>1</script>"})
    void 山括弧を含む題名はそのまま保存する(String title) throws Exception {
        Long created = createdId(create(Map.of("title", title)));
        assertThat(stored(created, "title")).isEqualTo(title);

        Long id = createdId(create(allTexts("元の値")));
        assertThat(update(id, Map.of("title", title)).getStatus()).isEqualTo(200);
        assertThat(stored(id, "title")).isEqualTo(title);
    }

    // ── AC-4 触っていない項目は検査しない ──────────────────────────

    /** 今の入力検査を通らないが、すでに保存されている値。 */
    static Stream<Arguments> legacyValues() {
        return Stream.of(
                Arguments.of("経緯 5,001字", "incidentNarrative", "あ".repeat(5_001)),
                Arguments.of("経緯 65,535バイト", "incidentNarrative", "あ".repeat(21_844) + "&&&"),
                Arguments.of("説明 10,001字", "description", "&".repeat(10_001)),
                Arguments.of("題名 絵文字200個", "title", "😀".repeat(200)),
                Arguments.of("題名 <b></b>", "title", "<b></b>"));
    }

    @ParameterizedTest(name = "AC-4: {0} の行は、別の項目だけ変えて再送すると 200 で値が変わらない")
    @MethodSource("legacyValues")
    void 触っていない項目は検査しない(String label, String field, String value) throws Exception {
        Long id = insertPackage(Map.of(field, value));
        Map<String, Object> body = storedTexts(id);
        String changed = "description".equals(field) ? "incidentNarrative" : "description";
        body.put(changed, "書き直した A & B");
        body.put("category", "給排水");

        assertThat(update(id, body).getStatus()).isEqualTo(200);

        for (String f : TEXT_FIELDS) {
            assertThat(stored(id, f)).as(f).isEqualTo(body.get(f));
        }
        assertThat(stored(id, "category")).isEqualTo("給排水");
    }

    static Stream<Arguments> changedOverLimit() {
        return Stream.of(
                Arguments.of("経緯", "incidentNarrative", "あ".repeat(6_000), "あ".repeat(5_001)),
                Arguments.of("説明", "description", "&".repeat(10_002), "&".repeat(10_001)),
                Arguments.of("題名", "title", "😀".repeat(200), "あ".repeat(201)));
    }

    @ParameterizedTest(name = "AC-4: 上限を超えて保存済みの{0}も、値を変えて上限を超えていれば 400")
    @MethodSource("changedOverLimit")
    void 変えた値は検査する(String label, String field, String before, String after) throws Exception {
        Long id = insertPackage(Map.of(field, before));
        Map<String, Object> body = storedTexts(id);
        body.put(field, after);
        body.put("category", "給排水");

        assertPropertyInputError(update(id, body), field);

        assertThat(stored(id, field)).isEqualTo(before);
        assertThat(stored(id, "category")).isNull();
    }

    // ── AC-6 XML 1.0 で使えない文字 ────────────────────────────

    /**
     * 除く文字（NUL・U+001F・U+FFFE・U+FFFF・孤立サロゲート上位／下位）、LF に置き換える文字（垂直タブ・改ページ。
     * Word の段落内改行は U+000B で貼り付けられる）、残す文字（タブ・LF・CR・絵文字）。
     */
    private static final String WITH_CONTROLS =
            "水\u000b漏\u0000れ\u000cて\u001f\uFFFE\uFFFF\t\n\r😀\uD83D-\uDE00終";
    private static final String CONTROLS_REMOVED = "水\n漏れ\nて\t\n\r😀-終";

    @Test
    @DisplayName("AC-6: 使えない制御文字を除き（垂直タブ・改ページは LF）保存し、単票 PDF と一覧 PDF を作れる")
    void 制御文字を除いて保存しPDFを作れる() throws Exception {
        Long id = createdId(create(allTexts(WITH_CONTROLS)));

        assertTexts(id, CONTROLS_REMOVED);
        assertThat(pdfText(export(singlePath(id), "pdf"))).contains("漏れて");
        assertThat(pdfText(export(listPath(), "pdf"))).contains("漏れて");
    }

    @Test
    @DisplayName("AC-6: 更新でも使えない制御文字を除き、垂直タブ・改ページは LF にする")
    void 更新でも制御文字を除く() throws Exception {
        Long id = createdId(create(allTexts("元の値")));

        assertThat(update(id, allTexts(WITH_CONTROLS)).getStatus()).isEqualTo(200);

        assertTexts(id, CONTROLS_REMOVED);
    }

    @Test
    @DisplayName("AC-6: 垂直タブ・改ページで区切った説明は、PDF で別の行になる")
    void 垂直タブで区切った説明はPDFで改行される() throws Exception {
        Long id = createdId(create(Map.of("description", "一行目\u000b二行目\u000c三行目")));

        assertThat(stored(id, "description")).isEqualTo("一行目\n二行目\n三行目");
        try (PDDocument document = Loader.loadPDF(export(singlePath(id), "pdf"))) {
            assertThat(new PDFTextStripper().getText(document).lines().map(String::strip))
                    .contains("一行目", "二行目", "三行目");
        }
    }

    static Stream<Arguments> controlOnlyTitles() {
        return Stream.of(
                Arguments.of("U+000B", "\u000b"),
                Arguments.of("U+000C", "\u000c"),
                Arguments.of("U+FFFE U+FFFF", "\uFFFE\uFFFF"),
                Arguments.of("孤立サロゲート", "\uD83D"),
                Arguments.of("空白と U+0001", " \u0001 "));
    }

    @ParameterizedTest(name = "AC-6: 制御文字を除くと空になる題名（{0}）は 400")
    @MethodSource("controlOnlyTitles")
    void 制御文字だけの題名は保存しない(String label, String title) throws Exception {
        assertPropertyInputError(create(Map.of("title", title)), "title");
        assertThat(packageCount(teamId)).isZero();

        Long id = createdId(create(allTexts("元の値")));
        assertPropertyInputError(update(id, Map.of("title", title)), "title");
        assertTexts(id, "元の値");
    }

    // ── AC-7 書き出し ───────────────────────────────────

    @Test
    @DisplayName("AC-7: 単票・一覧の PDF と Excel に記号がそのままの文字で出る")
    void 書き出しに記号がそのまま出る() throws Exception {
        Long id = createdId(create(Map.of(
                "title", "題 C & D <E>",
                "description", "説明 C & D <E>",
                "incidentNarrative", "経緯 C & D <E>")));

        assertThat(pdfText(export(singlePath(id), "pdf")))
                .contains("題C&D<E>", "説明C&D<E>", "経緯C&D<E>").doesNotContain("&amp;", "&lt;", "&gt;");
        assertThat(pdfText(export(listPath(), "pdf")))
                .contains("題C&D<E>").doesNotContain("&amp;", "&lt;", "&gt;");
        assertThat(excelTitle(export(singlePath(id), "xlsx"))).isEqualTo("題 C & D <E>");
        assertThat(excelTitle(export(listPath(), "xlsx"))).isEqualTo("題 C & D <E>");
    }

    // ── AC-9 権限 ─────────────────────────────────────

    @Test
    @DisplayName("AC-9: 他チームの ADMIN と権限の無い MEMBER の作成は 403 で行が増えない")
    void 権限の無い作成は拒否する() throws Exception {
        for (Long userId : List.of(otherAdminId, memberId)) {
            MockHttpServletResponse response =
                    send(post("/api/v1/teams/{t}/property-history", teamId), userId, allTexts(SYMBOLS));
            assertThat(response.getStatus()).isEqualTo(403);
            assertThat(errorCode(response)).isEqualTo("COMMON_002");
        }
        assertThat(packageCount(teamId)).isZero();
    }

    @Test
    @DisplayName("AC-9: 他チームの ADMIN と権限の無い MEMBER の更新は拒否され、値が変わらない")
    void 権限の無い更新は拒否する() throws Exception {
        Long id = createdId(create(allTexts("元の値")));

        for (Long userId : List.of(otherAdminId, memberId)) {
            MockHttpServletResponse response = send(
                    put("/api/v1/teams/{t}/property-history/{id}", teamId, id), userId, allTexts(SYMBOLS));
            assertThat(response.getStatus()).isEqualTo(403);
            assertThat(errorCode(response)).isEqualTo("COMMON_002");
        }
        // 自分のチームの URL に他チームの ID を差し込む
        MockHttpServletResponse crossTenant = send(
                put("/api/v1/teams/{t}/property-history/{id}", otherTeamId, id), otherAdminId, allTexts(SYMBOLS));
        assertThat(crossTenant.getStatus()).isEqualTo(404);
        assertThat(errorCode(crossTenant)).isEqualTo("PROPERTY_001");

        assertTexts(id, "元の値");
    }

    // ── 補助 ────────────────────────────────────────

    private static Map<String, Object> allTexts(String value) {
        Map<String, Object> texts = new LinkedHashMap<>();
        TEXT_FIELDS.forEach(f -> texts.put(f, value));
        return texts;
    }

    private void assertTexts(Long id, String expected) throws Exception {
        MockHttpServletResponse response = mockMvc.perform(
                get("/api/v1/teams/{t}/property-history/{id}", teamId, id)
                        .with(authentication(auth(adminId)))).andReturn().getResponse();
        assertThat(response.getStatus()).isEqualTo(200);
        JsonNode data = json(response).at("/data");
        for (String field : TEXT_FIELDS) {
            assertThat(stored(id, field)).as("DB " + field).isEqualTo(expected);
            assertThat(data.path(field).asText()).as("GET " + field).isEqualTo(expected);
        }
    }

    private void assertPropertyInputError(MockHttpServletResponse response, String field) throws Exception {
        assertThat(response.getStatus()).isEqualTo(400);
        assertThat(errorCode(response)).isEqualTo("PROPERTY_004");
        assertThat(errorFields(response)).containsExactly(field);
    }

    private List<String> errorFields(MockHttpServletResponse response) throws Exception {
        return json(response).at("/error/fieldErrors").findValuesAsText("field");
    }

    private JsonNode json(MockHttpServletResponse response) throws Exception {
        return objectMapper.readTree(response.getContentAsString(StandardCharsets.UTF_8));
    }

    private String errorCode(MockHttpServletResponse response) throws Exception {
        return json(response).at("/error/code").asText();
    }

    private MockHttpServletResponse create(Map<String, Object> fields) throws Exception {
        return send(post("/api/v1/teams/{t}/property-history", teamId), adminId, fields);
    }

    private MockHttpServletResponse update(Long id, Map<String, Object> fields) throws Exception {
        return send(put("/api/v1/teams/{t}/property-history/{id}", teamId, id), adminId, fields);
    }

    private MockHttpServletResponse send(MockHttpServletRequestBuilder request, Long userId,
                                         Map<String, Object> fields) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("workType", "RENOVATION");
        body.put("title", "外壁塗装");
        body.put("isDisclosable", true);
        body.put("visibility", "MEMBERS_MASKED");
        body.put("version", 0);
        body.putAll(fields);
        // 孤立サロゲートを UTF-8 へ変換すると「?」に化けるため、JSON のエスケープ表記で送る
        String content = objectMapper.writer()
                .with(JsonGenerator.Feature.ESCAPE_NON_ASCII).writeValueAsString(body);
        return mockMvc.perform(request.with(authentication(auth(userId)))
                .contentType(MediaType.APPLICATION_JSON).content(content)).andReturn().getResponse();
    }

    private static UsernamePasswordAuthenticationToken auth(Long userId) {
        return new UsernamePasswordAuthenticationToken(userId.toString(), null, List.of());
    }

    private Long createdId(MockHttpServletResponse response) throws Exception {
        assertThat(response.getStatus()).isEqualTo(201);
        return json(response).at("/data/id").asLong();
    }

    private String singlePath(Long id) {
        return "/api/v1/teams/" + teamId + "/property-history/" + id + "/export";
    }

    private String listPath() {
        return "/api/v1/teams/" + teamId + "/property-history/export";
    }

    private byte[] export(String path, String format) throws Exception {
        MockHttpServletResponse response = mockMvc.perform(post(path).param("format", format)
                .with(authentication(auth(adminId)))).andReturn().getResponse();
        assertThat(response.getStatus()).as(path + " " + format).isEqualTo(200);
        return response.getContentAsByteArray();
    }

    /** PDF の折り返し・字間で入る空白を除いた本文。 */
    private static String pdfText(byte[] pdf) throws Exception {
        try (PDDocument document = Loader.loadPDF(pdf)) {
            return new PDFTextStripper().getText(document).replaceAll("[\\s\\u00a0]+", "");
        }
    }

    private static String excelTitle(byte[] xlsx) throws Exception {
        try (Workbook workbook = new XSSFWorkbook(new ByteArrayInputStream(xlsx))) {
            var sheet = workbook.getSheet("履歴一覧");
            for (var cell : sheet.getRow(0)) {
                if ("タイトル".equals(cell.getStringCellValue())) {
                    return sheet.getRow(1).getCell(cell.getColumnIndex()).getStringCellValue();
                }
            }
            throw new AssertionError("履歴一覧シートにタイトル列が無い");
        }
    }

    private Object stored(Long id, String field) {
        String column = "incidentNarrative".equals(field) ? "incident_narrative" : field;
        return tx.execute(s -> em.createNativeQuery(
                        "SELECT " + column + " FROM property_work_packages WHERE id = :id")
                .setParameter("id", id).getSingleResult());
    }

    private Map<String, Object> storedTexts(Long id) {
        Map<String, Object> texts = new LinkedHashMap<>();
        TEXT_FIELDS.forEach(f -> texts.put(f, stored(id, f)));
        return texts;
    }

    private long packageCount(Long scopeId) {
        return tx.execute(s -> ((Number) em.createNativeQuery("SELECT COUNT(*) FROM property_work_packages "
                        + "WHERE scope_type = 'TEAM' AND scope_id = :id")
                .setParameter("id", scopeId).getSingleResult()).longValue());
    }

    /** 今の API では作れない既存データを直接用意する。 */
    private Long insertPackage(Map<String, Object> texts) {
        return tx.execute(s -> {
            em.createNativeQuery("INSERT INTO property_work_packages (scope_type, scope_id, work_type, title, "
                            + "description, incident_narrative, currency, is_disclosable, visibility, status, "
                            + "attachment_count, comment_count, created_by, version, created_at, updated_at) "
                            + "VALUES ('TEAM', :scopeId, 'RENOVATION', :title, :description, :narrative, 'JPY', 1, "
                            + "'MEMBERS_MASKED', 'PLANNED', 0, 0, :userId, 0, NOW(), NOW())")
                    .setParameter("scopeId", teamId)
                    .setParameter("title", texts.getOrDefault("title", "既存の題名"))
                    .setParameter("description", texts.getOrDefault("description", "既存の説明"))
                    .setParameter("narrative", texts.getOrDefault("incidentNarrative", "既存の経緯"))
                    .setParameter("userId", adminId).executeUpdate();
            return ((Number) em.createNativeQuery("SELECT LAST_INSERT_ID()").getSingleResult()).longValue();
        });
    }

    private void delete(String sql, Long id) {
        em.createNativeQuery(sql).setParameter("id", id).executeUpdate();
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
                                + "VALUES (:email, :emailLookup, '物件平文', 'テスト', '物件平文テスト', 'ACTIVE', "
                                + "1, 1, 1, 'NOBODY', 'ANYONE', 1, 'ja', 'Asia/Tokyo', 0, 'PUBLIC', "
                                + "1, 0, NOW(), NOW())")
                .setParameter("email", emailColumns.ciphertext())
                .setParameter("emailLookup", emailColumns.lookup())
                .executeUpdate();
        return MembershipTestHelper.findUserIdByEmail(em, email);
    }
}
