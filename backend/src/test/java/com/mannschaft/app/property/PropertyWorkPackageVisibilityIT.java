package com.mannschaft.app.property;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.property.entity.PropertyWorkDocumentEntity;
import com.mannschaft.app.property.entity.PropertyWorkPackageEntity;
import com.mannschaft.app.property.entity.VendorEntity;
import com.mannschaft.app.property.repository.PropertyWorkDocumentRepository;
import com.mannschaft.app.property.repository.PropertyWorkPackageRepository;
import com.mannschaft.app.property.repository.VendorRepository;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.scopecontent.ScopeContentFixture;
import com.mannschaft.app.support.test.scopecontent.ScopeContentFixture.Actor;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

/**
 * CMP-261228-0832: 物件履歴パッケージの公開範囲（F09.13 §5.5 の表）を全経路で固定する認可 IT（AC-1〜AC-10）。
 *
 * <p>実 Security フィルタ・実 Service・実 MySQL を通し、自前の Bean は mock しない。サポーターは親チームの門を通る
 * 公開チーム（{@code SUPPORTERS_AND_ABOVE}）で試す。非公開チームの門は {@code PropertyScopeContentAccessMatrixIT} が固定する。</p>
 */
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261228-0832 物件履歴パッケージの公開範囲 IT（AC-1〜AC-10）")
class PropertyWorkPackageVisibilityIT extends AbstractMySqlIntegrationTest {

    private static final long ABSENT_ID = 999_999_999L;
    private static final String TITLE = "秘匿件名0832";
    private static final String DESCRIPTION = "秘匿説明0832";
    private static final String NARRATIVE = "秘匿経緯0832";
    private static final String CATEGORY = "秘匿分類0832";
    private static final String VENDOR_NAME = "秘匿業者0832";
    private static final String VENDOR_PHONE = "03-0832-0832";
    private static final String VENDOR_EMAIL = "vendor0832@example.com";
    private static final String MASK = "●●●";
    private static final LocalDate PLANNED_FROM = LocalDate.of(2026, 4, 1);
    private static final LocalDate PLANNED_TO = LocalDate.of(2026, 6, 30);

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private PropertyWorkPackageRepository packageRepository;
    @Autowired private PropertyWorkDocumentRepository documentRepository;
    @Autowired private VendorRepository vendorRepository;
    @PersistenceContext private EntityManager em;

    private ScopeContentFixture fx;
    private Scope team;
    private Scope organization;

    /** 試験対象のスコープ（URL の部品と DB の値の組）。 */
    private record Scope(String path, String type, Long id) {}

    /** 応答のうち利用者に見える部分。エラー本文には要求ごとに揺れる項目が無いので、本文をそのまま比べる。 */
    private record Reply(int status, String contentType, String body) {
        static Reply of(MockHttpServletResponse response) {
            return new Reply(response.getStatus(), response.getContentType(),
                    new String(response.getContentAsByteArray(), StandardCharsets.UTF_8));
        }
    }

    @BeforeEach
    void setUp() {
        fx = ScopeContentFixture.create(em);
        ScopeContentFixture.setTeamVisibility(em, fx.teamId, "SUPPORTERS_AND_ABOVE");
        // 同じ 4 人を組織側にも同じロールで置く（組織の代表の組み合わせ用）
        for (Actor actor : List.of(Actor.ADMIN, Actor.DEPUTY_ADMIN, Actor.MEMBER)) {
            MembershipTestHelper.insertMembership(em, fx.user(actor), ScopeType.ORGANIZATION, fx.parentOrgId,
                    RoleKind.MEMBER);
        }
        MembershipTestHelper.insertMembership(em, fx.user(Actor.SUPPORTER), ScopeType.ORGANIZATION, fx.parentOrgId,
                RoleKind.SUPPORTER);
        MembershipTestHelper.insertUserRole(em, fx.user(Actor.ADMIN), "ADMIN", null, fx.parentOrgId);
        MembershipTestHelper.insertUserRole(em, fx.user(Actor.DEPUTY_ADMIN), "DEPUTY_ADMIN", null, fx.parentOrgId);
        team = new Scope("teams", "TEAM", fx.teamId);
        organization = new Scope("organizations", "ORGANIZATION", fx.parentOrgId);
        em.flush();
        em.clear();
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-1・AC-2 詳細
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("AC-1・AC-2 詳細")
    class Detail {

        @ParameterizedTest(name = "{0} × {1} → {2}")
        @CsvSource({
                "ADMINS_ONLY,    ADMIN,        200",
                "ADMINS_ONLY,    DEPUTY_ADMIN, 200",
                "ADMINS_ONLY,    MEMBER,       404",
                "ADMINS_ONLY,    SUPPORTER,    404",
                "MEMBERS_ONLY,   ADMIN,        200",
                "MEMBERS_ONLY,   DEPUTY_ADMIN, 200",
                "MEMBERS_ONLY,   MEMBER,       200",
                "MEMBERS_ONLY,   SUPPORTER,    404",
                "MEMBERS_MASKED, ADMIN,        200",
                "MEMBERS_MASKED, DEPUTY_ADMIN, 200",
                "MEMBERS_MASKED, MEMBER,       200",
                "MEMBERS_MASKED, SUPPORTER,    404",
                "PUBLIC_MASKED,  ADMIN,        200",
                "PUBLIC_MASKED,  DEPUTY_ADMIN, 200",
                "PUBLIC_MASKED,  MEMBER,       200",
                "PUBLIC_MASKED,  SUPPORTER,    200"})
        @DisplayName("AC-1 チームの詳細は §5.5 の表どおり")
        void AC1_チームの詳細は表どおり(WorkPackageVisibility visibility, Actor actor, int expected) throws Exception {
            assertDetail(team, visibility, actor, expected);
        }

        @ParameterizedTest(name = "{0} × {1} → {2}")
        @CsvSource({
                "ADMINS_ONLY,    ADMIN,        200",
                "ADMINS_ONLY,    DEPUTY_ADMIN, 200",
                "ADMINS_ONLY,    MEMBER,       404",
                "MEMBERS_ONLY,   MEMBER,       200",
                "MEMBERS_MASKED, SUPPORTER,    404",
                "PUBLIC_MASKED,  SUPPORTER,    200"})
        @DisplayName("AC-1 組織の詳細も §5.5 の表どおり（代表の組み合わせ）")
        void AC1_組織の詳細も表どおり(WorkPackageVisibility visibility, Actor actor, int expected) throws Exception {
            assertDetail(organization, visibility, actor, expected);
        }

        private void assertDetail(Scope scope, WorkPackageVisibility visibility, Actor actor, int expected)
                throws Exception {
            Long id = secret(scope, visibility);

            Reply reply = call(actor, HttpMethod.GET, url(scope, "/" + id), null);

            assertThat(reply.status()).as(reply.body()).isEqualTo(expected);
            JsonNode json = objectMapper.readTree(reply.body());
            if (expected == 200) {
                assertThat(json.path("data").path("id").asLong()).isEqualTo(id);
                assertThat(json.path("data").path("title").asText()).isEqualTo(TITLE);
            } else {
                assertThat(json.path("error").path("code").asText()).isEqualTo("PROPERTY_001");
            }
        }

        @ParameterizedTest(name = "{0} × {1}")
        @CsvSource({"ADMINS_ONLY, MEMBER", "ADMINS_ONLY, SUPPORTER", "MEMBERS_ONLY, SUPPORTER",
                "MEMBERS_MASKED, SUPPORTER"})
        @DisplayName("AC-2 不可視の詳細は存在しない ID と同一の応答で、中身を含まない")
        void AC2_不可視の詳細は不在と同一(WorkPackageVisibility visibility, Actor actor) throws Exception {
            Long id = secret(team, visibility);

            Reply hidden = call(actor, HttpMethod.GET, url(team, "/" + id), null);
            Reply absent = call(actor, HttpMethod.GET, url(team, "/" + ABSENT_ID), null);

            assertThat(absent.status()).isEqualTo(404);
            assertThat(hidden).isEqualTo(absent);
            assertThat(hidden.body()).doesNotContain(TITLE, DESCRIPTION, NARRATIVE, CATEGORY, VENDOR_NAME);
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-3・AC-4・AC-5 一覧
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("AC-3〜AC-5 一覧")
    class ListPackages {

        /** 見えるものと見えないものを交互に置き、別チームと論理削除済みも混ぜる。 */
        private Map<Long, WorkPackageVisibility> seedMixed(Scope scope) {
            Map<Long, WorkPackageVisibility> seeded = new LinkedHashMap<>();
            for (WorkPackageVisibility v : List.of(
                    WorkPackageVisibility.ADMINS_ONLY, WorkPackageVisibility.PUBLIC_MASKED,
                    WorkPackageVisibility.MEMBERS_ONLY, WorkPackageVisibility.ADMINS_ONLY,
                    WorkPackageVisibility.MEMBERS_MASKED, WorkPackageVisibility.ADMINS_ONLY,
                    WorkPackageVisibility.PUBLIC_MASKED, WorkPackageVisibility.MEMBERS_ONLY,
                    WorkPackageVisibility.ADMINS_ONLY, WorkPackageVisibility.PUBLIC_MASKED,
                    WorkPackageVisibility.MEMBERS_ONLY)) {
                seeded.put(save(base(scope, v)), v);
            }
            save(base(new Scope("teams", "TEAM", fx.otherTeamId), WorkPackageVisibility.PUBLIC_MASKED));
            PropertyWorkPackageEntity deleted = base(scope, WorkPackageVisibility.PUBLIC_MASKED).build();
            deleted.softDelete();
            packageRepository.saveAndFlush(deleted);
            em.clear();
            return seeded;
        }

        private List<Long> visibleIds(Map<Long, WorkPackageVisibility> seeded, Actor actor) {
            return seeded.entrySet().stream().filter(e -> visibleTo(actor).contains(e.getValue()))
                    .map(Map.Entry::getKey).toList();
        }

        @ParameterizedTest(name = "{0} は {1} 件")
        @CsvSource({"ADMIN, 11, 3", "DEPUTY_ADMIN, 11, 3", "MEMBER, 7, 2", "SUPPORTER, 3, 1"})
        @DisplayName("AC-3 チームの一覧は可視のものだけを返し、total と totalPages も可視の件数")
        void AC3_チームの一覧は可視だけ(Actor actor, int total, int totalPages) throws Exception {
            assertList(team, actor, total, totalPages);
        }

        @ParameterizedTest(name = "{0} は {1} 件")
        @CsvSource({"ADMIN, 11, 3", "MEMBER, 7, 2", "SUPPORTER, 3, 1"})
        @DisplayName("AC-3 組織の一覧も可視のものだけを返し、件数も可視の件数")
        void AC3_組織の一覧も可視だけ(Actor actor, int total, int totalPages) throws Exception {
            assertList(organization, actor, total, totalPages);
        }

        private void assertList(Scope scope, Actor actor, int total, int totalPages) throws Exception {
            List<Long> expected = visibleIds(seedMixed(scope), actor);
            assertThat(expected).as("試験データの前提").hasSize(total);

            JsonNode all = getJson(actor, url(scope, "?size=100"));
            assertThat(ids(all)).containsExactlyElementsOf(expected);
            assertThat(all.path("meta").path("total").asInt()).isEqualTo(total);

            JsonNode first = getJson(actor, url(scope, "?size=5"));
            assertThat(first.path("meta").path("total").asInt()).isEqualTo(total);
            assertThat(first.path("meta").path("totalPages").asInt()).isEqualTo(totalPages);
        }

        @ParameterizedTest(name = "{0} size={1}")
        @CsvSource({"MEMBER, 1", "MEMBER, 3", "MEMBER, 7", "SUPPORTER, 1", "SUPPORTER, 2", "ADMIN, 4"})
        @DisplayName("AC-4 ページが欠けず、全ページをめくると可視のものが id 昇順でちょうど1回ずつ出る")
        void AC4_全ページで重複も欠落もない(Actor actor, int size) throws Exception {
            List<Long> expected = visibleIds(seedMixed(team), actor);
            int totalPages = (expected.size() + size - 1) / size;

            List<Long> collected = new ArrayList<>();
            for (int page = 0; page < totalPages; page++) {
                JsonNode json = getJson(actor, url(team, "?size=" + size + "&page=" + page));
                List<Long> pageIds = ids(json);
                assertThat(pageIds).as("page=%d の件数", page)
                        .hasSize(Math.min(size, expected.size() - page * size));
                assertThat(json.path("meta").path("total").asInt()).isEqualTo(expected.size());
                assertThat(json.path("meta").path("totalPages").asInt()).isEqualTo(totalPages);
                collected.addAll(pageIds);
            }
            assertThat(collected).containsExactlyElementsOf(expected);

            JsonNode beyond = getJson(actor, url(team, "?size=" + size + "&page=" + totalPages));
            assertThat(ids(beyond)).isEmpty();
            assertThat(beyond.path("meta").path("total").asInt()).isEqualTo(expected.size());
        }

        @ParameterizedTest(name = "{0}")
        @EnumSource(value = Actor.class, names = {"MEMBER", "SUPPORTER"})
        @DisplayName("AC-4 可視が0件なら 200・data 空・total 0")
        void AC4_可視0件は空(Actor actor) throws Exception {
            save(base(team, WorkPackageVisibility.ADMINS_ONLY));
            save(base(team, WorkPackageVisibility.ADMINS_ONLY));

            assertThatIsEmptyPage(getJson(actor, url(team, "")));
        }

        @Test
        @DisplayName("AC-4 パッケージが1件も無いときも 200・data 空・total 0")
        void AC4_0件は空() throws Exception {
            assertThatIsEmptyPage(getJson(Actor.MEMBER, url(team, "")));
        }

        private void assertThatIsEmptyPage(JsonNode json) {
            assertThat(json.path("data").isArray()).isTrue();
            assertThat(json.path("data")).isEmpty();
            assertThat(json.path("meta").path("total").asInt(-1)).isZero();
            assertThat(json.path("meta").path("totalPages").asInt(-1)).isZero();
        }

        /** 件名を記号にした絞り込み用の8件。b・g は一般メンバーに見えない。 */
        private Map<String, Long> seedForFilter() {
            Long v1 = vendor("業者1");
            Long v2 = vendor("業者2");
            filterRow("a", WorkPackageVisibility.MEMBERS_ONLY, WorkPackageStatus.COMPLETED, WorkType.RENOVATION, v1, "2026-04-01");
            filterRow("b", WorkPackageVisibility.ADMINS_ONLY, WorkPackageStatus.COMPLETED, WorkType.RENOVATION, v1, "2026-04-01");
            filterRow("c", WorkPackageVisibility.MEMBERS_MASKED, WorkPackageStatus.COMPLETED, WorkType.REPAIR, v1, "2026-04-30");
            filterRow("d", WorkPackageVisibility.PUBLIC_MASKED, WorkPackageStatus.PLANNED, WorkType.RENOVATION, v2, "2026-05-01");
            filterRow("e", WorkPackageVisibility.MEMBERS_ONLY, WorkPackageStatus.PLANNED, WorkType.RENOVATION, v1, null);
            filterRow("f", WorkPackageVisibility.MEMBERS_ONLY, WorkPackageStatus.COMPLETED, WorkType.RENOVATION, v2, "2026-03-31");
            filterRow("g", WorkPackageVisibility.ADMINS_ONLY, WorkPackageStatus.PLANNED, WorkType.REPAIR, v2, null);
            filterRow("h", WorkPackageVisibility.PUBLIC_MASKED, WorkPackageStatus.COMPLETED, WorkType.RENOVATION, v1, "2026-04-15");
            return Map.of("V1", v1, "V2", v2);
        }

        private void filterRow(String key, WorkPackageVisibility visibility, WorkPackageStatus status, WorkType type,
                               Long vendorId, String actualEnd) {
            save(base(team, visibility).title(key).status(status).workType(type).vendorId(vendorId)
                    .actualEndDate(actualEnd == null ? null : LocalDate.parse(actualEnd)));
        }

        @ParameterizedTest(name = "{0} {1} → [{2}]")
        @CsvSource({
                "MEMBER,    status=COMPLETED,                              a c f h",
                "MEMBER,    status=PLANNED,                                d e",
                "MEMBER,    status=CANCELLED,                              ''",
                "MEMBER,    workType=RENOVATION,                           a d e f h",
                "MEMBER,    workType=REPAIR,                               c",
                "MEMBER,    vendorId=V1,                                   a c e h",
                "MEMBER,    vendorId=V2,                                   d f",
                "MEMBER,    vendorId=999999999,                            ''",
                "MEMBER,    from=2026-04-01,                               a c d h",
                "MEMBER,    to=2026-04-30,                                 a c f h",
                "MEMBER,    from=2026-04-01&to=2026-04-30,                 a c h",
                "MEMBER,    from=2026-04-01&to=2026-04-01,                 a",
                "MEMBER,    from=2026-04-30&to=2026-04-01,                 ''",
                "MEMBER,    status=COMPLETED&workType=RENOVATION,          a f h",
                "MEMBER,    status=PLANNED&vendorId=V2,                    d",
                "MEMBER,    workType=RENOVATION&vendorId=V1,               a e h",
                "MEMBER,    status=COMPLETED&workType=RENOVATION&vendorId=V1&from=2026-04-01&to=2026-04-30, a h",
                "ADMIN,     status=COMPLETED&workType=RENOVATION&vendorId=V1&from=2026-04-01&to=2026-04-30, a b h",
                "SUPPORTER, status=COMPLETED,                              h",
                "SUPPORTER, vendorId=V2&from=2026-05-01,                   d"})
        @DisplayName("AC-5 絞り込みを付けたとき data・total・totalPages が条件に合う可視のものと一致する")
        void AC5_絞り込みと件数が一致(Actor actor, String query, String expectedTitles) throws Exception {
            Map<String, Long> vendors = seedForFilter();
            String resolved = query.replace("V1", String.valueOf(vendors.get("V1")))
                    .replace("V2", String.valueOf(vendors.get("V2")));
            List<String> expected = expectedTitles.isBlank() ? List.of() : Arrays.asList(expectedTitles.split(" "));
            int totalPages = (expected.size() + 1) / 2;

            List<String> collected = new ArrayList<>();
            for (int page = 0; page < Math.max(1, totalPages); page++) {
                JsonNode json = getJson(actor, url(team, "?size=2&page=" + page + "&" + resolved));
                assertThat(json.path("meta").path("total").asInt(-1)).as("total").isEqualTo(expected.size());
                assertThat(json.path("meta").path("totalPages").asInt(-1)).as("totalPages").isEqualTo(totalPages);
                json.path("data").forEach(n -> collected.add(n.path("title").asText()));
            }
            assertThat(collected).containsExactlyElementsOf(expected);
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-6 単票出力
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("AC-6 単票出力")
    class ExportSingle {

        @ParameterizedTest(name = "{0} × {1} format={2}")
        @CsvSource({
                "ADMINS_ONLY,    MEMBER,    pdf", "ADMINS_ONLY,    MEMBER,    xlsx", "ADMINS_ONLY, MEMBER, unknown",
                "ADMINS_ONLY,    SUPPORTER, pdf", "MEMBERS_ONLY,   SUPPORTER, xlsx", "MEMBERS_MASKED, SUPPORTER, pdf"})
        @DisplayName("AC-6 不可視の単票出力は存在しない ID と同一の 404")
        void AC6_不可視は不在と同一(WorkPackageVisibility visibility, Actor actor, String format) throws Exception {
            Long id = secret(team, visibility);

            Reply hidden = call(actor, HttpMethod.POST, url(team, "/" + id + "/export?format=" + format), null);
            Reply absent = call(actor, HttpMethod.POST, url(team, "/" + ABSENT_ID + "/export?format=" + format), null);

            assertThat(absent.status()).isEqualTo(404);
            assertThat(hidden).isEqualTo(absent);
        }

        @ParameterizedTest(name = "{0} × {1} マスク={2}")
        @CsvSource({"ADMINS_ONLY, ADMIN, false", "ADMINS_ONLY, DEPUTY_ADMIN, true", "MEMBERS_ONLY, MEMBER, false",
                "MEMBERS_MASKED, MEMBER, true", "PUBLIC_MASKED, SUPPORTER, true"})
        @DisplayName("AC-6・AC-10 可視の単票出力は従来どおり出て、金額と業者の連絡先のマスクも従来どおり")
        void AC6_可視は従来どおり(WorkPackageVisibility visibility, Actor actor, boolean masked) throws Exception {
            Long id = secret(team, visibility);

            MockHttpServletResponse pdf = send(actor, HttpMethod.POST, url(team, "/" + id + "/export?format=pdf"), null);
            assertThat(pdf.getStatus()).isEqualTo(200);
            assertThat(new String(pdf.getContentAsByteArray(), 0, 4, StandardCharsets.ISO_8859_1)).isEqualTo("%PDF");

            List<List<String>> rows = exportedRows(actor, "/" + id + "/export?format=xlsx");
            assertThat(rows).hasSize(1);
            List<String> row = rows.get(0);
            assertThat(row).contains(TITLE, VENDOR_NAME);
            if (masked) {
                // 電話・メール・見積・契約・実施
                assertThat(row).filteredOn(MASK::equals).hasSize(5);
                assertThat(String.join("|", row)).doesNotContain(VENDOR_PHONE, VENDOR_EMAIL);
            } else {
                assertThat(row).contains(VENDOR_PHONE, VENDOR_EMAIL).doesNotContain(MASK);
            }
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-7 ID の実在の秘匿
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("AC-7 権限の無い人には ID の実在が分からない")
    class IdConcealment {

        /** ID を指定する操作。{id} はパッケージ、{doc} は文書。 */
        private enum Operation {
            DETAIL(HttpMethod.GET, "/{id}"),
            EXPORT(HttpMethod.POST, "/{id}/export?format=pdf"),
            UPDATE(HttpMethod.PUT, "/{id}"),
            CHANGE_STATUS(HttpMethod.PATCH, "/{id}/status"),
            DELETE(HttpMethod.DELETE, "/{id}"),
            ATTACH(HttpMethod.POST, "/{id}/documents"),
            DETACH(HttpMethod.DELETE, "/{id}/documents/{doc}");

            private final HttpMethod method;
            private final String path;

            Operation(HttpMethod method, String path) {
                this.method = method;
                this.path = path;
            }
        }

        private Object bodyOf(Operation operation) {
            return switch (operation) {
                case UPDATE -> packageBody("書き換え", "PUBLIC_MASKED");
                case CHANGE_STATUS -> Map.of("status", "CANCELLED");
                case ATTACH -> Map.of("sharedFileId", 1, "documentKind", "PHOTO");
                default -> null;
            };
        }

        @ParameterizedTest(name = "{0} × {1}")
        @CsvSource({
                "OUTSIDER, DETAIL", "OUTSIDER, EXPORT", "OUTSIDER, UPDATE", "OUTSIDER, CHANGE_STATUS",
                "OUTSIDER, DELETE", "OUTSIDER, ATTACH", "OUTSIDER, DETACH",
                "OTHER_TEAM_MEMBER, DETAIL", "OTHER_TEAM_MEMBER, EXPORT", "OTHER_TEAM_MEMBER, UPDATE",
                "OTHER_TEAM_MEMBER, CHANGE_STATUS", "OTHER_TEAM_MEMBER, DELETE", "OTHER_TEAM_MEMBER, ATTACH",
                "OTHER_TEAM_MEMBER, DETACH",
                "MEMBER, UPDATE", "MEMBER, CHANGE_STATUS", "MEMBER, DELETE", "MEMBER, ATTACH", "MEMBER, DETACH",
                "SUPPORTER, UPDATE", "SUPPORTER, CHANGE_STATUS", "SUPPORTER, DELETE", "SUPPORTER, ATTACH",
                "SUPPORTER, DETACH"})
        @DisplayName("AC-7 実在・不在・別スコープのどの ID でも同じ 403 で、何も変わらない")
        void AC7_実在に関わらず同じ応答(Actor actor, Operation operation) throws Exception {
            Long hidden = secret(team, WorkPackageVisibility.ADMINS_ONLY);
            Long visible = secret(team, WorkPackageVisibility.PUBLIC_MASKED);
            Long elsewhere = save(base(organization, WorkPackageVisibility.PUBLIC_MASKED));
            Long hiddenDoc = document(hidden);
            Long visibleDoc = document(visible);

            Reply absent = operate(actor, operation, ABSENT_ID, ABSENT_ID);

            assertThat(absent.status()).as("不在 ID: %s", absent.body()).isEqualTo(403);
            assertThat(objectMapper.readTree(absent.body()).path("error").path("code").asText())
                    .isEqualTo("COMMON_002");
            assertThat(operate(actor, operation, hidden, hiddenDoc)).as("ADMINS_ONLY の実在 ID").isEqualTo(absent);
            assertThat(operate(actor, operation, visible, visibleDoc)).as("PUBLIC_MASKED の実在 ID").isEqualTo(absent);
            assertThat(operate(actor, operation, elsewhere, ABSENT_ID)).as("別スコープの ID").isEqualTo(absent);

            em.flush();
            em.clear();
            for (Long id : List.of(hidden, visible)) {
                PropertyWorkPackageEntity after = packageRepository.findByIdAndDeletedAtIsNull(id).orElseThrow();
                assertThat(after.getTitle()).isEqualTo(TITLE);
                assertThat(after.getStatus()).isEqualTo(WorkPackageStatus.PLANNED);
                assertThat(documentRepository.countByPackageId(id)).isEqualTo(1);
            }
        }

        @ParameterizedTest(name = "{0}")
        @EnumSource(value = Operation.class, names = {"DETAIL", "EXPORT"})
        @DisplayName("AC-7 チームに居ない SYSTEM_ADMIN にも、読み取りの応答で ID の実在が分からない")
        void AC7_SYSTEM_ADMINの読み取りも実在を漏らさない(Operation operation) throws Exception {
            Long hidden = secret(team, WorkPackageVisibility.ADMINS_ONLY);

            Reply absent = operate(Actor.SYSTEM_ADMIN, operation, ABSENT_ID, ABSENT_ID);

            assertThat(absent.status()).isIn(403, 404);
            assertThat(operate(Actor.SYSTEM_ADMIN, operation, hidden, ABSENT_ID)).isEqualTo(absent);
        }

        private Reply operate(Actor actor, Operation operation, Long id, Long documentId) throws Exception {
            String path = operation.path.replace("{id}", String.valueOf(id)).replace("{doc}", String.valueOf(documentId));
            return call(actor, operation.method, url(team, path), bodyOf(operation));
        }

        private Long document(Long packageId) {
            return documentRepository.saveAndFlush(PropertyWorkDocumentEntity.builder().packageId(packageId)
                    .sharedFileId(1L).documentKind(DocumentKind.PHOTO).createdBy(fx.user(Actor.ADMIN)).build()).getId();
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-8 カテゴリ候補
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("AC-8 カテゴリ候補")
    class CategorySuggestions {

        @ParameterizedTest(name = "{0} → {1}")
        @CsvSource({
                "ADMIN,        共通=4 管理者だけ=1 会員だけ=1",
                "DEPUTY_ADMIN, 共通=4 管理者だけ=1 会員だけ=1",
                "MEMBER,       共通=3 会員だけ=1",
                "SUPPORTER,    共通=1"})
        @DisplayName("AC-8 見えないパッケージのカテゴリも件数も候補に出ない")
        void AC8_候補は可視だけで数える(Actor actor, String expected) throws Exception {
            for (WorkPackageVisibility v : WorkPackageVisibility.values()) {
                save(base(team, v).category("共通"));
            }
            save(base(team, WorkPackageVisibility.ADMINS_ONLY).category("管理者だけ"));
            save(base(team, WorkPackageVisibility.MEMBERS_ONLY).category("会員だけ"));

            assertThat(suggestions(actor)).containsExactlyInAnyOrder(expected.split(" "));
        }

        @Test
        @DisplayName("AC-8 見えるパッケージが無ければ候補は空")
        void AC8_可視0件は空() throws Exception {
            save(base(team, WorkPackageVisibility.ADMINS_ONLY).category("管理者だけ"));

            assertThat(suggestions(Actor.MEMBER)).isEmpty();
            assertThat(suggestions(Actor.SUPPORTER)).isEmpty();
        }

        private List<String> suggestions(Actor actor) throws Exception {
            List<String> actual = new ArrayList<>();
            getJson(actor, url(team, "/categories/suggestions")).path("data")
                    .forEach(n -> actual.add(n.path("category").asText() + "=" + n.path("count").asLong()));
            return actual;
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-9 タイムライン・ガント・一覧出力
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("AC-9 タイムライン・ガント・一覧出力")
    class OtherReads {

        @ParameterizedTest(name = "{0}")
        @EnumSource(value = Actor.class, names = {"ADMIN", "DEPUTY_ADMIN", "MEMBER", "SUPPORTER"})
        @DisplayName("AC-9 どの経路にも可視のものだけが出る")
        void AC9_不可視は出ない(Actor actor) throws Exception {
            List<Long> expected = new ArrayList<>();
            for (WorkPackageVisibility v : WorkPackageVisibility.values()) {
                Long id = secret(team, v);
                if (visibleTo(actor).contains(v)) {
                    expected.add(id);
                }
            }

            assertThat(ids(getJson(actor, url(team, "/timeline")))).containsExactlyInAnyOrderElementsOf(expected);
            assertThat(ids(getJson(actor, url(team, "/gantt?from=" + PLANNED_FROM + "&to=" + PLANNED_TO))))
                    .containsExactlyInAnyOrderElementsOf(expected);
            assertThat(exportedRows(actor, "/export?format=xlsx")).extracting(r -> Long.valueOf(r.get(0)))
                    .containsExactlyInAnyOrderElementsOf(expected);
        }

        @Test
        @DisplayName("AC-9 一覧出力の件数の上限は可視のものだけで数える（不可視が 5,000 件を超えても出力できる）")
        void AC9_出力の上限は可視だけで数える() throws Exception {
            Long visible = save(base(team, WorkPackageVisibility.MEMBERS_ONLY));
            Long hidden = save(base(team, WorkPackageVisibility.ADMINS_ONLY));
            String digits = "(SELECT 0 n UNION ALL SELECT 1 UNION ALL SELECT 2 UNION ALL SELECT 3 UNION ALL SELECT 4 "
                    + "UNION ALL SELECT 5 UNION ALL SELECT 6 UNION ALL SELECT 7 UNION ALL SELECT 8 UNION ALL SELECT 9)";
            String columns = "scope_type, scope_id, work_type, title, currency, is_disclosable, visibility, status, "
                    + "attachment_count, comment_count, created_by, version, created_at, updated_at";
            int copied = em.createNativeQuery("INSERT INTO property_work_packages (" + columns + ") SELECT "
                            + "p." + columns.replace(", ", ", p.") + " FROM property_work_packages p "
                            + "CROSS JOIN " + digits + " d1 CROSS JOIN " + digits + " d2 CROSS JOIN " + digits + " d3 "
                            + "CROSS JOIN " + digits + " d4 WHERE p.id = :id AND d4.n < 5")
                    .setParameter("id", hidden).executeUpdate();
            assertThat(copied).as("試験データの前提（隠れたものだけで上限 5,000 件を超える）").isEqualTo(5_000);
            em.clear();

            Reply pdf = call(Actor.MEMBER, HttpMethod.POST, url(team, "/export?format=pdf"), null);
            assertThat(pdf.status()).as(pdf.status() == 200 ? "" : pdf.body()).isEqualTo(200);
            assertThat(exportedRows(Actor.MEMBER, "/export?format=xlsx")).extracting(r -> Long.valueOf(r.get(0)))
                    .containsExactly(visible);
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-10 従来どおりの挙動
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("AC-10 従来どおりの挙動")
    class Unchanged {

        @ParameterizedTest(name = "{0} × {1} MANAGE={2} → 金額表示={3}")
        @CsvSource({
                "ADMINS_ONLY,    ADMIN,        false, true",
                "MEMBERS_ONLY,   ADMIN,        false, true",
                "MEMBERS_MASKED, ADMIN,        false, true",
                "PUBLIC_MASKED,  ADMIN,        false, true",
                "ADMINS_ONLY,    DEPUTY_ADMIN, true,  true",
                "PUBLIC_MASKED,  DEPUTY_ADMIN, true,  true",
                "ADMINS_ONLY,    DEPUTY_ADMIN, false, false",
                "MEMBERS_ONLY,   DEPUTY_ADMIN, false, false",
                "MEMBERS_ONLY,   MEMBER,       false, true",
                "MEMBERS_MASKED, MEMBER,       false, false",
                "PUBLIC_MASKED,  MEMBER,       false, false",
                "PUBLIC_MASKED,  SUPPORTER,    false, false"})
        @DisplayName("AC-10 可視の場合の金額のマスクは詳細でも一覧でも §5.5 の表どおり")
        void AC10_金額のマスク(WorkPackageVisibility visibility, Actor actor, boolean manage, boolean amountShown)
                throws Exception {
            if (manage) {
                MembershipTestHelper.grantTeamDeputyPermission(em, fx.user(actor), fx.teamId, "PROPERTY_HISTORY_MANAGE");
            }
            Long id = secret(team, visibility);

            JsonNode detail = getJson(actor, url(team, "/" + id)).path("data");
            JsonNode summary = getJson(actor, url(team, "")).path("data").path(0);

            assertThat(detail.path("permissions").path("canViewAmount").asBoolean()).isEqualTo(amountShown);
            assertThat(summary.path("canViewAmount").asBoolean()).isEqualTo(amountShown);
            assertThat(amount(detail, "estimatedAmount")).isEqualTo(amountShown ? 1_000L : null);
            assertThat(amount(detail, "contractAmount")).isEqualTo(amountShown ? 2_000L : null);
            assertThat(amount(detail, "actualAmount")).isEqualTo(amountShown ? 3_000L : null);
            assertThat(amount(summary, "actualAmount")).isEqualTo(amountShown ? 3_000L : null);
            assertThat(detail.path("vendorNameSnapshot").asText()).isEqualTo(VENDOR_NAME);
        }

        private Long amount(JsonNode node, String field) {
            JsonNode value = node.path(field);
            return value.isMissingNode() || value.isNull() ? null : value.asLong();
        }

        @ParameterizedTest(name = "{0}")
        @EnumSource(value = Actor.class, names = {"ADMIN", "DEPUTY_ADMIN"})
        @DisplayName("AC-10 管理者・副管理者は ADMINS_ONLY を作成・更新・状態変更・削除できる")
        void AC10_管理者の変更系(Actor actor) throws Exception {
            Reply created = call(actor, HttpMethod.POST, url(team, ""), packageBody("作成", "ADMINS_ONLY"));
            assertThat(created.status()).as(created.body()).isEqualTo(201);
            long id = objectMapper.readTree(created.body()).path("data").path("id").asLong();

            Reply updated = call(actor, HttpMethod.PUT, url(team, "/" + id), packageBody("更新", "ADMINS_ONLY"));
            assertThat(updated.status()).as(updated.body()).isEqualTo(200);
            Reply changed = call(actor, HttpMethod.PATCH, url(team, "/" + id + "/status"),
                    Map.of("status", "IN_PROGRESS"));
            assertThat(changed.status()).as(changed.body()).isEqualTo(200);

            em.flush();
            em.clear();
            JsonNode detail = getJson(actor, url(team, "/" + id)).path("data");
            assertThat(detail.path("title").asText()).isEqualTo("更新");
            assertThat(detail.path("status").asText()).isEqualTo("IN_PROGRESS");
            assertThat(detail.path("permissions").path("canEdit").asBoolean()).isTrue();

            assertThat(call(actor, HttpMethod.DELETE, url(team, "/" + id), null).status()).isEqualTo(204);
            em.flush();
            em.clear();
            assertThat(call(actor, HttpMethod.GET, url(team, "/" + id), null).status()).isEqualTo(404);
        }

        @Test
        @DisplayName("AC-10 管理者には不在の ID の変更系が従来どおり 404（PROPERTY_001）")
        void AC10_管理者の不在IDは404() throws Exception {
            Reply reply = call(Actor.ADMIN, HttpMethod.DELETE, url(team, "/" + ABSENT_ID), null);

            assertThat(reply.status()).isEqualTo(404);
            assertThat(objectMapper.readTree(reply.body()).path("error").path("code").asText()).isEqualTo("PROPERTY_001");
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // ヘルパー
    // ═════════════════════════════════════════════════════════════════════

    /** §5.5 の表のうち「不可視」でない公開範囲。実装の判定を使わず、表から書き写す。 */
    private static List<WorkPackageVisibility> visibleTo(Actor actor) {
        return switch (actor) {
            case ADMIN, DEPUTY_ADMIN -> List.of(WorkPackageVisibility.ADMINS_ONLY, WorkPackageVisibility.MEMBERS_ONLY,
                    WorkPackageVisibility.MEMBERS_MASKED, WorkPackageVisibility.PUBLIC_MASKED);
            case MEMBER -> List.of(WorkPackageVisibility.MEMBERS_ONLY, WorkPackageVisibility.MEMBERS_MASKED,
                    WorkPackageVisibility.PUBLIC_MASKED);
            case SUPPORTER -> List.of(WorkPackageVisibility.PUBLIC_MASKED);
            default -> List.of();
        };
    }

    private static String url(Scope scope, String rest) {
        return "/api/v1/" + scope.path() + "/" + scope.id() + "/property-history" + rest;
    }

    private MockHttpServletResponse send(Actor actor, HttpMethod method, String url, Object body) throws Exception {
        MockHttpServletRequestBuilder builder = request(method, url).with(user(String.valueOf(fx.user(actor))));
        if (body != null) {
            builder = builder.contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(body));
        }
        return mockMvc.perform(builder).andReturn().getResponse();
    }

    private Reply call(Actor actor, HttpMethod method, String url, Object body) throws Exception {
        return Reply.of(send(actor, method, url, body));
    }

    private JsonNode getJson(Actor actor, String url) throws Exception {
        Reply reply = call(actor, HttpMethod.GET, url, null);
        assertThat(reply.status()).as("%s %s: %s", actor, url, reply.body()).isEqualTo(200);
        return objectMapper.readTree(reply.body());
    }

    private static List<Long> ids(JsonNode json) {
        List<Long> ids = new ArrayList<>();
        json.path("data").forEach(n -> ids.add(n.path("id").asLong()));
        return ids;
    }

    /** xlsx 出力の「履歴一覧」シートの行（見出しを除く）。 */
    private List<List<String>> exportedRows(Actor actor, String path) throws Exception {
        MockHttpServletResponse response = send(actor, HttpMethod.POST, url(team, path), null);
        assertThat(response.getStatus()).as("%s %s", actor, path).isEqualTo(200);
        List<List<String>> rows = new ArrayList<>();
        DataFormatter formatter = new DataFormatter();
        try (Workbook workbook = WorkbookFactory.create(new ByteArrayInputStream(response.getContentAsByteArray()))) {
            Sheet sheet = workbook.getSheet("履歴一覧");
            for (Row row : sheet) {
                // 先頭列は数値の ID。見出し行は文字列なので除く
                if (row.getCell(0) == null || row.getCell(0).getCellType() != CellType.NUMERIC) {
                    continue;
                }
                List<String> cells = new ArrayList<>();
                row.forEach(cell -> cells.add(formatter.formatCellValue(cell)));
                // 表示書式の桁区切り（1,234）を避け、ID は数値のまま入れる
                cells.set(0, String.valueOf((long) row.getCell(0).getNumericCellValue()));
                rows.add(cells);
            }
        }
        return rows;
    }

    private Map<String, Object> packageBody(String title, String visibility) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("workType", "RENOVATION");
        body.put("title", title);
        body.put("isDisclosable", true);
        body.put("visibility", visibility);
        body.put("version", 0);
        return body;
    }

    private PropertyWorkPackageEntity.PropertyWorkPackageEntityBuilder<?, ?> base(Scope scope,
                                                                                WorkPackageVisibility visibility) {
        return PropertyWorkPackageEntity.builder().scopeType(scope.type()).scopeId(scope.id())
                .workType(WorkType.REPAIR).title("工事").visibility(visibility).createdBy(fx.user(Actor.ADMIN));
    }

    /** 漏れを見つけるための目印と金額・業者を全部入れたパッケージ。 */
    private Long secret(Scope scope, WorkPackageVisibility visibility) {
        Long vendorId = vendorRepository.saveAndFlush(VendorEntity.builder().scopeType(scope.type())
                .scopeId(scope.id()).name(VENDOR_NAME).phone(VENDOR_PHONE).email(VENDOR_EMAIL)
                .createdBy(fx.user(Actor.ADMIN)).build()).getId();
        return save(base(scope, visibility).title(TITLE).description(DESCRIPTION).incidentNarrative(NARRATIVE)
                .category(CATEGORY).vendorId(vendorId).vendorNameSnapshot(VENDOR_NAME)
                .plannedStartDate(PLANNED_FROM).plannedEndDate(PLANNED_TO)
                .estimatedAmount(1_000L).contractAmount(2_000L).actualAmount(3_000L));
    }

    private Long vendor(String name) {
        return vendorRepository.saveAndFlush(VendorEntity.builder().scopeType(team.type()).scopeId(team.id())
                .name(name).createdBy(fx.user(Actor.ADMIN)).build()).getId();
    }

    private Long save(PropertyWorkPackageEntity.PropertyWorkPackageEntityBuilder<?, ?> builder) {
        Long id = packageRepository.saveAndFlush(builder.build()).getId();
        em.clear();
        return id;
    }
}
