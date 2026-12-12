package com.mannschaft.app.common.featuregate;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.social.announcement.AnnouncementCreationService;
import com.mannschaft.app.social.announcement.AnnouncementFeedService;
import com.mannschaft.app.social.announcement.AnnouncementScopeType;
import com.mannschaft.app.social.announcement.AnnouncementSourceType;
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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 陣 A3-1（戦役 CMP-261201-2347）: 告知・通知設定の委員会（committee）依存の切り離しを、実コンテキストで確かめる。
 *
 * <p>閉鎖中は、告知作成（委員会スコープ・委員会出典）・委員会スコープの告知フィード・通知設定の COMMITTEE スコープが
 * 403 {@code FEATURE_GATE_001} になる。委員会の実在・所属より先に閉鎖が効くことを、<b>存在しない委員会 ID</b> で叩いて確かめる
 * （閉鎖より先に委員会側の検査が走れば別のコードになる）。範囲内の通知設定（PERSONAL）は閉鎖中でも従来どおり通る。
 * 委員会が ON のときの従来動作（メンバー検証など）は {@code NotificationSelfScopeContractIT}・
 * {@code AnnouncementFeedServiceTest} が既定 ON で固めている。</p>
 *
 * <p>構成キーを増やさない（規約31）: override を置かず基底の共有コンテキストに乗り、閉鎖は {@link ExtendedScopeClosed} 札で表す。</p>
 */
@DisplayName("陣 A3-1: 告知・通知設定の committee 切り離し（閉鎖中の実コンテキスト）")
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@ExtendedScopeClosed
class CommitteeDecouplingClosureIT extends AbstractMySqlIntegrationTest {

    private static final String GATE_CODE = "FEATURE_GATE_001";
    private static final long USER_ID = 926_130_101L;
    private static final long NO_SUCH_COMMITTEE = 926_130_901L;

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private AnnouncementCreationService creationService;
    @Autowired
    private AnnouncementFeedService feedService;

    @BeforeEach
    @AfterEach
    void cleanUp() {
        jdbc.update("DELETE FROM notification_preferences WHERE user_id = ?", USER_ID);
    }

    private static void assertGate(Runnable call) {
        assertThatThrownBy(call::run).isInstanceOfSatisfying(BusinessException.class,
                e -> assertThat(e.getErrorCode().getCode()).isEqualTo(GATE_CODE));
    }

    @Test
    @DisplayName("告知作成: 委員会スコープ × 委員会決議／議事録の出典は 403 FEATURE_GATE_001")
    void 告知作成は委員会を拒否する() {
        for (AnnouncementSourceType type : new AnnouncementSourceType[] {
                AnnouncementSourceType.COMMITTEE_DECISION, AnnouncementSourceType.COMMITTEE_MINUTES}) {
            assertGate(() -> creationService.createAnnouncement(
                    AnnouncementScopeType.COMMITTEE, NO_SUCH_COMMITTEE, type, 1L, USER_ID));
        }
    }

    @Test
    @DisplayName("告知フィード: 委員会スコープは 403 FEATURE_GATE_001（フィードは返さない）")
    void 告知フィードは委員会スコープを拒否する() {
        assertGate(() -> feedService.getAnnouncementFeed(
                AnnouncementScopeType.COMMITTEE, NO_SUCH_COMMITTEE, USER_ID, "MEMBER", null, 10));
    }

    @Test
    @DisplayName("通知設定: COMMITTEE スコープの更新は 403 FEATURE_GATE_001 で、設定行を作らない")
    void 通知設定は委員会スコープを拒否する() throws Exception {
        mockMvc.perform(put("/api/v1/notification-preferences")
                        .with(user(String.valueOf(USER_ID)))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"scopeType\":\"COMMITTEE\",\"scopeId\":" + NO_SUCH_COMMITTEE
                                + ",\"isEnabled\":false}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value(GATE_CODE));

        Integer rows = jdbc.queryForObject(
                "SELECT COUNT(*) FROM notification_preferences WHERE user_id = ?", Integer.class, USER_ID);
        assertThat(rows).isZero();
    }

    @Test
    @DisplayName("通知設定: 範囲内の PERSONAL スコープは閉鎖中でも従来どおり 200")
    void 通知設定の個人スコープは巻き込まない() throws Exception {
        mockMvc.perform(put("/api/v1/notification-preferences")
                        .with(user(String.valueOf(USER_ID)))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"scopeType\":\"PERSONAL\",\"scopeId\":" + USER_ID + ",\"isEnabled\":false}"))
                .andExpect(status().isOk());
    }
}
