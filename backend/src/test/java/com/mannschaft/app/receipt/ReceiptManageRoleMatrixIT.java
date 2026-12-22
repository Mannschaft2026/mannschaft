package com.mannschaft.app.receipt;

import com.mannschaft.app.auth.service.AuthTokenService;
import com.mannschaft.app.common.storage.R2StorageService;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.organization.entity.OrganizationEntity;
import com.mannschaft.app.organization.repository.OrganizationRepository;
import com.mannschaft.app.receipt.entity.ReceiptEntity;
import com.mannschaft.app.receipt.entity.ReceiptPdfArchiveEntity;
import com.mannschaft.app.receipt.repository.ReceiptPdfArchiveRepository;
import com.mannschaft.app.receipt.repository.ReceiptRepository;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.team.entity.TeamEntity;
import com.mannschaft.app.team.repository.TeamRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * CMP-261208-1107（P1）: 領収書の管理経路のロール横断マトリクス（実 MySQL・実 Spring Security・JWT。認可はモックしない）。
 *
 * <h2>マスター裁定</h2>
 * <p>「領収書を確認できるのは、管理者と、権限を委譲された副管理者のみ」。新しい権限キー {@code RECEIPT_MANAGE}
 * （表示名「領収書の管理」）を ADMIN に既定付与し、DEPUTY_ADMIN は権限グループで委譲されたときだけ通す。
 * それ以外（委譲なし DEPUTY_ADMIN・MEMBER〔他人分・本人分〕・MEMBER 向け権限グループで RECEIPT_MANAGE を持つ MEMBER・
 * SUPPORTER・SYSTEM_ADMIN のみ・他テナントの ADMIN）は 403 COMMON_002 で、宛名・金額・PDF を返さない。</p>
 *
 * <h2>存在の秘匿</h2>
 * <ul>
 *   <li>詳細・PDF は入力 scope で先に権限を判定する。権限のない者には不在 ID も実在 ID と同じ 403。</li>
 *   <li>権限のある者の不在 ID・他 scope の ID は 404 RECEIPT_002。</li>
 *   <li>他テナントの ADMIN が被害側 scopeId を指定 → 403 COMMON_002 のまま（404 化は CMP-261211-0016）。</li>
 * </ul>
 *
 * <p>本人の領収書は {@code /api/v1/my/receipts/{id}/pdf} で取得する（管理経路では本人分でも 403）。</p>
 *
 * <p>金型: {@code ChartRoleMatrixIT}（ロール×経路のマトリクス）と {@code OrganizationAdminReadScopeContractIT}
 * （JWT・保存済み PDF 原本・R2 のみモック）。ユーザー ID は 9212081xxx 帯（既存の固定 ID と重ならない）。</p>
 */
@AutoConfigureMockMvc
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261208-1107 領収書 RECEIPT_MANAGE ロール×管理経路の認可マトリクス")
class ReceiptManageRoleMatrixIT extends AbstractMySqlIntegrationTest {

    private static final String RECEIPT_MANAGE = "RECEIPT_MANAGE";
    private static final byte[] PDF = "%PDF-1.4\n1107 保存済み検証原本\n%%EOF".getBytes(StandardCharsets.UTF_8);
    private static final String RECIPIENT_PREFIX = "1107宛先";
    private static final String AMOUNT = "77001";

    /** 観測者。 */
    enum Role {
        ADMIN, DEPUTY_WITH_MANAGE, DEPUTY_WITHOUT_MANAGE, MEMBER, MEMBER_WITH_MEMBER_GROUP, SUPPORTER,
        OTHER_TENANT_ADMIN, SYSTEM_ADMIN_ONLY
    }

    /** 管理経路を許すロール。 */
    private static final Set<Role> MANAGERS = EnumSet.of(Role.ADMIN, Role.DEPUTY_WITH_MANAGE);

    /** 管理経路。OTHER_* は他人宛、OWN_* は MEMBER 本人宛の領収書。 */
    enum Route { LIST, DETAIL_OTHER, PDF_OTHER, DETAIL_OWN, PDF_OWN }

    /** 1 スコープ分のフィクスチャ。 */
    record Fixture(ReceiptScopeType scopeType, Long scopeId, Long foreignScopeId, Long otherReceiptId,
                   Long ownReceiptId, Long unarchivedReceiptId, Long foreignReceiptId, Map<Role, Long> users) { }

    @Autowired private MockMvc mvc;
    @Autowired private AuthTokenService tokens;
    @Autowired private OrganizationRepository organizations;
    @Autowired private TeamRepository teams;
    @Autowired private ReceiptRepository receipts;
    @Autowired private ReceiptPdfArchiveRepository archives;
    @PersistenceContext private EntityManager em;
    @MockitoBean private R2StorageService storage;

    private final Map<String, byte[]> storedPdf = new HashMap<>();
    private final Map<ReceiptScopeType, Fixture> fixtures = new EnumMap<>(ReceiptScopeType.class);

    @BeforeEach
    void setUp() throws Exception {
        ensureReceiptManagePermission();
        fixtures.put(ReceiptScopeType.TEAM, build(ReceiptScopeType.TEAM, 921_208_1100L));
        fixtures.put(ReceiptScopeType.ORGANIZATION, build(ReceiptScopeType.ORGANIZATION, 921_208_1200L));
        when(storage.download(anyString())).thenAnswer(inv -> {
            byte[] bytes = storedPdf.get(inv.getArgument(0, String.class));
            if (bytes == null) throw new IllegalStateException("未登録の検証原本");
            return bytes;
        });
        em.flush();
        em.clear();
    }

    @ParameterizedTest(name = "[{0}]")
    @EnumSource(value = ReceiptScopeType.class, names = {"TEAM", "ORGANIZATION"})
    @DisplayName("受領者名の部分一致は自スコープの一致行だけを返す")
    void recipientPartialMatchReturnsOnlyOwnScope(ReceiptScopeType scopeType) throws Exception {
        Fixture f = fixtures.get(scopeType);
        MvcResult result = mvc.perform(auth(request(f, Route.LIST, f.scopeId())
                .param("recipient_name", RECIPIENT_PREFIX + "other"), f.users().get(Role.ADMIN))).andReturn();
        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        List<Number> ids = com.jayway.jsonpath.JsonPath.read(body, "$.data[*].id");
        assertThat(ids.stream().map(Number::longValue).toList()).containsExactly(f.otherReceiptId());
        Number total = com.jayway.jsonpath.JsonPath.read(body, "$.meta.total");
        assertThat(total.longValue()).isEqualTo(1);
    }

    @ParameterizedTest(name = "[{0}]")
    @EnumSource(value = ReceiptScopeType.class, names = {"TEAM", "ORGANIZATION"})
    @DisplayName("一致しない受領者名は空一覧を返す")
    void recipientNoMatchReturnsEmptyPage(ReceiptScopeType scopeType) throws Exception {
        Fixture f = fixtures.get(scopeType);
        MvcResult result = mvc.perform(auth(request(f, Route.LIST, f.scopeId())
                .param("recipient_name", "存在しない合成受領者"), f.users().get(Role.ADMIN))).andReturn();
        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        List<Object> rows = com.jayway.jsonpath.JsonPath.read(body, "$.data");
        Number total = com.jayway.jsonpath.JsonPath.read(body, "$.meta.total");
        assertThat(rows).isEmpty();
        assertThat(total.longValue()).isZero();
    }

    @ParameterizedTest(name = "[{0}]")
    @EnumSource(value = ReceiptScopeType.class, names = {"TEAM", "ORGANIZATION"})
    @DisplayName("日付と金額の範囲は両端を含む")
    void dateAndAmountBoundsIncludeEndpoints(ReceiptScopeType scopeType) throws Exception {
        Fixture f = fixtures.get(scopeType);
        Long a = searchReceipt(f, "青空商店", "5500", 2, false);
        Long b = searchReceipt(f, "青空工房", "7000", 3, true);
        searchReceipt(f, "青空日付前", "6000", 1, false);
        searchReceipt(f, "青空日付後", "6000", 4, false);
        searchReceipt(f, "青空金額下", "5499", 2, false);
        searchReceipt(f, "青空金額上", "7001", 3, false);
        em.flush();
        em.clear();
        for (Role role : MANAGERS) {
            MvcResult result = mvc.perform(auth(request(f, Route.LIST, f.scopeId())
                    .param("recipient_name", "青空").param("issued_from", "2026-04-02")
                    .param("issued_to", "2026-04-03").param("amount_min", "5500")
                    .param("amount_max", "7000"), f.users().get(role))).andReturn();
            assertThat(result.getResponse().getStatus()).isEqualTo(200);
            String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
            List<Number> ids = com.jayway.jsonpath.JsonPath.read(body, "$.data[*].id");
            assertThat(ids.stream().map(Number::longValue).toList()).containsExactlyInAnyOrder(a, b);
            Number total = com.jayway.jsonpath.JsonPath.read(body, "$.meta.total");
            assertThat(total.longValue()).isEqualTo(2);
        }
    }

    @ParameterizedTest(name = "[{0}]")
    @EnumSource(value = ReceiptScopeType.class, names = {"TEAM", "ORGANIZATION"})
    @DisplayName("空白だけの受領者名は未指定と同じ一覧を返す")
    void blankRecipientNameIsUnspecified(ReceiptScopeType scopeType) throws Exception {
        Fixture f = fixtures.get(scopeType);
        MvcResult baseline = mvc.perform(auth(request(f, Route.LIST, f.scopeId())
                .param("size", "100"), f.users().get(Role.ADMIN))).andReturn();
        MvcResult blank = mvc.perform(auth(request(f, Route.LIST, f.scopeId())
                .param("size", "100").param("recipient_name", "  \t  "),
                f.users().get(Role.ADMIN))).andReturn();
        assertThat(baseline.getResponse().getStatus()).isEqualTo(200);
        assertThat(blank.getResponse().getStatus()).isEqualTo(200);
        String expected = baseline.getResponse().getContentAsString(StandardCharsets.UTF_8);
        String actual = blank.getResponse().getContentAsString(StandardCharsets.UTF_8);
        List<Number> expectedIds = com.jayway.jsonpath.JsonPath.read(expected, "$.data[*].id");
        List<Number> actualIds = com.jayway.jsonpath.JsonPath.read(actual, "$.data[*].id");
        assertThat(expectedIds).isNotEmpty();
        assertThat(actualIds).containsExactlyElementsOf(expectedIds);
        Number expectedTotal = com.jayway.jsonpath.JsonPath.read(expected, "$.meta.total");
        Number actualTotal = com.jayway.jsonpath.JsonPath.read(actual, "$.meta.total");
        assertThat(actualTotal.longValue()).isEqualTo(expectedTotal.longValue());
    }

    @ParameterizedTest(name = "[{0}]")
    @EnumSource(value = ReceiptScopeType.class, names = {"TEAM", "ORGANIZATION"})
    @DisplayName("最終日の最終マイクロ秒を含み翌日零時を除外する")
    void issuedToIncludesLastMicrosecondButNotNextDay(ReceiptScopeType scopeType) throws Exception {
        Fixture f = fixtures.get(scopeType);
        Long last = searchReceipt(f, "日内境界受領者", "100", LocalDateTime.of(2026, 4, 3, 23, 59, 59, 999_999_000), false);
        searchReceipt(f, "日内境界受領者", "100", LocalDateTime.of(2026, 4, 4, 0, 0), false);
        em.flush();
        em.clear();
        MvcResult result = mvc.perform(auth(request(f, Route.LIST, f.scopeId())
                .param("recipient_name", "日内境界").param("issued_to", "2026-04-03"),
                f.users().get(Role.ADMIN))).andReturn();
        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        List<Number> ids = com.jayway.jsonpath.JsonPath.read(body, "$.data[*].id");
        assertThat(ids.stream().map(Number::longValue).toList()).containsExactly(last);
        Number total = com.jayway.jsonpath.JsonPath.read(body, "$.meta.total");
        assertThat(total.longValue()).isEqualTo(1);
    }

    @ParameterizedTest(name = "[{0}]")
    @EnumSource(value = ReceiptScopeType.class, names = {"TEAM", "ORGANIZATION"})
    @DisplayName("無効状態で絞る")
    void voidedFilterSeparatesStates(ReceiptScopeType scopeType) throws Exception {
        Fixture f = fixtures.get(scopeType);
        Long active = searchReceipt(f, "青空商店", "5500", 2, false);
        Long voided = searchReceipt(f, "青空工房", "7000", 3, true);
        em.flush();
        em.clear();
        for (boolean flag : List.of(false, true)) {
            MvcResult result = mvc.perform(auth(request(f, Route.LIST, f.scopeId())
                    .param("recipient_name", "青空").param("is_voided", Boolean.toString(flag)),
                    f.users().get(Role.DEPUTY_WITH_MANAGE))).andReturn();
            assertThat(result.getResponse().getStatus()).isEqualTo(200);
            List<Number> ids = com.jayway.jsonpath.JsonPath.read(
                    result.getResponse().getContentAsString(StandardCharsets.UTF_8), "$.data[*].id");
            assertThat(ids.stream().map(Number::longValue).toList()).containsExactly(flag ? voided : active);
        }
    }

    @ParameterizedTest(name = "[{0}]")
    @EnumSource(value = ReceiptScopeType.class, names = {"TEAM", "ORGANIZATION"})
    @DisplayName("不正日付・逆転した範囲・負の金額は入力エラー")
    void invalidRangesAreRejected(ReceiptScopeType scopeType) throws Exception {
        Fixture f = fixtures.get(scopeType);
        for (String[] pair : List.of(new String[]{"issued_from", "2026-04-03", "issued_to", "2026-04-02"},
                new String[]{"amount_min", "2", "amount_max", "1"},
                new String[]{"amount_min", "-1", "amount_max", "1"},
                new String[]{"amount_min", "0", "amount_max", "-1"},
                new String[]{"issued_from", "2026-02-30", "issued_to", "2026-04-02"},
                new String[]{"issued_from", "2026-04-02", "issued_to", "invalid"},
                new String[]{"page", String.valueOf(Integer.MAX_VALUE), "size", "20"})) {
            MvcResult result = mvc.perform(auth(request(f, Route.LIST, f.scopeId())
                    .param(pair[0], pair[1]).param(pair[2], pair[3]), f.users().get(Role.ADMIN))).andReturn();
            assertThat(result.getResponse().getStatus()).isEqualTo(400);
        }
    }

    @Test
    @DisplayName("同時刻の一致結果はID降順で全件照合後にページング")
    void recipientMatchesArePagedAfterStableSort() throws Exception {
        Fixture f = fixtures.get(ReceiptScopeType.TEAM);
        Long first = searchReceipt(f, "順序試験商店", "100", 2, false);
        Long second = searchReceipt(f, "順序試験工房", "100", 2, false);
        em.flush();
        em.clear();
        MvcResult result = mvc.perform(auth(request(f, Route.LIST, f.scopeId())
                .param("recipient_name", " 順序試験 ").param("page", "1").param("size", "1"),
                f.users().get(Role.ADMIN))).andReturn();
        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        List<Number> ids = com.jayway.jsonpath.JsonPath.read(body, "$.data[*].id");
        assertThat(ids.stream().map(Number::longValue).toList()).containsExactly(first);
        Number total = com.jayway.jsonpath.JsonPath.read(body, "$.meta.total");
        assertThat(total.longValue()).isEqualTo(2);
        assertThat(second).isGreaterThan(first);
    }

    @Test
    @DisplayName("候補499件と500件は照合し501件は絞り込みエラー")
    void candidateLimitBoundaries() throws Exception {
        Fixture f = fixtures.get(ReceiptScopeType.TEAM);
        for (int i = 0; i < 501; i++) {
            searchReceipt(f, "上限試験受領者", Integer.toString(10000 + i), 2, false);
        }
        em.flush();
        em.clear();
        for (int count : List.of(499, 500, 501)) {
            long start = System.nanoTime();
            MvcResult result;
            try (com.mannschaft.app.support.test.BoundSqlCapture.Window capture =
                         com.mannschaft.app.support.test.BoundSqlCapture.open()) {
                result = mvc.perform(auth(request(f, Route.LIST, f.scopeId())
                        .param("recipient_name", "上限試験").param("amount_min", "10000")
                        .param("amount_max", Integer.toString(9999 + count)), f.users().get(Role.ADMIN))).andReturn();
                long receiptQueries = capture.statements().stream().map(String::toLowerCase)
                        .filter(sql -> sql.startsWith("select") && sql.contains("from receipts ")).count();
                assertThat(receiptQueries).isEqualTo(count > 500 ? 1 : 2);
            }
            long elapsedMillis = (System.nanoTime() - start) / 1_000_000;
            System.out.printf("領収書検索候補=%d 経過=%dms%n", count, elapsedMillis);
            assertThat(result.getResponse().getStatus()).isEqualTo(count > 500 ? 400 : 200);
            String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
            if (count <= 500) {
                Number total = com.jayway.jsonpath.JsonPath.read(body, "$.meta.total");
                assertThat(total.longValue()).isEqualTo(count);
            } else {
                assertThat(body).contains("RECEIPT_035");
            }
        }
        em.clear();
        MvcResult noName = mvc.perform(auth(request(f, Route.LIST, f.scopeId())
                .param("issued_from", "2026-04-02").param("issued_to", "2026-04-02")
                .param("amount_min", "10000").param("amount_max", "10500")
                .param("page", "1").param("size", "20"), f.users().get(Role.ADMIN))).andReturn();
        assertThat(noName.getResponse().getStatus()).isEqualTo(200);
        String body = noName.getResponse().getContentAsString(StandardCharsets.UTF_8);
        Number total = com.jayway.jsonpath.JsonPath.read(body, "$.meta.total");
        List<Object> rows = com.jayway.jsonpath.JsonPath.read(body, "$.data");
        assertThat(total.longValue()).isEqualTo(501);
        assertThat(rows).hasSize(20);
    }

    private Long searchReceipt(Fixture f, String name, String amount, int day, boolean voided) {
        return searchReceipt(f, name, amount, LocalDate.of(2026, 4, day).atTime(12, 0), voided);
    }

    private Long searchReceipt(Fixture f, String name, String amount, LocalDateTime issuedAt, boolean voided) {
        return receipts.save(ReceiptEntity.builder().scopeType(f.scopeType()).scopeId(f.scopeId())
                .receiptNumber("search-" + UUID.randomUUID()).recipientName(name).issuerName("合成発行者")
                .description("合成試験").amount(new BigDecimal(amount)).taxAmount(BigDecimal.ZERO)
                .amountExclTax(new BigDecimal(amount)).paymentDate(issuedAt.toLocalDate())
                .issuedAt(issuedAt).issuedBy(f.users().get(Role.ADMIN))
                .voidedAt(voided ? issuedAt.plusHours(1) : null).build()).getId();
    }

    // ═════════════════════════════════════════════════════════════════════
    // ロール × 管理経路（一覧・詳細・PDF）
    // ═════════════════════════════════════════════════════════════════════

    static Stream<Arguments> matrix() {
        return Stream.of(ReceiptScopeType.TEAM, ReceiptScopeType.ORGANIZATION).flatMap(scope ->
                Arrays.stream(Role.values()).flatMap(role ->
                        Arrays.stream(Route.values()).map(route -> Arguments.of(scope, role, route))));
    }

    @ParameterizedTest(name = "[{0}] {1} × {2}")
    @MethodSource("matrix")
    @DisplayName("一覧・詳細・PDF は ADMIN と RECEIPT_MANAGE 付き DEPUTY_ADMIN だけが 200、他は 403 COMMON_002（宛名・金額・PDF を返さない）")
    void manageRoutes(ReceiptScopeType scopeType, Role role, Route route) throws Exception {
        Fixture f = fixtures.get(scopeType);
        long archivesBefore = archives.count();
        MvcResult result = mvc.perform(auth(request(f, route, f.scopeId()), f.users().get(role))).andReturn();
        if (MANAGERS.contains(role)) {
            assertThat(result.getResponse().getStatus())
                    .as("%s は %s を許される: %s", role, route, result.getResponse().getContentAsString())
                    .isEqualTo(200);
            switch (route) {
                case DETAIL_OTHER -> assertThat(result.getResponse().getContentAsString(StandardCharsets.UTF_8))
                        .contains(RECIPIENT_PREFIX + "other");
                case PDF_OTHER, PDF_OWN -> assertThat(result.getResponse().getContentAsByteArray()).isEqualTo(PDF);
                default -> { }
            }
        } else {
            expectForbidden(result);
            assertThat(archives.count()).as("拒否時に PDF 原本を新たに作らない").isEqualTo(archivesBefore);
        }
    }

    @ParameterizedTest(name = "[{0}]")
    @EnumSource(value = ReceiptScopeType.class, names = {"TEAM", "ORGANIZATION"})
    @DisplayName("権限のない者が原本未作成の領収書の PDF を叩いても 403 で、receipt_pdf_archives が増えない")
    void deniedPdfDoesNotCreateArchive(ReceiptScopeType scopeType) throws Exception {
        Fixture f = fixtures.get(scopeType);
        for (Role role : List.of(Role.DEPUTY_WITHOUT_MANAGE, Role.MEMBER, Role.SUPPORTER, Role.SYSTEM_ADMIN_ONLY,
                Role.OTHER_TENANT_ADMIN)) {
            expectForbidden(mvc.perform(auth(get("/api/v1/admin/receipts/{id}/pdf", f.unarchivedReceiptId())
                    .param("scopeType", scopeType.name()).param("scopeId", f.scopeId().toString()),
                    f.users().get(role))).andReturn());
        }
        em.flush();
        assertThat(((Number) em.createNativeQuery(
                        "SELECT COUNT(*) FROM receipt_pdf_archives WHERE receipt_id = :id")
                .setParameter("id", f.unarchivedReceiptId()).getSingleResult()).longValue())
                .as("拒否された要求で原本を生成・保存しない").isZero();
    }

    // ═════════════════════════════════════════════════════════════════════
    // 存在の秘匿
    // ═════════════════════════════════════════════════════════════════════

    @ParameterizedTest(name = "[{0}]")
    @EnumSource(value = ReceiptScopeType.class, names = {"TEAM", "ORGANIZATION"})
    @DisplayName("不在 ID: 権限ありは 404 RECEIPT_002、権限なしは実在 ID と同じ 403（有無を漏らさない）")
    void missingId(ReceiptScopeType scopeType) throws Exception {
        Fixture f = fixtures.get(scopeType);
        for (Role role : MANAGERS) {
            for (String path : List.of("/api/v1/admin/receipts/{id}", "/api/v1/admin/receipts/{id}/pdf")) {
                MvcResult result = mvc.perform(auth(get(path, Long.MAX_VALUE).param("scopeType", scopeType.name())
                        .param("scopeId", f.scopeId().toString()), f.users().get(role))).andReturn();
                assertThat(result.getResponse().getStatus()).as("%s %s", role, path).isEqualTo(404);
                assertThat(result.getResponse().getContentAsString()).contains("RECEIPT_002");
            }
        }
        for (Role role : List.of(Role.DEPUTY_WITHOUT_MANAGE, Role.MEMBER, Role.SUPPORTER, Role.SYSTEM_ADMIN_ONLY)) {
            for (String path : List.of("/api/v1/admin/receipts/{id}", "/api/v1/admin/receipts/{id}/pdf")) {
                String missing = expectForbidden(mvc.perform(auth(get(path, Long.MAX_VALUE)
                        .param("scopeType", scopeType.name()).param("scopeId", f.scopeId().toString()),
                        f.users().get(role))).andReturn());
                String existing = expectForbidden(mvc.perform(auth(get(path, f.otherReceiptId())
                        .param("scopeType", scopeType.name()).param("scopeId", f.scopeId().toString()),
                        f.users().get(role))).andReturn());
                assertThat(errorCode(missing)).as("%s %s 不在と実在で同じ応答", role, path).isEqualTo(errorCode(existing));
            }
        }
    }

    @ParameterizedTest(name = "[{0}]")
    @EnumSource(value = ReceiptScopeType.class, names = {"TEAM", "ORGANIZATION"})
    @DisplayName("他テナントの ADMIN: 被害側 scopeId 指定は 403 COMMON_002、自分の scopeId＋他テナントの領収書 ID は 404 RECEIPT_002")
    void otherTenantAdmin(ReceiptScopeType scopeType) throws Exception {
        Fixture f = fixtures.get(scopeType);
        Long attacker = f.users().get(Role.OTHER_TENANT_ADMIN);
        for (Route route : Route.values()) {
            expectForbidden(mvc.perform(auth(request(f, route, f.scopeId()), attacker)).andReturn());
        }
        for (String path : List.of("/api/v1/admin/receipts/{id}", "/api/v1/admin/receipts/{id}/pdf")) {
            MvcResult result = mvc.perform(auth(get(path, f.otherReceiptId()).param("scopeType", scopeType.name())
                    .param("scopeId", f.foreignScopeId().toString()), attacker)).andReturn();
            assertThat(result.getResponse().getStatus()).as(path).isEqualTo(404);
            assertThat(result.getResponse().getContentAsString()).contains("RECEIPT_002")
                    .doesNotContain(RECIPIENT_PREFIX);
        }
        // 対照: 自テナントの領収書は自分の scopeId で見られる（他テナントでは管理者）。
        MvcResult own = mvc.perform(auth(get("/api/v1/admin/receipts/{id}", f.foreignReceiptId())
                .param("scopeType", scopeType.name()).param("scopeId", f.foreignScopeId().toString()), attacker))
                .andReturn();
        assertThat(own.getResponse().getStatus()).isEqualTo(200);
    }

    // ═════════════════════════════════════════════════════════════════════
    // 一括取得系・発行待ちキュー
    // ═════════════════════════════════════════════════════════════════════

    enum BulkRoute { CSV, ZIP, QUEUE }

    static Stream<Arguments> bulkMatrix() {
        return Stream.of(ReceiptScopeType.TEAM, ReceiptScopeType.ORGANIZATION).flatMap(scope ->
                Arrays.stream(BulkRoute.values()).map(route -> Arguments.of(scope, route)));
    }

    @ParameterizedTest(name = "[{0}] {1}")
    @MethodSource("bulkMatrix")
    @DisplayName("CSV・ZIP 作成・発行待ちキュー一覧: 委譲なし DEPUTY_ADMIN は 403、RECEIPT_MANAGE を委譲された DEPUTY_ADMIN は 2xx")
    void bulkRoutes(ReceiptScopeType scopeType, BulkRoute route) throws Exception {
        Fixture f = fixtures.get(scopeType);
        String csvBody = expectForbidden(mvc.perform(auth(bulkRequest(f, route),
                f.users().get(Role.DEPUTY_WITHOUT_MANAGE))).andReturn());
        assertThat(csvBody).doesNotContain(RECIPIENT_PREFIX).doesNotContain(AMOUNT);

        MvcResult allowed = mvc.perform(auth(bulkRequest(f, route), f.users().get(Role.DEPUTY_WITH_MANAGE))).andReturn();
        assertThat(allowed.getResponse().getStatus())
                .as("%s: %s", route, allowed.getResponse().getContentAsString())
                .isBetween(200, 299);
        if (route == BulkRoute.CSV) {
            assertThat(allowed.getResponse().getContentAsString(StandardCharsets.UTF_8)).contains(RECIPIENT_PREFIX + "other");
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 本人の経路
    // ═════════════════════════════════════════════════════════════════════

    @ParameterizedTest(name = "[{0}]")
    @EnumSource(value = ReceiptScopeType.class, names = {"TEAM", "ORGANIZATION"})
    @DisplayName("本人は管理経路では 403 でも /api/v1/my/receipts/{id}/pdf で自分宛の PDF を 200 で取得できる")
    void ownReceiptViaMyRoute(ReceiptScopeType scopeType) throws Exception {
        Fixture f = fixtures.get(scopeType);
        MvcResult result = mvc.perform(auth(get("/api/v1/my/receipts/{id}/pdf", f.ownReceiptId()),
                f.users().get(Role.MEMBER))).andReturn();
        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        assertThat(result.getResponse().getContentAsByteArray()).isEqualTo(PDF);
    }

    // ═════════════════════════════════════════════════════════════════════
    // 委譲の迂回（RECEIPT_MANAGE は ADMIN だけが権限グループへ含められる）
    // ═════════════════════════════════════════════════════════════════════

    @ParameterizedTest(name = "[{0}]")
    @EnumSource(value = ReceiptScopeType.class, names = {"TEAM", "ORGANIZATION"})
    @DisplayName("委譲なし DEPUTY_ADMIN は RECEIPT_MANAGE 入り権限グループを作成できず 403（ADMIN は 201）")
    void deputyCannotCreateReceiptManageGroup(ReceiptScopeType scopeType) throws Exception {
        Fixture f = fixtures.get(scopeType);
        String body = "{\"name\":\"1107自己委譲\",\"targetRole\":\"DEPUTY_ADMIN\",\"permissionIds\":["
                + receiptManagePermissionId() + "]}";
        long groupsBefore = countReceiptManageGroups(f);

        MvcResult denied = mvc.perform(auth(post(scopeBase(f) + "/permission-groups")
                .contentType(MediaType.APPLICATION_JSON).content(body), f.users().get(Role.DEPUTY_WITHOUT_MANAGE)))
                .andReturn();
        assertThat(denied.getResponse().getStatus()).as(denied.getResponse().getContentAsString()).isEqualTo(403);
        assertThat(denied.getResponse().getContentAsString()).contains("COMMON_002");
        assertThat(countReceiptManageGroups(f)).as("拒否時にグループを作らない").isEqualTo(groupsBefore);

        // 委譲された DEPUTY_ADMIN でも、さらに他者へ委譲するグループは作れない（ADMIN 専用）。
        MvcResult delegatedDeputy = mvc.perform(auth(post(scopeBase(f) + "/permission-groups")
                .contentType(MediaType.APPLICATION_JSON).content(body), f.users().get(Role.DEPUTY_WITH_MANAGE)))
                .andReturn();
        assertThat(delegatedDeputy.getResponse().getStatus()).isEqualTo(403);

        MvcResult admin = mvc.perform(auth(post(scopeBase(f) + "/permission-groups")
                .contentType(MediaType.APPLICATION_JSON).content(body), f.users().get(Role.ADMIN))).andReturn();
        assertThat(admin.getResponse().getStatus()).as(admin.getResponse().getContentAsString()).isEqualTo(201);
    }

    @ParameterizedTest(name = "[{0}]")
    @EnumSource(value = ReceiptScopeType.class, names = {"TEAM", "ORGANIZATION"})
    @DisplayName("委譲なし DEPUTY_ADMIN は ADMIN が作った RECEIPT_MANAGE 入りグループを自分へ割り当てられず 403、管理経路も 403 のまま")
    void deputyCannotSelfAssignReceiptManageGroup(ReceiptScopeType scopeType) throws Exception {
        Fixture f = fixtures.get(scopeType);
        Long deputy = f.users().get(Role.DEPUTY_WITHOUT_MANAGE);
        Long groupId = insertGroup(scopeType == ReceiptScopeType.TEAM, f.scopeId(), "DEPUTY_ADMIN");
        em.flush();

        MvcResult denied = mvc.perform(auth(put(scopeBase(f) + "/members/{userId}/permission-groups", deputy)
                .contentType(MediaType.APPLICATION_JSON).content("{\"groupIds\":[" + groupId + "]}"), deputy))
                .andReturn();
        assertThat(denied.getResponse().getStatus()).as(denied.getResponse().getContentAsString()).isEqualTo(403);
        assertThat(denied.getResponse().getContentAsString()).contains("COMMON_002");
        em.flush();
        assertThat(((Number) em.createNativeQuery(
                        "SELECT COUNT(*) FROM user_permission_groups WHERE user_id = :uid AND group_id = :gid")
                .setParameter("uid", deputy).setParameter("gid", groupId).getSingleResult()).longValue())
                .as("拒否時に割り当てない").isZero();
        expectForbidden(mvc.perform(auth(request(f, Route.LIST, f.scopeId()), deputy)).andReturn());
    }

    private String scopeBase(Fixture f) {
        return f.scopeType() == ReceiptScopeType.TEAM
                ? "/api/v1/teams/" + teams.findById(f.scopeId()).orElseThrow().getSlug()
                : "/api/v1/organizations/" + organizations.findById(f.scopeId()).orElseThrow().getSlug();
    }

    private Long receiptManagePermissionId() {
        return ((Number) em.createNativeQuery("SELECT id FROM permissions WHERE name = :pn")
                .setParameter("pn", RECEIPT_MANAGE).getSingleResult()).longValue();
    }

    private long countReceiptManageGroups(Fixture f) {
        em.flush();
        String column = f.scopeType() == ReceiptScopeType.TEAM ? "team_id" : "organization_id";
        return ((Number) em.createNativeQuery("SELECT COUNT(*) FROM permission_groups pg "
                        + "JOIN permission_group_permissions pgp ON pgp.group_id = pg.id "
                        + "JOIN permissions p ON p.id = pgp.permission_id "
                        + "WHERE pg." + column + " = :sid AND p.name = :pn")
                .setParameter("sid", f.scopeId()).setParameter("pn", RECEIPT_MANAGE).getSingleResult()).longValue();
    }

    // ═════════════════════════════════════════════════════════════════════
    // 判定・リクエスト
    // ═════════════════════════════════════════════════════════════════════

    private MockHttpServletRequestBuilder request(Fixture f, Route route, Long scopeId) {
        MockHttpServletRequestBuilder builder = switch (route) {
            case LIST -> get("/api/v1/admin/receipts");
            case DETAIL_OTHER -> get("/api/v1/admin/receipts/{id}", f.otherReceiptId());
            case PDF_OTHER -> get("/api/v1/admin/receipts/{id}/pdf", f.otherReceiptId());
            case DETAIL_OWN -> get("/api/v1/admin/receipts/{id}", f.ownReceiptId());
            case PDF_OWN -> get("/api/v1/admin/receipts/{id}/pdf", f.ownReceiptId());
        };
        return builder.param("scopeType", f.scopeType().name()).param("scopeId", scopeId.toString());
    }

    private MockHttpServletRequestBuilder bulkRequest(Fixture f, BulkRoute route) {
        return switch (route) {
            case CSV -> get("/api/v1/admin/receipts/export")
                    .param("scopeType", f.scopeType().name()).param("scopeId", f.scopeId().toString());
            case ZIP -> post("/api/v1/admin/receipts/download-zip").contentType(MediaType.APPLICATION_JSON)
                    .content("{\"scopeType\":\"" + f.scopeType().name() + "\",\"scopeId\":" + f.scopeId() + "}");
            case QUEUE -> get("/api/v1/admin/receipt-queue")
                    .param("scopeType", f.scopeType().name()).param("scopeId", f.scopeId().toString());
        };
    }

    private MockHttpServletRequestBuilder auth(MockHttpServletRequestBuilder builder, Long actor) {
        return builder.header("Authorization", "Bearer " + tokens.issueAccessToken(actor, List.of("MEMBER")));
    }

    /** 403 COMMON_002 で、宛名・金額・PDF 本体を含まないこと。本文を返す。 */
    private String expectForbidden(MvcResult result) throws Exception {
        String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(result.getResponse().getStatus()).as("403 であること: %s", body).isEqualTo(403);
        assertThat(body).contains("COMMON_002")
                .doesNotContain(RECIPIENT_PREFIX)
                .doesNotContain(AMOUNT)
                .doesNotContain("%PDF");
        return body;
    }

    private static String errorCode(String body) {
        return com.jayway.jsonpath.JsonPath.read(body, "$.error.code");
    }

    // ═════════════════════════════════════════════════════════════════════
    // フィクスチャ
    // ═════════════════════════════════════════════════════════════════════

    private Fixture build(ReceiptScopeType scopeType, long userBase) throws Exception {
        boolean team = scopeType == ReceiptScopeType.TEAM;
        Long scopeId = team ? team("被害側") : organization("被害側");
        Long foreignScopeId = team ? team("他テナント") : organization("他テナント");
        ScopeType membershipScope = team ? ScopeType.TEAM : ScopeType.ORGANIZATION;
        Map<Role, Long> users = new EnumMap<>(Role.class);
        long seq = userBase;
        for (Role role : Role.values()) {
            long userId = ++seq;
            MembershipTestHelper.insertActiveUser(em, userId);
            users.put(role, userId);
        }
        long otherRecipient = ++seq;
        MembershipTestHelper.insertActiveUser(em, otherRecipient);

        assignRole(users.get(Role.ADMIN), "ADMIN", team, scopeId);
        assignRole(users.get(Role.DEPUTY_WITH_MANAGE), "DEPUTY_ADMIN", team, scopeId);
        assignRole(users.get(Role.DEPUTY_WITHOUT_MANAGE), "DEPUTY_ADMIN", team, scopeId);
        assignRole(users.get(Role.OTHER_TENANT_ADMIN), "ADMIN", team, foreignScopeId);
        MembershipTestHelper.insertUserRole(em, users.get(Role.SYSTEM_ADMIN_ONLY), "SYSTEM_ADMIN", null, null);
        for (Role role : List.of(Role.ADMIN, Role.DEPUTY_WITH_MANAGE, Role.DEPUTY_WITHOUT_MANAGE, Role.MEMBER,
                Role.MEMBER_WITH_MEMBER_GROUP)) {
            MembershipTestHelper.insertMembership(em, users.get(role), membershipScope, scopeId, RoleKind.MEMBER);
        }
        MembershipTestHelper.insertMembership(em, otherRecipient, membershipScope, scopeId, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, users.get(Role.SUPPORTER), membershipScope, scopeId, RoleKind.SUPPORTER);
        MembershipTestHelper.insertMembership(em, users.get(Role.OTHER_TENANT_ADMIN), membershipScope, foreignScopeId,
                RoleKind.MEMBER);

        if (team) {
            MembershipTestHelper.grantTeamDeputyPermission(em, users.get(Role.DEPUTY_WITH_MANAGE), scopeId, RECEIPT_MANAGE);
        } else {
            MembershipTestHelper.grantOrganizationDeputyPermission(em, users.get(Role.DEPUTY_WITH_MANAGE), scopeId,
                    RECEIPT_MANAGE);
        }
        grantMemberTargetGroup(users.get(Role.MEMBER_WITH_MEMBER_GROUP), team, scopeId);

        Long admin = users.get(Role.ADMIN);
        Long otherReceiptId = receipt(scopeType, scopeId, otherRecipient, "other", admin, true);
        Long ownReceiptId = receipt(scopeType, scopeId, users.get(Role.MEMBER), "own", admin, true);
        Long unarchivedReceiptId = receipt(scopeType, scopeId, otherRecipient, "unarchived", admin, false);
        Long foreignReceiptId = receipt(scopeType, foreignScopeId, otherRecipient, "foreign",
                users.get(Role.OTHER_TENANT_ADMIN), true);
        return new Fixture(scopeType, scopeId, foreignScopeId, otherReceiptId, ownReceiptId, unarchivedReceiptId,
                foreignReceiptId, users);
    }

    private void assignRole(Long userId, String roleName, boolean team, Long scopeId) {
        MembershipTestHelper.insertUserRole(em, userId, roleName, team ? scopeId : null, team ? null : scopeId);
    }

    /** RECEIPT_MANAGE を権限カタログへ登録する（テストスキーマは Flyway を当てないため空表）。 */
    private void ensureReceiptManagePermission() {
        em.createNativeQuery("INSERT INTO permissions (name, display_name, scope, created_at, updated_at) "
                        + "SELECT :pn, '領収書の管理', 'TEAM', NOW(), NOW() FROM DUAL "
                        + "WHERE NOT EXISTS (SELECT 1 FROM permissions WHERE name = :pn)")
                .setParameter("pn", RECEIPT_MANAGE).executeUpdate();
    }

    /** 対象ロールが MEMBER の権限グループに RECEIPT_MANAGE を入れて付ける（DEPUTY_ADMIN でないので効かない）。 */
    private void grantMemberTargetGroup(Long userId, boolean team, Long scopeId) {
        Long groupId = insertGroup(team, scopeId, "MEMBER");
        em.createNativeQuery("INSERT INTO user_permission_groups (user_id, group_id, created_at) VALUES (:uid, :gid, NOW())")
                .setParameter("uid", userId).setParameter("gid", groupId).executeUpdate();
    }

    /** RECEIPT_MANAGE だけを含む権限グループを作る（割当はしない）。 */
    private Long insertGroup(boolean team, Long scopeId, String targetRole) {
        String groupName = "receipt1107-pg-" + UUID.randomUUID();
        em.createNativeQuery("INSERT INTO permission_groups (team_id, organization_id, target_role, name, "
                        + "created_at, updated_at) VALUES (:tid, :oid, :role, :name, NOW(), NOW())")
                .setParameter("tid", team ? scopeId : null)
                .setParameter("oid", team ? null : scopeId)
                .setParameter("role", targetRole)
                .setParameter("name", groupName).executeUpdate();
        Long groupId = ((Number) em.createNativeQuery("SELECT id FROM permission_groups WHERE name = :name")
                .setParameter("name", groupName).getSingleResult()).longValue();
        em.createNativeQuery("INSERT INTO permission_group_permissions (group_id, permission_id, created_at) "
                        + "SELECT :gid, p.id, NOW() FROM permissions p WHERE p.name = :pn")
                .setParameter("gid", groupId).setParameter("pn", RECEIPT_MANAGE).executeUpdate();
        return groupId;
    }

    private Long organization(String name) {
        return organizations.save(OrganizationEntity.builder().slug(slug()).name("1107" + name)
                .orgType(OrganizationEntity.OrgType.COMMUNITY).visibility(OrganizationEntity.Visibility.PRIVATE)
                .hierarchyVisibility(OrganizationEntity.HierarchyVisibility.NONE).supporterEnabled(true).build()).getId();
    }

    private Long team(String name) {
        return teams.save(TeamEntity.builder().slug(slug()).name("1107" + name)
                .visibility(TeamEntity.Visibility.MEMBERS_AND_ABOVE).supporterEnabled(true).build()).getId();
    }

    private static String slug() {
        return "cmp1107-" + UUID.randomUUID().toString().substring(0, 16);
    }

    private Long receipt(ReceiptScopeType scope, Long scopeId, long recipient, String label, Long issuedBy,
                         boolean archived) throws Exception {
        Long id = receipts.save(ReceiptEntity.builder().scopeType(scope).scopeId(scopeId)
                .receiptNumber("1107-" + UUID.randomUUID()).recipientUserId(recipient)
                .recipientName(RECIPIENT_PREFIX + label).recipientAddress("1107検証専用住所")
                .issuerName("1107発行元").description("1107検証領収")
                .amount(new BigDecimal(AMOUNT)).taxAmount(new BigDecimal("7000"))
                .amountExclTax(new BigDecimal("70001")).paymentDate(LocalDate.of(2026, 1, 1)).issuedBy(issuedBy)
                .build()).getId();
        if (archived) {
            String key = "cmp1107/" + id + ".pdf";
            storedPdf.put(key, PDF);
            archives.save(ReceiptPdfArchiveEntity.builder().receiptId(id).archiveKind(ReceiptArchiveKind.ORIGINAL)
                    .storageKey(key)
                    .contentSha256(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(PDF)))
                    .byteSize((long) PDF.length).retentionUntil(LocalDate.of(2033, 1, 1))
                    .retentionBackend("APP_ONLY").build());
        }
        return id;
    }
}
