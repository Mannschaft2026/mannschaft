package com.mannschaft.app.resident;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.resident.entity.DwellingUnitEntity;
import com.mannschaft.app.resident.entity.PropertyListingEntity;
import com.mannschaft.app.resident.entity.PropertyListingInquiryEntity;
import com.mannschaft.app.resident.entity.ResidentDocumentEntity;
import com.mannschaft.app.resident.entity.ResidentRegistryEntity;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * CMP-261226-0545: 居住者台帳の読み取りの開示範囲の契約テスト（F09.1 §2・§6）。
 *
 * <p>守るバグ: 居住者一覧・書類一覧・居室・物件の問い合わせ一覧が、在籍しているだけの人（サポーターを含む）に
 * 台帳の全項目（電話・メール・緊急連絡先・備考など）を返していた。</p>
 *
 * <p>公開の組織・チームの両方で、閲覧者区分 × API の全マスを実 MySQL で確かめる。
 * 認可の順序は「在籍 → 対象が URL のスコープに属するか → 役割」で、部外者には対象の有無が分からない。</p>
 */
@AutoConfigureMockMvc
@Transactional
@DisplayName("CMP-261226-0545 居住者台帳の開示範囲の契約テスト")
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class ResidentDisclosureContractTest extends AbstractMySqlIntegrationTest {

    /** 閲覧者区分。「自室」は unit1。 */
    private enum Viewer {
        ADMIN, DEPUTY_ADMIN,
        /** unit1 の現居住者（正式な会員） */
        OWN_UNIT_MEMBER, COHABITANT_MEMBER,
        /** unit1 と unit2 の両方に住む会員 */
        TWO_UNITS_MEMBER,
        OTHER_UNIT_MEMBER, NO_UNIT_MEMBER,
        /** unit1 を退去済みの会員 */
        MOVED_OUT_MEMBER,
        /** unit1 の台帳から削除された会員 */
        DELETED_RESIDENT_MEMBER,
        /** 物件掲示の投稿者（住戸なしの会員） */
        LISTER_MEMBER,
        SUPPORTER,
        /** unit1 の現居住者で物件掲示の投稿者でもあるサポーター */
        SUPPORTER_RESIDENT_LISTER,
        GUEST, OUTSIDER, OTHER_SCOPE_ADMIN,
        /** 在籍を失い、ADMIN のロール・unit1 の居住・物件掲示だけが残った人 */
        ROLE_ONLY_ADMIN,
        SYSTEM_ADMIN
    }

    private static final Set<Viewer> ADMINS = EnumSet.of(Viewer.ADMIN, Viewer.DEPUTY_ADMIN);
    private static final Set<Viewer> OWN_UNIT = EnumSet.of(
            Viewer.OWN_UNIT_MEMBER, Viewer.COHABITANT_MEMBER, Viewer.TWO_UNITS_MEMBER);
    /** 在籍が無い人（対象の有無が分かってはならない）。 */
    private static final Set<Viewer> NOT_IN_SCOPE = EnumSet.of(Viewer.GUEST, Viewer.OUTSIDER,
            Viewer.OTHER_SCOPE_ADMIN, Viewer.ROLE_ONLY_ADMIN, Viewer.SYSTEM_ADMIN);

    private static final List<String> RESIDENT_FIELDS = List.of("id", "dwellingUnitId", "userId", "residentType",
            "lastName", "firstName", "lastNameKana", "firstNameKana", "phone", "email", "emergencyContact",
            "moveInDate", "moveOutDate", "ownershipRatio", "isPrimary", "isVerified", "verifiedBy", "verifiedAt",
            "notes", "createdAt");
    private static final Set<String> SELF_FIELDS = Set.of("id", "dwellingUnitId", "lastName", "firstName",
            "residentType", "moveInDate", "ownershipRatio", "isVerified", "verifiedAt");
    private static final Set<String> COHABITANT_FIELDS =
            Set.of("id", "dwellingUnitId", "lastName", "firstName", "residentType");
    /** 会員への応答のどこにも現れてはならない値の目印（カナ・電話・メール・緊急連絡先・備考）。 */
    private static final List<String> SECRET_MARKS = List.of("カナ", "090-", "@secret.example", "緊急", "備考");

    private static final long ABSENT_ID = 999_999_999L;
    private static final long USER_BASE = 923_150_000L;

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @PersistenceContext private EntityManager em;

    private final Map<Viewer, Long> users = new EnumMap<>(Viewer.class);
    private final Map<Viewer, Long> residents = new EnumMap<>(Viewer.class);
    private String base;
    private Long unit1;
    private Long unit2;
    private Long unregisteredResident;
    private Long listingByLister;
    private Long listingBySupporter;
    private Long listingByRoleOnlyAdmin;
    /** 別スコープ（同じ種別・逆の種別）の住戸・居住者・掲示。 */
    private final List<Long> foreignUnits = new ArrayList<>();
    private final List<Long> foreignResidents = new ArrayList<>();
    private final List<Long> foreignListings = new ArrayList<>();

    // ───────────────────────── 居住者一覧 ─────────────────────────

    @ParameterizedTest
    @EnumSource(ScopeType.class)
    @DisplayName("居住者一覧: 管理者・副管理者と自室の会員だけが読め、他は 403 COMMON_002")
    void 居住者一覧の可否(ScopeType scope) throws Exception {
        seed(scope);
        assertAllowedOnly(residentsPath(unit1), union(ADMINS, OWN_UNIT));
        assertAllowedOnly(residentsPath(unit2), union(ADMINS, EnumSet.of(
                Viewer.TWO_UNITS_MEMBER, Viewer.OTHER_UNIT_MEMBER)));
    }

    @ParameterizedTest
    @EnumSource(ScopeType.class)
    @DisplayName("居住者一覧: 管理者・副管理者には退去者を含む全員の全項目を返す")
    void 居住者一覧は管理者に全項目(ScopeType scope) throws Exception {
        seed(scope);
        for (Viewer viewer : ADMINS) {
            JsonNode data = getData(residentsPath(unit1), viewer);
            assertThat(idsOf(data)).as("%s", viewer).containsExactlyInAnyOrder(
                    residents.get(Viewer.OWN_UNIT_MEMBER), residents.get(Viewer.COHABITANT_MEMBER),
                    residents.get(Viewer.TWO_UNITS_MEMBER), residents.get(Viewer.SUPPORTER_RESIDENT_LISTER),
                    residents.get(Viewer.ROLE_ONLY_ADMIN), residents.get(Viewer.MOVED_OUT_MEMBER),
                    unregisteredResident);
            JsonNode own = find(data, residents.get(Viewer.OWN_UNIT_MEMBER));
            SoftAssertions softly = new SoftAssertions();
            for (String field : RESIDENT_FIELDS) {
                if (!field.equals("moveOutDate")) {
                    softly.assertThat(own.hasNonNull(field)).as("%s %s", viewer, field).isTrue();
                }
            }
            softly.assertThat(own.path("userId").asLong()).isEqualTo(users.get(Viewer.OWN_UNIT_MEMBER));
            softly.assertThat(own.path("lastNameKana").asText()).isEqualTo("カナ姓OWN_UNIT_MEMBER");
            softly.assertThat(own.path("firstNameKana").asText()).isEqualTo("カナ名OWN_UNIT_MEMBER");
            softly.assertThat(own.path("phone").asText()).isEqualTo("090-OWN_UNIT_MEMBER");
            softly.assertThat(own.path("email").asText()).isEqualTo("OWN_UNIT_MEMBER@secret.example");
            softly.assertThat(own.path("emergencyContact").asText()).isEqualTo("緊急OWN_UNIT_MEMBER");
            softly.assertThat(own.path("notes").asText()).isEqualTo("備考OWN_UNIT_MEMBER");
            softly.assertThat(own.path("verifiedBy").asLong()).isEqualTo(users.get(Viewer.ADMIN));
            softly.assertThat(find(data, residents.get(Viewer.MOVED_OUT_MEMBER)).path("moveOutDate").asText())
                    .isEqualTo("2024-03-31");
            softly.assertAll();
        }
    }

    @ParameterizedTest
    @EnumSource(ScopeType.class)
    @DisplayName("居住者一覧: 自室の会員には現居住者だけを、自分と同居人で決めた項目だけ返す（他の項目は null）")
    void 居住者一覧は自室の会員に限った項目(ScopeType scope) throws Exception {
        seed(scope);
        for (Viewer viewer : OWN_UNIT) {
            MvcResult result = perform(residentsPath(unit1), viewer);
            String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
            JsonNode data = objectMapper.readTree(body).path("data");
            assertThat(idsOf(data)).as("%s 退去者・削除済みは含めない", viewer).containsExactlyInAnyOrder(
                    residents.get(Viewer.OWN_UNIT_MEMBER), residents.get(Viewer.COHABITANT_MEMBER),
                    residents.get(Viewer.TWO_UNITS_MEMBER), residents.get(Viewer.SUPPORTER_RESIDENT_LISTER),
                    residents.get(Viewer.ROLE_ONLY_ADMIN), unregisteredResident);
            assertThat(body).as("%s 秘匿項目の値", viewer).doesNotContain(SECRET_MARKS);

            for (JsonNode row : data) {
                boolean self = row.path("id").asLong() == residents.get(viewer);
                Set<String> visible = self ? SELF_FIELDS : COHABITANT_FIELDS;
                SoftAssertions softly = new SoftAssertions();
                for (String field : RESIDENT_FIELDS) {
                    softly.assertThat(row.hasNonNull(field)).as("%s self=%s %s", viewer, self, field)
                            .isEqualTo(visible.contains(field));
                }
                softly.assertAll();
            }
            JsonNode self = find(data, residents.get(viewer));
            assertThat(self.path("lastName").asText()).isEqualTo("姓" + viewer);
            assertThat(self.path("firstName").asText()).isEqualTo("名" + viewer);
            assertThat(self.path("residentType").asText()).isEqualTo("OWNER");
            assertThat(self.path("moveInDate").asText()).isEqualTo("2020-04-01");
            assertThat(self.path("ownershipRatio").decimalValue()).isEqualByComparingTo("0.25");
            assertThat(self.path("isVerified").asBoolean()).isTrue();
            assertThat(self.path("dwellingUnitId").asLong()).isEqualTo(unit1);
            assertThat(find(data, unregisteredResident).path("lastName").asText()).isEqualTo("姓未登録");
        }
    }

    // ───────────────────────── 書類・居室・問い合わせ ─────────────────────────

    @ParameterizedTest
    @EnumSource(ScopeType.class)
    @DisplayName("書類一覧: 管理者・副管理者だけ（居住者本人にも 403）")
    void 書類一覧の可否(ScopeType scope) throws Exception {
        seed(scope);
        for (Viewer owner : OWN_UNIT) {
            assertAllowedOnly(documentsPath(residents.get(owner)), ADMINS);
        }
        assertThat(getData(documentsPath(residents.get(Viewer.OWN_UNIT_MEMBER)), Viewer.DEPUTY_ADMIN)
                .path(0).path("fileName").asText()).isEqualTo("license.pdf");
    }

    @ParameterizedTest
    @EnumSource(ScopeType.class)
    @DisplayName("居室の一覧: 管理者・副管理者だけ")
    void 居室一覧の可否(ScopeType scope) throws Exception {
        seed(scope);
        assertAllowedOnly(base + "/dwelling-units", ADMINS);
        for (Viewer viewer : ADMINS) {
            JsonNode data = getData(base + "/dwelling-units", viewer);
            assertThat(idsOf(data)).as("%s", viewer).containsExactlyInAnyOrder(unit1, unit2);
            assertThat(find(data, unit1).path("notes").asText()).as("%s 備考", viewer).isEqualTo("備考101");
            assertThat(find(data, unit2).path("notes").asText()).as("%s 備考", viewer).isEqualTo("備考102");
        }
    }

    @ParameterizedTest
    @EnumSource(ScopeType.class)
    @DisplayName("居室の詳細: 管理者・副管理者は備考を含む全項目、会員は自室だけで備考は null")
    void 居室詳細の可否(ScopeType scope) throws Exception {
        seed(scope);
        assertAllowedOnly(unitPath(unit1), union(ADMINS, OWN_UNIT));
        for (Viewer viewer : ADMINS) {
            assertThat(getData(unitPath(unit1), viewer).path("notes").asText()).isEqualTo("備考101");
        }
        for (Viewer viewer : OWN_UNIT) {
            JsonNode unit = getData(unitPath(unit1), viewer);
            assertThat(unit.hasNonNull("notes")).as("%s 備考", viewer).isFalse();
            assertThat(unit.path("id").asLong()).isEqualTo(unit1);
            assertThat(unit.path("unitNumber").asText()).isEqualTo("101");
            assertThat(unit.path("layout").asText()).isEqualTo("3LDK");
        }
    }

    @ParameterizedTest
    @EnumSource(ScopeType.class)
    @DisplayName("物件の問い合わせ一覧: 管理者・副管理者と、正式な会員である投稿者本人だけ")
    void 問い合わせ一覧の可否(ScopeType scope) throws Exception {
        seed(scope);
        assertAllowedOnly(inquiriesPath(listingByLister), union(ADMINS, EnumSet.of(Viewer.LISTER_MEMBER)));
        // 投稿者本人でも、サポーターと在籍を失った人は読めない
        assertAllowedOnly(inquiriesPath(listingBySupporter), ADMINS);
        assertAllowedOnly(inquiriesPath(listingByRoleOnlyAdmin), ADMINS);
        assertThat(getData(inquiriesPath(listingByLister), Viewer.LISTER_MEMBER).path(0).path("message").asText())
                .isEqualTo("内覧希望");
    }

    // ───────────────────────── 存在の秘匿 ─────────────────────────

    @ParameterizedTest
    @EnumSource(ScopeType.class)
    @DisplayName("在籍の無い人には、実在の対象と不在の番号で同じ応答（403 COMMON_002）を返す")
    void 部外者に対象の有無を見せない(ScopeType scope) throws Exception {
        seed(scope);
        Map<String, String> presentToAbsent = Map.of(
                residentsPath(unit1), residentsPath(ABSENT_ID),
                unitPath(unit1), unitPath(ABSENT_ID),
                documentsPath(residents.get(Viewer.OWN_UNIT_MEMBER)), documentsPath(ABSENT_ID),
                inquiriesPath(listingByLister), inquiriesPath(ABSENT_ID));
        for (Viewer viewer : NOT_IN_SCOPE) {
            for (Map.Entry<String, String> e : presentToAbsent.entrySet()) {
                Reply present = reply(e.getKey(), viewer);
                Reply absent = reply(e.getValue(), viewer);
                assertThat(present).as("%s %s", viewer, e.getKey()).isEqualTo(absent);
                assertThat(present.status()).isEqualTo(403);
                assertThat(present.code()).isEqualTo("COMMON_002");
            }
        }
    }

    @ParameterizedTest
    @EnumSource(ScopeType.class)
    @DisplayName("在籍のある人が URL のスコープに属さない対象を引くと、不在の番号と同じ 404 を返す")
    void 別スコープの対象は不在と同じ応答(ScopeType scope) throws Exception {
        seed(scope);
        for (Viewer viewer : List.of(Viewer.ADMIN, Viewer.DEPUTY_ADMIN, Viewer.OWN_UNIT_MEMBER, Viewer.SUPPORTER)) {
            for (int i = 0; i < foreignUnits.size(); i++) {
                assertSameNotFound(residentsPath(foreignUnits.get(i)), residentsPath(ABSENT_ID), viewer, "RESIDENT_001");
                assertSameNotFound(unitPath(foreignUnits.get(i)), unitPath(ABSENT_ID), viewer, "RESIDENT_001");
                assertSameNotFound(documentsPath(foreignResidents.get(i)), documentsPath(ABSENT_ID), viewer,
                        "RESIDENT_003");
                assertSameNotFound(inquiriesPath(foreignListings.get(i)), inquiriesPath(ABSENT_ID), viewer,
                        "RESIDENT_005");
            }
        }
    }

    // ───────────────────────── 本人用 API ─────────────────────────

    @ParameterizedTest
    @EnumSource(ScopeType.class)
    @DisplayName("本人用 API: 本人の電話番号は返し、管理者用の備考は居住者・居室とも null")
    void 本人用APIは備考を返さない(ScopeType scope) throws Exception {
        seed(scope);
        JsonNode info = getData("/api/v1/users/me/resident-info", Viewer.OWN_UNIT_MEMBER);
        assertThat(info.path("id").asLong()).isEqualTo(residents.get(Viewer.OWN_UNIT_MEMBER));
        assertThat(info.path("phone").asText()).isEqualTo("090-OWN_UNIT_MEMBER");
        assertThat(info.hasNonNull("notes")).as("居住者の備考").isFalse();

        JsonNode unit = getData("/api/v1/users/me/dwelling-unit", Viewer.OWN_UNIT_MEMBER);
        assertThat(unit.path("id").asLong()).isEqualTo(unit1);
        assertThat(unit.path("unitNumber").asText()).isEqualTo("101");
        assertThat(unit.hasNonNull("notes")).as("居室の備考").isFalse();
    }

    // ───────────────────────── 検証の部品 ─────────────────────────

    private void assertAllowedOnly(String path, Set<Viewer> allowed) throws Exception {
        SoftAssertions softly = new SoftAssertions();
        for (Viewer viewer : Viewer.values()) {
            Reply reply = reply(path, viewer);
            if (allowed.contains(viewer)) {
                softly.assertThat(reply.status()).as("%s %s", viewer, path).isEqualTo(200);
            } else {
                softly.assertThat(reply.status() + " " + reply.code()).as("%s %s", viewer, path)
                        .isEqualTo("403 COMMON_002");
            }
        }
        softly.assertAll();
    }

    private void assertSameNotFound(String foreign, String absent, Viewer viewer, String code) throws Exception {
        Reply foreignReply = reply(foreign, viewer);
        assertThat(foreignReply).as("%s %s", viewer, foreign).isEqualTo(reply(absent, viewer));
        assertThat(foreignReply.status() + " " + foreignReply.code()).as("%s %s", viewer, foreign)
                .isEqualTo("404 " + code);
    }

    private MvcResult perform(String path, Viewer viewer) throws Exception {
        return mockMvc.perform(get(path).with(user(String.valueOf(users.get(viewer))))).andReturn();
    }

    private Reply reply(String path, Viewer viewer) throws Exception {
        MvcResult result = perform(path, viewer);
        JsonNode error = objectMapper.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .path("error");
        return new Reply(result.getResponse().getStatus(), error.path("code").asText(), error.path("message").asText());
    }

    private JsonNode getData(String path, Viewer viewer) throws Exception {
        MvcResult result = perform(path, viewer);
        assertThat(result.getResponse().getStatus()).as("%s %s", viewer, path).isEqualTo(200);
        return objectMapper.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8)).path("data");
    }

    private record Reply(int status, String code, String message) {
    }

    private static List<Long> idsOf(JsonNode data) {
        List<Long> ids = new ArrayList<>();
        data.forEach(row -> ids.add(row.path("id").asLong()));
        return ids;
    }

    private static JsonNode find(JsonNode data, Long id) {
        for (JsonNode row : data) {
            if (row.path("id").asLong() == id) {
                return row;
            }
        }
        throw new AssertionError("応答に無い: id=" + id);
    }

    private static Set<Viewer> union(Set<Viewer> a, Set<Viewer> b) {
        Set<Viewer> all = EnumSet.copyOf(a);
        all.addAll(b);
        return all;
    }

    private String residentsPath(Long unitId) {
        return unitPath(unitId) + "/residents";
    }

    private String unitPath(Long unitId) {
        return base + "/dwelling-units/" + unitId;
    }

    private String documentsPath(Long residentId) {
        return base + "/residents/" + residentId + "/documents";
    }

    private String inquiriesPath(Long listingId) {
        return base + "/property-listings/" + listingId + "/inquiries";
    }

    // ───────────────────────── フィクスチャ（@Transactional でロールバック） ─────────────────────────

    private void seed(ScopeType scope) {
        ScopeType opposite = scope == ScopeType.TEAM ? ScopeType.ORGANIZATION : ScopeType.TEAM;
        Long scopeId = insertScope(scope);
        Long otherScopeId = insertScope(scope);
        Long oppositeScopeId = insertScope(opposite);
        base = (scope == ScopeType.TEAM ? "/api/v1/teams/" : "/api/v1/organizations/") + scopeId;

        for (Viewer viewer : Viewer.values()) {
            Long id = USER_BASE + viewer.ordinal();
            MembershipTestHelper.insertActiveUser(em, id);
            users.put(viewer, id);
        }
        for (Viewer viewer : EnumSet.range(Viewer.ADMIN, Viewer.LISTER_MEMBER)) {
            MembershipTestHelper.insertMembership(em, users.get(viewer), scope, scopeId, RoleKind.MEMBER);
        }
        MembershipTestHelper.insertMembership(em, users.get(Viewer.SUPPORTER), scope, scopeId, RoleKind.SUPPORTER);
        MembershipTestHelper.insertMembership(em, users.get(Viewer.SUPPORTER_RESIDENT_LISTER), scope, scopeId,
                RoleKind.SUPPORTER);
        MembershipTestHelper.insertMembership(em, users.get(Viewer.OTHER_SCOPE_ADMIN), scope, otherScopeId,
                RoleKind.MEMBER);
        insertRole(Viewer.ADMIN, "ADMIN", scope, scopeId);
        insertRole(Viewer.DEPUTY_ADMIN, "DEPUTY_ADMIN", scope, scopeId);
        insertRole(Viewer.GUEST, "GUEST", scope, scopeId);
        insertRole(Viewer.ROLE_ONLY_ADMIN, "ADMIN", scope, scopeId);
        insertRole(Viewer.OTHER_SCOPE_ADMIN, "ADMIN", scope, otherScopeId);
        MembershipTestHelper.insertUserRole(em, users.get(Viewer.SYSTEM_ADMIN), "SYSTEM_ADMIN", null, null);

        unit1 = insertUnit(scope, scopeId, "101");
        unit2 = insertUnit(scope, scopeId, "102");
        for (Viewer viewer : List.of(Viewer.OWN_UNIT_MEMBER, Viewer.COHABITANT_MEMBER, Viewer.TWO_UNITS_MEMBER,
                Viewer.SUPPORTER_RESIDENT_LISTER, Viewer.ROLE_ONLY_ADMIN)) {
            residents.put(viewer, insertResident(unit1, viewer.name(), users.get(viewer)).getId());
        }
        ResidentRegistryEntity movedOut =
                insertResident(unit1, Viewer.MOVED_OUT_MEMBER.name(), users.get(Viewer.MOVED_OUT_MEMBER));
        movedOut.moveOut(LocalDate.of(2024, 3, 31));
        residents.put(Viewer.MOVED_OUT_MEMBER, movedOut.getId());
        insertResident(unit1, Viewer.DELETED_RESIDENT_MEMBER.name(), users.get(Viewer.DELETED_RESIDENT_MEMBER))
                .softDelete();
        unregisteredResident = insertResident(unit1, "未登録", null).getId();
        insertResident(unit2, "TWO_UNITS_2", users.get(Viewer.TWO_UNITS_MEMBER));
        insertResident(unit2, Viewer.OTHER_UNIT_MEMBER.name(), users.get(Viewer.OTHER_UNIT_MEMBER));
        em.persist(ResidentDocumentEntity.builder().residentId(residents.get(Viewer.OWN_UNIT_MEMBER))
                .documentType("ID_CARD").fileName("license.pdf").s3Key("docs/license.pdf").fileSize(2048)
                .contentType("application/pdf").uploadedBy(users.get(Viewer.ADMIN)).build());

        listingByLister = insertListing(unit1, users.get(Viewer.LISTER_MEMBER));
        listingBySupporter = insertListing(unit1, users.get(Viewer.SUPPORTER_RESIDENT_LISTER));
        listingByRoleOnlyAdmin = insertListing(unit1, users.get(Viewer.ROLE_ONLY_ADMIN));

        for (Map.Entry<ScopeType, Long> foreign : Map.of(scope, otherScopeId, opposite, oppositeScopeId).entrySet()) {
            Long unit = insertUnit(foreign.getKey(), foreign.getValue(), "901");
            foreignUnits.add(unit);
            foreignResidents.add(insertResident(unit, "別スコープ", null).getId());
            foreignListings.add(insertListing(unit, users.get(Viewer.LISTER_MEMBER)));
        }
        em.flush();
        em.clear();
    }

    /** 公開の組織・チームを作る（サポーターが在籍しうるスコープで漏れを確かめる）。 */
    private Long insertScope(ScopeType scope) {
        String slug = "c0545-" + UUID.randomUUID().toString().substring(0, 12);
        return scope == ScopeType.TEAM
                ? TeamOrgFixtureHelper.insertTeam(em, "開示試練" + slug, slug)
                : TeamOrgFixtureHelper.insertOrganization(em, "開示試練" + slug, slug);
    }

    private void insertRole(Viewer viewer, String role, ScopeType scope, Long scopeId) {
        MembershipTestHelper.insertUserRole(em, users.get(viewer), role,
                scope == ScopeType.TEAM ? scopeId : null, scope == ScopeType.ORGANIZATION ? scopeId : null);
    }

    private Long insertUnit(ScopeType scope, Long scopeId, String number) {
        DwellingUnitEntity unit = DwellingUnitEntity.builder().scopeType(scope.name())
                .teamId(scope == ScopeType.TEAM ? scopeId : null)
                .organizationId(scope == ScopeType.ORGANIZATION ? scopeId : null)
                .unitNumber(number).layout("3LDK").notes("備考" + number).build();
        em.persist(unit);
        return unit.getId();
    }

    private ResidentRegistryEntity insertResident(Long unitId, String mark, Long userId) {
        ResidentRegistryEntity resident = ResidentRegistryEntity.builder().dwellingUnitId(unitId).userId(userId)
                .residentType("OWNER").lastName("姓" + mark).firstName("名" + mark)
                .lastNameKana("カナ姓" + mark).firstNameKana("カナ名" + mark).phone("090-" + mark)
                .email(mark + "@secret.example").emergencyContact("緊急" + mark)
                .moveInDate(LocalDate.of(2020, 4, 1)).ownershipRatio(new BigDecimal("0.25")).isPrimary(true)
                .notes("備考" + mark).build();
        resident.verify(users.get(Viewer.ADMIN));
        em.persist(resident);
        return resident;
    }

    private Long insertListing(Long unitId, Long listedBy) {
        PropertyListingEntity listing = PropertyListingEntity.builder().dwellingUnitId(unitId).listedBy(listedBy)
                .listingType("SALE").title("試練の物件").build();
        em.persist(listing);
        em.persist(PropertyListingInquiryEntity.builder().listingId(listing.getId())
                .userId(users.get(Viewer.NO_UNIT_MEMBER)).message("内覧希望").build());
        return listing.getId();
    }
}
