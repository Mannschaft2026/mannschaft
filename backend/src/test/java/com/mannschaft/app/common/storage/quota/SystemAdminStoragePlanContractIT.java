package com.mannschaft.app.common.storage.quota;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mannschaft.app.common.visibility.perf.SqlIntentCounter;
import com.mannschaft.app.organization.entity.OrganizationEntity;
import com.mannschaft.app.organization.repository.OrganizationRepository;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.team.entity.TeamEntity;
import com.mannschaft.app.team.repository.TeamRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * CMP-261224-1648 — 運営のストレージプラン API（一覧・名前と容量の編集・全体の使用状況）の実 DB・実 Security 契約。
 */
@DisplayName("運営ストレージプラン API（実DB・実Security）")
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@Transactional
class SystemAdminStoragePlanContractIT extends AbstractMySqlIntegrationTest {

    private static final String PLANS = "/api/v1/system-admin/storage-plans";
    private static final String USAGE = "/api/v1/system-admin/storage-usage";
    private static final long GB = 1024L * 1024L * 1024L;
    private static final long MAX_INCLUDED = 1L << 50;

    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper mapper;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private TeamRepository teamRepository;
    @Autowired private OrganizationRepository organizationRepository;
    @PersistenceContext private EntityManager entityManager;

    @BeforeEach
    void clean() {
        // 取引はテストごとに巻き戻る。他の試験が残した行に件数の期待が左右されないようにする。
        jdbc.update("DELETE FROM storage_usage_logs");
        jdbc.update("DELETE FROM storage_subscriptions");
        jdbc.update("DELETE FROM storage_plans");
    }

    // ---- 認可 ----

    @Test
    @DisplayName("3 つの入口とも、未認証は 401・一般ユーザーとテナント ADMIN は 403 で、プランは変わらない")
    void 認可() throws Exception {
        long id = plan("フリー", "TEAM", 5 * GB, 5 * GB, null, true, 1, false);
        String body = body("奪取", GB);
        mvc.perform(get(PLANS)).andExpect(status().isUnauthorized());
        mvc.perform(get(USAGE)).andExpect(status().isUnauthorized());
        mvc.perform(put(PLANS + "/" + id).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isUnauthorized());
        for (String role : List.of("MEMBER", "ADMIN")) {
            mvc.perform(get(PLANS).with(user("1").roles(role))).andExpect(status().isForbidden());
            mvc.perform(get(USAGE).with(user("1").roles(role))).andExpect(status().isForbidden());
            mvc.perform(put(PLANS + "/" + id).with(user("1").roles(role))
                            .contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isForbidden());
        }
        assertThat(column(id, "name")).isEqualTo("フリー");
    }

    // ---- 一覧 ----

    @Test
    @DisplayName("一覧は論理削除を除き、対象種別・表示順の順に返す。料金は返さない")
    void 一覧() throws Exception {
        plan("T2", "TEAM", 2 * GB, 2 * GB, null, false, 2, false);
        plan("消えた", "TEAM", GB, GB, null, false, 0, true);
        plan("T1", "TEAM", GB, null, null, true, 1, false);
        plan("O1", "ORGANIZATION", 50 * GB, 50 * GB, null, true, 1, false);

        JsonNode data = call(PLANS).get("data");

        assertThat(texts(data, "name")).containsExactly("O1", "T1", "T2");
        JsonNode t1 = data.get(1);
        assertThat(t1.get("scopeLevel").asText()).isEqualTo("TEAM");
        assertThat(t1.get("includedBytes").asLong()).isEqualTo(GB);
        assertThat(t1.get("maxBytes").isNull()).isTrue();
        assertThat(t1.get("isDefault").asBoolean()).isTrue();
        assertThat(t1.has("priceMonthly")).isFalse();
        assertThat(t1.has("pricePerExtraGb")).isFalse();
    }

    @Test
    @DisplayName("プランが 0 件なら空配列で 200")
    void 一覧0件() throws Exception {
        assertThat(call(PLANS).get("data")).isEmpty();
    }

    // ---- 編集 ----

    @Test
    @DisplayName("超過単価の無いプランは、名前と容量を変えると上限も同じ値になる")
    void 編集() throws Exception {
        long id = plan("フリー", "TEAM", 5 * GB, 5 * GB, null, true, 3, false);

        JsonNode data = update(id, body("フリー改", 2 * GB), 200).get("data");

        assertThat(data.get("name").asText()).isEqualTo("フリー改");
        assertThat(data.get("includedBytes").asLong()).isEqualTo(2 * GB);
        assertThat(data.get("maxBytes").asLong()).isEqualTo(2 * GB);
        assertThat(column(id, "included_bytes")).isEqualTo(String.valueOf(2 * GB));
        assertThat(column(id, "max_bytes")).isEqualTo(String.valueOf(2 * GB));
        assertThat(column(id, "sort_order")).isEqualTo("3");
        assertThat(column(id, "scope_level")).isEqualTo("TEAM");
    }

    @Test
    @DisplayName("料金などの知らない項目を送っても、料金・既定・対象種別は変わらない")
    void 料金は変わらない() throws Exception {
        long id = plan("有料", "TEAM", 5 * GB, 100 * GB, "12.50", false, 1, false);
        jdbc.update("UPDATE storage_plans SET price_monthly = 980, price_yearly = 9800 WHERE id = ?", id);
        String body = "{\"name\":\"有料\",\"includedBytes\":" + (10 * GB) + ",\"priceMonthly\":0,"
                + "\"priceYearly\":0,\"pricePerExtraGb\":null,\"maxBytes\":1,\"isDefault\":true,"
                + "\"scopeLevel\":\"PERSONAL\"}";

        update(id, body, 200);

        assertThat(column(id, "price_monthly")).isEqualTo("980.00");
        assertThat(column(id, "price_yearly")).isEqualTo("9800.00");
        assertThat(column(id, "price_per_extra_gb")).isEqualTo("12.50");
        assertThat(column(id, "max_bytes")).as("超過課金ありは上限を保つ").isEqualTo(String.valueOf(100 * GB));
        assertThat(jdbc.queryForObject("SELECT is_default FROM storage_plans WHERE id = ?", Boolean.class, id))
                .isFalse();
        assertThat(column(id, "scope_level")).isEqualTo("TEAM");
    }

    @Test
    @DisplayName("超過課金ありのプランで無料枠が上限を超えたら、上限も無料枠に合わせる")
    void 上限が無料枠を下回らない() throws Exception {
        long id = plan("有料", "TEAM", 5 * GB, 10 * GB, "1.00", false, 1, false);

        update(id, body("有料", 20 * GB), 200);

        assertThat(column(id, "max_bytes")).isEqualTo(String.valueOf(20 * GB));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"includedBytes\":1}",
            "{\"name\":\"\",\"includedBytes\":1}",
            "{\"name\":\"   \",\"includedBytes\":1}",
            "{\"name\":\"　　\",\"includedBytes\":1}",
            "{\"name\":\"a\"}",
            "{\"name\":\"a\",\"includedBytes\":0}",
            "{\"name\":\"a\",\"includedBytes\":-1}",
            "{\"name\":\"a\",\"includedBytes\":1125899906842625}",
            "{\"name\":\"a\",\"includedBytes\":\"abc\"}"
    })
    @DisplayName("名前・容量が不正なら 400 で変わらない")
    void 不正は400(String body) throws Exception {
        long id = plan("フリー", "TEAM", 5 * GB, 5 * GB, null, true, 1, false);
        update(id, body, 400);
        assertThat(column(id, "name")).isEqualTo("フリー");
        assertThat(column(id, "included_bytes")).isEqualTo(String.valueOf(5 * GB));
    }

    @Test
    @DisplayName("名前 100 字・容量 1 と 1 PiB は通り、101 字は 400")
    void 境界値() throws Exception {
        long id = plan("フリー", "TEAM", 5 * GB, 5 * GB, null, true, 1, false);
        update(id, body("あ".repeat(100), 1), 200);
        update(id, body("a", MAX_INCLUDED), 200);
        update(id, body("あ".repeat(101), 1), 400);
    }

    @Test
    @DisplayName("存在しない ID と論理削除済みの ID は 404")
    void 不在は404() throws Exception {
        long deleted = plan("消えた", "TEAM", GB, GB, null, false, 1, true);
        update(999_999_999L, body("a", GB), 404);
        update(deleted, body("a", GB), 404);
    }

    @Test
    @DisplayName("編集を始めたあとに名前か容量が変わっていたら 409 で、他の人の変更を戻さない")
    void 競合は409() throws Exception {
        long id = plan("フリー", "TEAM", 5 * GB, 5 * GB, null, true, 1, false);
        update(id, body("フリー", 9 * GB), 200);

        String staleBytes = "{\"name\":\"改名\",\"includedBytes\":" + 5 * GB
                + ",\"expectedName\":\"フリー\",\"expectedIncludedBytes\":" + 5 * GB + "}";
        assertThat(send(id, staleBytes, 409).get("error").get("code").asText()).isEqualTo("STORAGE_QUOTA_004");
        String staleName = "{\"name\":\"旧名\",\"includedBytes\":" + GB
                + ",\"expectedName\":\"旧名\",\"expectedIncludedBytes\":" + 9 * GB + "}";
        send(id, staleName, 409);

        assertThat(column(id, "name")).isEqualTo("フリー");
        assertThat(column(id, "included_bytes")).isEqualTo(String.valueOf(9 * GB));
    }

    @Test
    @DisplayName("編集を始めたときの値を送らなければ 400")
    void 編集前の値は必須() throws Exception {
        long id = plan("フリー", "TEAM", 5 * GB, 5 * GB, null, true, 1, false);
        send(id, "{\"name\":\"a\",\"includedBytes\":1,\"expectedName\":\"フリー\"}", 400);
        send(id, "{\"name\":\"a\",\"includedBytes\":1,\"expectedIncludedBytes\":1}", 400);
        assertThat(column(id, "name")).isEqualTo("フリー");
    }

    // ---- 使用状況 ----

    @Test
    @DisplayName("使用状況は全スコープを使用率の降順で返し、削除済みは名前 null で行を残し、個人は名前を出さない")
    void 使用状況() throws Exception {
        long small = plan("小", "TEAM", 100, 100L, null, true, 1, false);
        long big = plan("大", "ORGANIZATION", 1000, 1000L, null, true, 1, false);
        long team = team("サッカー部");
        long org = organization("町内会");
        subscription("TEAM", team, small, 90);
        subscription("ORGANIZATION", org, big, 500);
        subscription("PERSONAL", 777L, small, 150);
        subscription("TEAM", 888_888L, big, 10);

        JsonNode json = call(USAGE);
        JsonNode data = json.get("data");

        assertThat(texts(data, "scopeType")).containsExactly("PERSONAL", "TEAM", "ORGANIZATION", "TEAM");
        assertThat(data.get(0).get("scopeName").isNull()).isTrue();
        assertThat(data.get(0).get("scopeId").asLong()).isEqualTo(777L);
        assertThat(data.get(0).get("usagePercent").asDouble()).isEqualTo(150.0);
        assertThat(data.get(1).get("scopeName").asText()).isEqualTo("サッカー部");
        assertThat(data.get(1).get("planName").asText()).isEqualTo("小");
        assertThat(data.get(2).get("scopeName").asText()).isEqualTo("町内会");
        assertThat(data.get(3).get("scopeName").isNull()).isTrue();
        assertThat(json.get("meta").get("total").asLong()).isEqualTo(4);

        assertThat(texts(call(USAGE + "?sort=USED_BYTES").get("data"), "usedBytes"))
                .containsExactly("500", "150", "90", "10");
        assertThat(texts(call(USAGE + "?scopeType=TEAM").get("data"), "scopeType")).containsExactly("TEAM", "TEAM");
        JsonNode over = call(USAGE + "?overOnly=true");
        assertThat(texts(over.get("data"), "scopeType")).containsExactly("PERSONAL");
        assertThat(over.get("meta").get("total").asLong()).isEqualTo(1);
    }

    @Test
    @DisplayName("無料枠 0 のプランは使用率 0% で、ゼロ除算にならず、超過には数える")
    void 無料枠ゼロ() throws Exception {
        long zero = plan("零", "TEAM", 0, 0L, null, true, 1, false);
        subscription("TEAM", 1L, zero, 5);

        assertThat(call(USAGE).get("data").get(0).get("usagePercent").asDouble()).isZero();
        assertThat(call(USAGE + "?overOnly=true").get("data")).hasSize(1);
    }

    @Test
    @DisplayName("同率の行もページをまたいで重複・欠落しない。size は 100 に丸める")
    void ページ送り() throws Exception {
        long p = plan("小", "TEAM", 100, 100L, null, true, 1, false);
        for (long i = 1; i <= 105; i++) {
            subscription("TEAM", 500_000L + i, p, 50);
        }
        List<String> ids = new ArrayList<>();
        for (int page = 0; page < 3; page++) {
            JsonNode json = call(USAGE + "?size=40&page=" + page);
            ids.addAll(texts(json.get("data"), "scopeId"));
            assertThat(json.get("meta").get("total").asLong()).isEqualTo(105);
            assertThat(json.get("meta").get("totalPages").asInt()).isEqualTo(3);
        }
        assertThat(ids).hasSize(105).doesNotHaveDuplicates();
        assertThat(call(USAGE + "?size=1000").get("data")).hasSize(100);
        assertThat(call(USAGE).get("data")).as("既定 size=20").hasSize(20);
    }

    @ParameterizedTest
    @ValueSource(strings = {"?page=-1", "?size=0", "?scopeType=VILLAGE", "?sort=NAME", "?page=2147483647&size=100"})
    @DisplayName("不正な絞り込み・ページ指定は 400")
    void 使用状況の不正は400(String query) throws Exception {
        mvc.perform(get(USAGE + query).with(user("1").roles("SYSTEM_ADMIN"))).andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("使用状況が 0 件なら空配列で 200")
    void 使用状況0件() throws Exception {
        JsonNode json = call(USAGE);
        assertThat(json.get("data")).isEmpty();
        assertThat(json.get("meta").get("total").asLong()).isZero();
    }

    @Test
    @DisplayName("行数が増えても SQL の本数は変わらない（N+1 が無い）")
    void SQL本数は行数に依らない() throws Exception {
        long p = plan("小", "TEAM", 100, 100L, null, true, 1, false);
        subscription("TEAM", team("t-1"), p, 1);
        subscription("ORGANIZATION", organization("o-1"), p, 1);
        int one = sqlCount();
        for (int i = 2; i <= 6; i++) {
            subscription("TEAM", team("t-" + i), p, 1);
            subscription("ORGANIZATION", organization("o-" + i), p, 1);
        }
        assertThat(sqlCount()).isEqualTo(one);
    }

    // ---- ヘルパ ----

    private int sqlCount() throws Exception {
        entityManager.flush();
        entityManager.clear();
        try (SqlIntentCounter.CurrentThreadCapture capture = SqlIntentCounter.captureCurrentThread()) {
            assertThat(call(USAGE).get("data")).isNotEmpty();
            return capture.capturedSqls().size();
        }
    }

    private JsonNode call(String url) throws Exception {
        return mapper.readTree(mvc.perform(get(url).with(user("1").roles("SYSTEM_ADMIN")))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray());
    }

    /** 編集を始めたときの値を body が持たなければ、DB の今の値を補って送る（画面が開き直した直後と同じ）。 */
    private JsonNode update(long id, String body, int expected) throws Exception {
        entityManager.clear();
        ObjectNode node = (ObjectNode) mapper.readTree(body);
        if (!node.has("expectedName")) {
            List<Map<String, Object>> rows =
                    jdbc.queryForList("SELECT name, included_bytes FROM storage_plans WHERE id = ?", id);
            node.put("expectedName", rows.isEmpty() ? "x" : String.valueOf(rows.get(0).get("name")));
            node.put("expectedIncludedBytes",
                    rows.isEmpty() ? 1L : ((Number) rows.get(0).get("included_bytes")).longValue());
        }
        return send(id, node.toString(), expected);
    }

    private JsonNode send(long id, String body, int expected) throws Exception {
        byte[] res = mvc.perform(put(PLANS + "/" + id).with(user("1").roles("SYSTEM_ADMIN"))
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().is(expected)).andReturn().getResponse().getContentAsByteArray();
        entityManager.flush();
        return mapper.readTree(res);
    }

    private static String body(String name, long includedBytes) {
        return "{\"name\":\"" + name + "\",\"includedBytes\":" + includedBytes + "}";
    }

    private static List<String> texts(JsonNode array, String field) {
        List<String> out = new ArrayList<>();
        array.forEach(n -> out.add(n.get(field).asText()));
        return out;
    }

    private String column(long id, String name) {
        return jdbc.queryForObject("SELECT CAST(" + name + " AS CHAR) FROM storage_plans WHERE id = ?",
                String.class, id);
    }

    private long plan(String name, String level, long included, Number max, String perExtraGb,
                      boolean isDefault, int sortOrder, boolean deleted) {
        jdbc.update("INSERT INTO storage_plans (name, scope_level, included_bytes, max_bytes, price_monthly, "
                        + "price_per_extra_gb, is_default, sort_order, created_at, updated_at, deleted_at) "
                        + "VALUES (?, ?, ?, ?, 0, ?, ?, ?, NOW(), NOW(), " + (deleted ? "NOW()" : "NULL") + ")",
                name, level, included, max, perExtraGb, isDefault, sortOrder);
        return jdbc.queryForObject("SELECT MAX(id) FROM storage_plans", Long.class);
    }

    private void subscription(String type, long scopeId, long planId, long used) {
        jdbc.update("INSERT INTO storage_subscriptions (scope_type, scope_id, plan_id, used_bytes, file_count, "
                + "created_at, updated_at) VALUES (?, ?, ?, ?, 1, NOW(), NOW())", type, scopeId, planId, used);
    }

    private long team(String name) {
        return teamRepository.saveAndFlush(TeamEntity.builder()
                .name(name).slug("sp-" + UUID.randomUUID().toString().substring(0, 20))
                .visibility(TeamEntity.Visibility.PUBLIC).supporterEnabled(false).build()).getId();
    }

    private long organization(String name) {
        return organizationRepository.saveAndFlush(OrganizationEntity.builder()
                .name(name).slug("sp-" + UUID.randomUUID().toString().substring(0, 20))
                .orgType(OrganizationEntity.OrgType.OTHER).visibility(OrganizationEntity.Visibility.PRIVATE)
                .hierarchyVisibility(OrganizationEntity.HierarchyVisibility.NONE).supporterEnabled(false)
                .build()).getId();
    }
}
