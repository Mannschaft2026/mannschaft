package com.mannschaft.app.service;

import com.jayway.jsonpath.JsonPath;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.TeamScopeFixture;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * CMP-261226-1955: サービス履歴の共有設定（本人に記録を見せるか）の契約（実 Security・実 MySQL）。
 *
 * <p>設定行の無いチームの読み取りは、readOnly の取引の中で行を作ろうとすると実 MySQL で失敗する。
 * テスト側の取引に包むとサービスの readOnly が外側に合流して見えなくなるため、このクラスは取引を持たない。
 * 舞台はコミットし、{@link #cleanUp()} で自分が作った行だけを消す。</p>
 */
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("F07.1 サービス履歴の共有設定（実トランザクション）")
class ServiceRecordShareSettingsContractIT extends AbstractMySqlIntegrationTest {

    private static final String RECORDS = "/api/v1/teams/{teamId}/service-records";
    private static final String SETTINGS = RECORDS + "/settings";
    private static final String ENABLE = "{\"isDashboardEnabled\":true}";
    private static final String DISABLE = "{\"isDashboardEnabled\":false}";

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactionManager;
    @PersistenceContext private EntityManager em;

    private TeamScopeFixture fx;
    /** チーム A の DEPUTY_ADMIN（MEMBER 種別で在籍）。 */
    private Long deputy;
    /** どのチームにも居ない利用者。 */
    private Long outsider;

    @BeforeEach
    void setUp() {
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            fx = new TeamScopeFixture(em, null);
            deputy = fx.insertUser("副管", "六郎");
            fx.join(deputy, fx.teamA, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, deputy, "DEPUTY_ADMIN", fx.teamA, null);
            outsider = fx.insertUser("部外", "七郎");
        });
    }

    @AfterEach
    void cleanUp() {
        if (fx == null) {
            return;
        }
        for (Long teamId : List.of(fx.teamA, fx.teamB)) {
            jdbc.update("DELETE FROM service_records WHERE team_id = ?", teamId);
            jdbc.update("DELETE FROM service_record_settings WHERE team_id = ?", teamId);
        }
        Stream.of(fx.admin, fx.member, fx.otherMember, fx.supporter, fx.teamBAdmin, fx.systemAdmin,
                fx.systemAdminMember, deputy, outsider).forEach(userId -> {
                    jdbc.update("DELETE FROM memberships WHERE user_id = ?", userId);
                    jdbc.update("DELETE FROM user_roles WHERE user_id = ?", userId);
                    jdbc.update("DELETE FROM users WHERE id = ?", userId);
                });
        jdbc.update("DELETE FROM teams WHERE id IN (?, ?)", fx.teamA, fx.teamB);
    }

    // ── AC-1 設定行が無いチームの読み取り ─────────────────────────────────

    @Test
    @DisplayName("AC-1: 設定行が無いチームの GET は 200 で、両方とも無効を返し、行を保存しない")
    void ac1_get_withoutRow_returnsDefaultsAndDoesNotInsert() throws Exception {
        for (Long actor : List.of(fx.admin, fx.member)) {
            assertSettings(call(actor, get(SETTINGS, fx.teamA), 200), false, false);
            assertThat(savedRows()).as("読み取りで行を作らない").isEmpty();
        }
    }

    // ── AC-2 切り替え ────────────────────────────────────────────────────

    @Test
    @DisplayName("AC-2: 行が無いチームへ isDashboardEnabled だけを PUT すると、行が 1 つ作られて有効になり、また無効に戻せる")
    void ac2_put_withoutRow_createsAndToggles() throws Exception {
        assertSettings(call(fx.admin, putSettings(ENABLE), 200), true, false);
        assertSaved(true, false);
        assertSettings(call(fx.admin, get(SETTINGS, fx.teamA), 200), true, false);

        assertSettings(call(fx.admin, putSettings(DISABLE), 200), false, false);
        assertSaved(false, false);
        assertSettings(call(fx.admin, get(SETTINGS, fx.teamA), 200), false, false);
    }

    @Test
    @DisplayName("AC-2: isDashboardEnabled だけの PUT は、保存済みの isReactionEnabled を変えない")
    void ac2_put_keepsReactionSetting() throws Exception {
        insertSettings(false, true);
        assertSettings(call(fx.admin, putSettings(ENABLE), 200), true, true);
        assertSaved(true, true);
        assertSettings(call(fx.admin, putSettings(DISABLE), 200), false, true);
        assertSaved(false, true);
    }

    // ── AC-3 権限 ───────────────────────────────────────────────────────

    @Test
    @DisplayName("AC-3: ADMIN と DEPUTY_ADMIN は切り替えられる")
    void ac3_put_allowedForAdminAndDeputy() throws Exception {
        for (Long actor : List.of(fx.admin, deputy)) {
            assertSettings(call(actor, putSettings(ENABLE), 200), true, false);
            assertSaved(true, false);
            assertSettings(call(actor, putSettings(DISABLE), 200), false, false);
            assertSaved(false, false);
        }
    }

    @Test
    @DisplayName("AC-3: MEMBER・SUPPORTER・部外者・他チームの ADMIN・SYSTEM_ADMIN は 403 COMMON_002 で、値も行も変わらない")
    void ac3_put_forbiddenForOthers() throws Exception {
        List<Long> actors = List.of(fx.member, fx.supporter, outsider, fx.teamBAdmin, fx.systemAdmin,
                fx.systemAdminMember);
        for (Long actor : actors) {
            assertForbidden(call(actor, putSettings(ENABLE), 403));
            assertThat(savedRows()).as("拒否した PUT は行を作らない").isEmpty();
        }
        insertSettings(true, true);
        for (Long actor : actors) {
            assertForbidden(call(actor, putSettings(DISABLE), 403));
            assertSaved(true, true);
        }
    }

    @Test
    @DisplayName("AC-3: 設定の GET は在籍する人が読め、部外者・他チームの ADMIN・無所属の SYSTEM_ADMIN は 403 COMMON_002")
    void ac3_get_readableByEnrolledOnly() throws Exception {
        insertSettings(true, false);
        for (Long actor : List.of(fx.admin, deputy, fx.member, fx.supporter, fx.systemAdminMember)) {
            assertSettings(call(actor, get(SETTINGS, fx.teamA), 200), true, false);
        }
        for (Long actor : List.of(outsider, fx.teamBAdmin, fx.systemAdmin)) {
            assertForbidden(call(actor, get(SETTINGS, fx.teamA), 403));
        }
    }

    // ── AC-4 本人の一覧への反映 ───────────────────────────────────────────

    @Test
    @DisplayName("AC-4: PUT で有効にすると本人の一覧に過去の確定済みの記録だけが出て、無効に戻すと 0 件になる")
    void ac4_put_controlsMemberList() throws Exception {
        Long past = insertRecord(fx.member, "CONFIRMED", "過去の確定");
        insertRecord(fx.member, "DRAFT", "本人の下書き");
        insertRecord(fx.otherMember, "CONFIRMED", "他人の確定");
        assertList(fx.member);

        call(fx.admin, putSettings(ENABLE), 200);
        assertList(fx.member, past);

        call(fx.admin, putSettings(DISABLE), 200);
        assertList(fx.member);
    }

    // ── 補助 ────────────────────────────────────────────────────────────

    private MockHttpServletRequestBuilder putSettings(String body) {
        return put(SETTINGS, fx.teamA).contentType(MediaType.APPLICATION_JSON).content(body);
    }

    private MvcResult call(Long actor, MockHttpServletRequestBuilder request, int expectedStatus) throws Exception {
        MvcResult result = mockMvc.perform(request.with(user(actor.toString()))).andReturn();
        assertThat(result.getResponse().getStatus())
                .as("actor=%s 応答=%s 例外=%s", actor, text(result), result.getResolvedException())
                .isEqualTo(expectedStatus);
        return result;
    }

    private void assertSettings(MvcResult result, boolean dashboard, boolean reaction) throws Exception {
        Map<String, Object> data = JsonPath.read(text(result), "$.data");
        assertThat(((Number) data.get("teamId")).longValue()).isEqualTo(fx.teamA);
        assertThat(data).containsEntry("isDashboardEnabled", dashboard).containsEntry("isReactionEnabled", reaction);
    }

    private static void assertForbidden(MvcResult result) throws Exception {
        assertThat((String) JsonPath.read(text(result), "$.error.code")).isEqualTo("COMMON_002");
    }

    private void assertList(Long actor, Long... expectedIds) throws Exception {
        String text = text(call(actor, get(RECORDS, fx.teamA), 200));
        List<Number> ids = JsonPath.read(text, "$.data[*].id");
        assertThat(ids.stream().map(Number::longValue)).containsExactlyInAnyOrder(expectedIds);
        assertThat(((Number) JsonPath.read(text, "$.meta.total")).intValue()).isEqualTo(expectedIds.length);
    }

    /** チーム A の保存済みの設定（[isDashboardEnabled, isReactionEnabled] の並び）。 */
    private List<List<Boolean>> savedRows() {
        return jdbc.query("SELECT is_dashboard_enabled, is_reaction_enabled FROM service_record_settings "
                + "WHERE team_id = ?", (rs, i) -> List.of(rs.getBoolean(1), rs.getBoolean(2)), fx.teamA);
    }

    private void assertSaved(boolean dashboard, boolean reaction) {
        assertThat(savedRows()).containsExactly(List.of(dashboard, reaction));
    }

    private void insertSettings(boolean dashboard, boolean reaction) {
        jdbc.update("INSERT INTO service_record_settings (team_id, is_dashboard_enabled, is_reaction_enabled, "
                + "created_at, updated_at) VALUES (?, ?, ?, NOW(), NOW())", fx.teamA, dashboard, reaction);
    }

    private Long insertRecord(Long memberUserId, String status, String title) {
        jdbc.update("INSERT INTO service_records (team_id, member_user_id, staff_user_id, service_date, title, "
                + "status, created_at, updated_at) VALUES (?, ?, ?, '2026-01-10', ?, ?, NOW(), NOW())",
                fx.teamA, memberUserId, fx.admin, title, status);
        return jdbc.queryForObject("SELECT id FROM service_records WHERE team_id = ? AND title = ?",
                Long.class, fx.teamA, title);
    }

    private static String text(MvcResult result) throws Exception {
        return result.getResponse().getContentAsString(StandardCharsets.UTF_8);
    }
}
