package com.mannschaft.app.shiftbudget.closeperiod;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * CMP-260909-2152 Codex 検分 r13 の実 DB 試験。
 *
 * <ul>
 *   <li>P1: 未計上勤務の取得は、チームが割当の組織に現在 ACTIVE で加盟していることを必須にする。離脱・除名の後は、過去（締め済み）の
 *       チーム割当を通じてチームの現在の勤務枠・担当ユーザー ID を読めない。割当と締めの履歴は残る。</li>
 * </ul>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-260909-2152 r13 未計上勤務は現在 ACTIVE 加盟のチームに限る（実DB）")
class ClosePeriodR13IT extends ClosePeriodTestBase {

    @Test
    @DisplayName("r13 P1 チームが組織を離脱した後は、締め済みのチーム割当の未計上勤務にチームの勤務枠・担当者が出ない（割当・締め履歴は残る）")
    void 離脱後のチームの勤務は未計上勤務に出ない() throws Exception {
        Long allocationId = allocation(d("2026-04-01"), d("2026-04-30"));
        Long worker2 = worker(teamId, orgId);
        long[] s1 = worked(d("2026-04-10"), workerId);
        close("2026-04").andExpect(status().isOk());
        // 締めの後に担当を足す（公開イベントなし）→ worker2 が未計上候補になる
        assign(s1[1], workerId, worker2);
        JsonNode before = data(uncounted(adminId, allocationId, "2026-04")).path("items");
        assertThat(before).extracting(i -> i.path("user_id").asLong()).containsExactly(worker2);

        jdbc.update("DELETE FROM team_org_memberships WHERE team_id = ? AND organization_id = ?", teamId, orgId);

        JsonNode after = data(uncounted(adminId, allocationId, "2026-04").andExpect(status().isOk())).path("items");
        assertThat(after).as("離脱したチームの勤務枠・担当者を返さない").isEmpty();
        assertThat(closedEvents(allocationId)).as("締めの履歴は残る").hasSize(1);
    }
}
