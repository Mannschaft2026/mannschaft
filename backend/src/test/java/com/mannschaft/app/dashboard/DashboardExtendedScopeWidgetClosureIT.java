package com.mannschaft.app.dashboard;

import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.ExtendedScopeClosed;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 陣 A3-3（戦役 CMP-261201-2347）: 範囲外ウィジェットの非表示を実コンテキスト（DB・閉鎖キー・キャッシュ）で確かめる。
 *
 * <p>閉鎖中（{@link ExtendedScopeClosed}）はウィジェット一覧 {@code GET /api/v1/dashboard/widgets} と個人ダッシュボード一括取得に
 * 範囲外ウィジェットが出ず、閉鎖中の更新・リセットでも保存済みの設定行が残る。開いている（既定）と保存値のまま復活する。</p>
 *
 * <p>ウィジェット設定は本人の行だけを読む・書く（{@code user_id} が必須条件）ので、他人・他テナントの行に届く経路は無い。
 * 他人の保存行が応答に混ざらないことも併せて確かめる。</p>
 */
@DisplayName("陣 A3-3: 範囲外ウィジェットの非表示（実コンテキスト）")
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class DashboardExtendedScopeWidgetClosureIT extends AbstractMySqlIntegrationTest {

    private static final long USER_ID = 926_133_101L;
    private static final long OTHER_USER_ID = 926_133_102L;
    private static final long TEAM_ID = 926_133_901L;

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private JdbcTemplate jdbc;

    @BeforeEach
    @AfterEach
    void cleanUp() {
        jdbc.update("DELETE FROM dashboard_widget_settings WHERE user_id IN (?, ?)", USER_ID, OTHER_USER_ID);
    }

    private void saveSetting(long userId, String scopeType, long scopeId, WidgetKey key, boolean visible, int sortOrder) {
        jdbc.update("INSERT INTO dashboard_widget_settings (user_id, scope_type, scope_id, widget_key, is_visible, sort_order,"
                        + " created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, NOW(), NOW())",
                userId, scopeType, scopeId, key.name(), visible, sortOrder);
    }

    private Map<String, Object> savedRow(WidgetKey key) {
        return jdbc.queryForMap("SELECT is_visible, sort_order FROM dashboard_widget_settings"
                + " WHERE user_id = ? AND scope_type = 'PERSONAL' AND scope_id = 0 AND widget_key = ?", USER_ID, key.name());
    }

    @Test
    @ExtendedScopeClosed
    @DisplayName("閉鎖中: 個人・チームの一覧と個人ダッシュボードに範囲外ウィジェットが無く、更新・リセットでも保存行が残る")
    void 閉鎖中は範囲外を出さず保存行を残す() throws Exception {
        saveSetting(USER_ID, "PERSONAL", 0L, WidgetKey.MY_CORKBOARD, false, 3);
        saveSetting(USER_ID, "PERSONAL", 0L, WidgetKey.NOTICES, true, 0);

        mockMvc.perform(get("/api/v1/dashboard/widgets").param("scopeType", "personal")
                        .with(user(String.valueOf(USER_ID))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[*].widgetKey", hasItem(WidgetKey.NOTICES.name())))
                .andExpect(jsonPath("$.data[*].widgetKey", not(hasItem(WidgetKey.MY_CORKBOARD.name()))))
                .andExpect(jsonPath("$.data[*].widgetKey", not(hasItem(WidgetKey.RECRUITMENT_FEED.name()))))
                .andExpect(jsonPath("$.data[*].widgetKey", not(hasItem(WidgetKey.PERSONAL_DINOSAUR_RANCH.name()))));

        mockMvc.perform(get("/api/v1/dashboard/widgets").param("scopeType", "team")
                        .param("scopeId", String.valueOf(TEAM_ID)).with(user(String.valueOf(USER_ID))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[*].widgetKey", hasItem(WidgetKey.TEAM_NOTICES.name())))
                .andExpect(jsonPath("$.data[*].widgetKey", not(hasItem(WidgetKey.TEAM_TOURNAMENT_RECORD.name()))))
                .andExpect(jsonPath("$.data[*].widgetKey", not(hasItem(WidgetKey.TEAM_MATCH_SUMMARY.name()))));

        mockMvc.perform(get("/api/v1/dashboard").param("priority", "CRITICAL").with(user(String.valueOf(USER_ID))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.widgetSettings[*].widgetKey",
                        not(hasItem(WidgetKey.MY_CORKBOARD.name()))));

        // 閉鎖中の更新: 範囲外キーを送っても保存行は変わらない（範囲内キーは保存される）
        mockMvc.perform(put("/api/v1/dashboard/widgets").with(user(String.valueOf(USER_ID)))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"scopeType\":\"PERSONAL\",\"widgets\":["
                                + "{\"widgetKey\":\"MY_CORKBOARD\",\"isVisible\":true,\"sortOrder\":9},"
                                + "{\"widgetKey\":\"NOTICES\",\"isVisible\":false,\"sortOrder\":1}]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[*].widgetKey", not(hasItem(WidgetKey.MY_CORKBOARD.name()))));
        assertThat(savedRow(WidgetKey.MY_CORKBOARD)).containsEntry("sort_order", 3);
        assertThat(((Boolean) savedRow(WidgetKey.MY_CORKBOARD).get("is_visible"))).isFalse();
        assertThat(((Boolean) savedRow(WidgetKey.NOTICES).get("is_visible"))).isFalse();

        // 閉鎖中のリセット: 範囲内の行だけ消え、範囲外の保存行は残る
        mockMvc.perform(delete("/api/v1/dashboard/widgets").param("scopeType", "personal")
                        .with(user(String.valueOf(USER_ID))))
                .andExpect(status().is2xxSuccessful());
        Integer notices = jdbc.queryForObject("SELECT COUNT(*) FROM dashboard_widget_settings WHERE user_id = ?"
                + " AND widget_key = 'NOTICES'", Integer.class, USER_ID);
        assertThat(notices).isZero();
        assertThat(savedRow(WidgetKey.MY_CORKBOARD)).containsEntry("sort_order", 3);
    }

    @Test
    @DisplayName("開（既定）: 保存済みの範囲外ウィジェットが保存値（非表示）のまま一覧に戻る。他人の保存行は混ざらない")
    void 開けると保存値のまま復活する() throws Exception {
        saveSetting(USER_ID, "PERSONAL", 0L, WidgetKey.MY_CORKBOARD, false, 3);
        saveSetting(OTHER_USER_ID, "PERSONAL", 0L, WidgetKey.RECRUITMENT_FEED, false, 1);

        mockMvc.perform(get("/api/v1/dashboard/widgets").param("scopeType", "personal")
                        .with(user(String.valueOf(USER_ID))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[?(@.widgetKey == 'MY_CORKBOARD')].visible", hasItem(false)))
                .andExpect(jsonPath("$.data[?(@.widgetKey == 'MY_CORKBOARD')].sortOrder", hasItem(3)))
                // 他人が非表示にした RECRUITMENT_FEED は本人には既定値（表示）で返る
                .andExpect(jsonPath("$.data[?(@.widgetKey == 'RECRUITMENT_FEED')].visible", hasItem(true)));
    }
}
