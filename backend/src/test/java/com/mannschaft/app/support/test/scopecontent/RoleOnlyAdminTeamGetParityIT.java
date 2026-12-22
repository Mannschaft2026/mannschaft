package com.mannschaft.app.support.test.scopecontent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.scopecontent.ScopeContentFixture.Actor;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * CMP-261124-0159 PR-ALIC-BE: 経路台帳の TEAM の GET 全件を「在籍を失ってロールだけ残った元管理者」と部外者で
 * 非公開チームに投げ、応答が食い違う経路を赤にする再発防止の番人（F00 §20.2 規則 9・§20.6）。
 *
 * <p>アリシゼーションの裏取りで、経路台帳（{@code scope_content_gate/routes.tsv}）で「対象外」や「門」に分類された経路の中に、
 * {@code user_roles} だけで管理者を判定して元管理者に非公開チームの中身を返すものが見つかった（参加申請一覧ほか 7 本）。
 * 分類の誤りは台帳だけを見ても気づけないため、台帳の分類に依らず全経路を実際に呼んで比べる。</p>
 *
 * <ul>
 *   <li>対象: 台帳の HTTP の GET 行すべて（TEAM スコープの経路・公開経路。「対象外」「Resolver」「門」を問わない）。</li>
 *   <li>比べるもの: status と {@code error.code}。両者が 2xx のときは応答本文も比べる（時刻の項目を除いた JSON の一致。
 *       同じ status の 200 で中身だけ返す漏えいを見逃さないため）。</li>
 *   <li>正当な例外（本人の資産だけを返す経路など）は {@code scope_content_gate/role_only_admin_parity_allowlist.tsv} に
 *       補助 ID と理由を載せる。載せた経路が食い違わなくなったら赤（許可リストは縮める一方）。</li>
 *   <li>偽 green の防止: 在籍のある ADMIN で 2xx になる経路が一定数あること（パスの組み立てが壊れて全経路が 400/404 で
 *       一致する状態を緑にしない）。</li>
 * </ul>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261124-0159 PR-ALIC-BE: 元管理者（ロールだけ）と部外者の応答一致の番人（TEAM の GET 全件）")
class RoleOnlyAdminTeamGetParityIT extends AbstractMySqlIntegrationTest {

    static final Path ROUTES = Paths.get("src", "test", "resources", "scope_content_gate", "routes.tsv");
    static final Path ALLOWLIST = Paths.get("src", "test", "resources", "scope_content_gate",
            "role_only_admin_parity_allowlist.tsv");
    /** 在籍のある ADMIN で 2xx になる経路の下限（パスの組み立てが壊れた偽 green の防止）。 */
    static final int MIN_ADMIN_SUCCESS = 150;
    /** 台帳の GET 行の下限（読み込みが壊れて 0 件で緑になる偽 green の防止）。 */
    static final int MIN_ROUTES = 400;
    /** 応答本文の比較で除く時刻の項目（呼び出しの時刻で値が変わるもの）。 */
    static final Pattern TIME_FIELD = Pattern.compile("(?i).*(at|time|timestamp|date|now)$");
    /** 子リソースの不在の ID（数値）。 */
    static final String ABSENT_NUMBER = "999999999";
    /** 子リソースの不在の ID（UUID）。 */
    static final String ABSENT_UUID = "00000000-0000-7000-8000-000000000000";
    static final Pattern PLACEHOLDER = Pattern.compile("\\{([^}]+)}");

    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private PlatformTransactionManager transactionManager;
    @PersistenceContext private EntityManager em;

    private ScopeContentFixture fixture;
    private Long roleOnlyAdmin;

    @BeforeEach
    void setUp() {
        fixture = new TransactionTemplate(transactionManager).execute(t -> {
            ScopeContentFixture created = ScopeContentFixture.create(em);
            // フィクスチャの利用者 ID は 20 刻みの区画の先頭 10 個。+10 は未使用
            Long id = created.user(Actor.ADMIN) + 10;
            MembershipTestHelper.insertActiveUser(em, id);
            MembershipTestHelper.insertUserRole(em, id, "ADMIN", created.teamId, null);
            em.flush();
            return created;
        });
        roleOnlyAdmin = fixture.user(Actor.ADMIN) + 10;
    }

    @AfterEach
    void tearDown() {
        new TransactionTemplate(transactionManager).executeWithoutResult(t -> {
            em.createNativeQuery("DELETE FROM user_roles WHERE user_id = :id").setParameter("id", roleOnlyAdmin)
                    .executeUpdate();
            em.createNativeQuery("DELETE FROM users WHERE id = :id").setParameter("id", roleOnlyAdmin).executeUpdate();
            fixture.delete(em);
        });
    }

    @Test
    @DisplayName("V-ALIC-BE-1: 非公開チームで、元管理者の応答が部外者と食い違う GET 経路が許可リストの外に無い")
    void 元管理者と部外者の応答が一致する() throws Exception {
        List<String[]> routes = readGetRoutes();
        assertThat(routes.size()).as("台帳の GET 行（偽 green 防止）").isGreaterThanOrEqualTo(MIN_ROUTES);
        Map<String, String> allowlist = readAllowlist();

        List<String> mismatches = new ArrayList<>();
        List<String> staleAllowlist = new ArrayList<>();
        List<String> snapshot = new ArrayList<>();
        int adminSuccess = 0;
        for (String[] route : routes) {
            String id = route[0];
            String template = route[2].substring("GET ".length());
            String path = resolvePath(template, ABSENT_NUMBER);
            Reply admin = call(path, fixture.user(Actor.ADMIN));
            if (admin.status() == 400 && !path.equals(resolvePath(template, ABSENT_UUID))) {
                // 子リソースの ID が UUID の経路は数値では型変換の 400 になり認可まで届かないため、不在の UUID で呼び直す
                path = resolvePath(template, ABSENT_UUID);
                admin = call(path, fixture.user(Actor.ADMIN));
            }
            Reply stale = call(path, roleOnlyAdmin);
            Reply outsider = call(path, fixture.user(Actor.OUTSIDER));
            if (admin.status() >= 200 && admin.status() < 300) {
                adminSuccess++;
            }
            boolean same = sameReply(stale, outsider);
            snapshot.add(String.join("\t", id, path, String.valueOf(admin.status()), String.valueOf(stale.status()),
                    String.valueOf(stale.code()), String.valueOf(outsider.status()), String.valueOf(outsider.code()),
                    same ? "一致" : "不一致"));
            if (allowlist.containsKey(id)) {
                if (same) {
                    staleAllowlist.add(id + "（一致するようになった。許可リストから外す）");
                }
                continue;
            }
            if (!same) {
                mismatches.add(id + " " + path + " 元管理者=" + stale.summary() + " 部外者=" + outsider.summary());
            }
        }
        writeSnapshot(snapshot);
        for (String id : allowlist.keySet()) {
            if (routes.stream().noneMatch(r -> r[0].equals(id))) {
                staleAllowlist.add(id + "（台帳に無い）");
            }
        }

        assertThat(adminSuccess).as("在籍のある ADMIN で 2xx になる経路の数（パスの組み立ての偽 green 防止）")
                .isGreaterThanOrEqualTo(MIN_ADMIN_SUCCESS);
        assertThat(mismatches).as("元管理者（在籍なし・user_roles の ADMIN だけ）が部外者と異なる応答を受ける経路"
                + "（非公開チームの中身を返していないか確かめ、門・Resolver に載せる。正当な例外は理由付きで許可リストへ）")
                .isEmpty();
        assertThat(staleAllowlist).as("許可リストの不要な行（縮める一方）").isEmpty();
    }

    /** 台帳の HTTP の GET 行（補助 ID・種別・対象・ハンドラ・分類…）。 */
    static List<String[]> readGetRoutes() throws IOException {
        List<String[]> rows = new ArrayList<>();
        for (String line : Files.readAllLines(ROUTES, StandardCharsets.UTF_8)) {
            if (line.isBlank() || line.startsWith("#") || line.startsWith("補助ID")) {
                continue;
            }
            String[] cols = line.split("\t", -1);
            if (cols.length >= 5 && "HTTP".equals(cols[1]) && cols[2].startsWith("GET ")) {
                rows.add(cols);
            }
        }
        return rows;
    }

    static Map<String, String> readAllowlist() throws IOException {
        Map<String, String> map = new LinkedHashMap<>();
        if (!Files.exists(ALLOWLIST)) {
            return map;
        }
        for (String line : Files.readAllLines(ALLOWLIST, StandardCharsets.UTF_8)) {
            if (line.isBlank() || line.startsWith("#")) {
                continue;
            }
            String[] cols = line.split("\t", -1);
            assertThat(cols.length >= 2 && !cols[1].isBlank()).as("許可リストの行は「補助ID<TAB>理由」: %s", line).isTrue();
            map.put(cols[0].trim(), cols[1].trim());
        }
        return map;
    }

    /** パス変数をフィクスチャの値へ置き換える。チームの識別子は非公開チーム、利用者はチームの在籍メンバー、その他の ID は不在の値。 */
    private String resolvePath(String template, String absentId) {
        Matcher m = PLACEHOLDER.matcher(template);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            String name = m.group(1);
            String value = switch (name) {
                case "teamId", "id", "scopeId", "teamPublicId" -> String.valueOf(fixture.teamId);
                case "slug", "teamSlug" -> fixture.teamSlug;
                case "scopeType", "scope" -> "teams";
                case "orgId" -> String.valueOf(fixture.parentOrgId);
                case "userId", "memberId" -> String.valueOf(fixture.user(Actor.MEMBER));
                default -> absentId;
            };
            m.appendReplacement(sb, Matcher.quoteReplacement(value));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private Reply call(String path, Long userId) throws Exception {
        MvcResult result = mvc.perform(get(path).with(user(String.valueOf(userId)))).andReturn();
        String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        String code = null;
        JsonNode json = null;
        if (!body.isBlank() && (body.trim().startsWith("{") || body.trim().startsWith("["))) {
            try {
                json = objectMapper.readTree(body);
                JsonNode error = json.path("error");
                code = error.path("code").isMissingNode() || error.path("code").isNull() ? null : error.path("code").asText();
            } catch (IOException e) {
                json = null;
            }
        }
        return new Reply(result.getResponse().getStatus(), code, json == null ? body : normalize(json).toString());
    }

    /** 時刻の項目を除いた JSON（呼び出しの時刻で変わる値を比べない）。 */
    private static JsonNode normalize(JsonNode node) {
        if (node instanceof ObjectNode object) {
            ObjectNode copy = object.deepCopy();
            Iterator<String> names = copy.fieldNames();
            List<String> drop = new ArrayList<>();
            while (names.hasNext()) {
                String name = names.next();
                if (TIME_FIELD.matcher(name).matches()) {
                    drop.add(name);
                }
            }
            copy.remove(drop);
            copy.fields().forEachRemaining(e -> e.setValue(normalize(e.getValue())));
            return copy;
        }
        if (node instanceof ArrayNode array) {
            ArrayNode copy = array.arrayNode();
            array.forEach(item -> copy.add(normalize(item)));
            return copy;
        }
        return node;
    }

    private static boolean sameReply(Reply a, Reply b) {
        if (a.status() != b.status() || !Objects.equals(a.code(), b.code())) {
            return false;
        }
        boolean success = a.status() >= 200 && a.status() < 300;
        return !success || Objects.equals(a.body(), b.body());
    }

    private void writeSnapshot(List<String> lines) {
        Path out = Paths.get("build", "scope-content-matrix", getClass().getSimpleName() + ".tsv");
        try {
            Files.createDirectories(out.getParent());
            Files.write(out, lines, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** 応答の要約（status・error.code・正規化した本文）。 */
    record Reply(int status, String code, String body) {
        String summary() {
            String head = body == null ? "" : body.substring(0, Math.min(body.length(), 160));
            return status + "/" + code + (status >= 200 && status < 300 ? " " + head : "");
        }
    }
}
