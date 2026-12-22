package com.mannschaft.app.support.test.scopecontent;

import com.mannschaft.app.organization.dto.OrgTeamSummaryResponse;
import com.mannschaft.app.organization.teamgroup.dto.OrgTeamGroupListResponse;
import com.mannschaft.app.organization.teamgroup.dto.OrgTeamGroupResponse;
import com.mannschaft.app.schedule.dto.AttendanceTeamBreakdownResponse;
import com.mannschaft.app.schedule.service.ScheduleAttendanceService;
import org.mockito.Mockito;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.lang.reflect.RecordComponent;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261124-0159 PR-W10（AC-0159-109）: 親組織 ADMIN が配下チームを集計表示する経路のうち、非公開チームの分を含めてよい
 * 「件数・構成のみ」の経路の応答スキーマを固定する（題名・本文・人名を応答に足すと赤）。
 *
 * <p>棚卸しの結果（F00 §20.5.2「組織の配下チーム集計」）。中身（題名・本文・人名）を返す配下チーム横断の経路は無く、
 * 配下チームの中身はそれぞれのチームの経路（共通の門・Resolver）でしか読めない。ここに載る経路は件数・チーム名・人数等の構成情報だけを返すため、
 * 殿裁定（件数のみは許可）どおり非公開チームの分も含める。項目を足すときは、それが中身でないことを確かめてから本テストを更新する。</p>
 */
@DisplayName("CMP-261124-0159 PR-W10 組織の配下チーム集計（件数のみ）の応答スキーマ（AC-0159-109）")
class OrgChildTeamAggregateSchemaTest {

    @Test
    @DisplayName("V-0159-109-1: 組織予定の出欠チーム別内訳（集計・CSV）は件数とチーム名だけを返す（人名・回答本文を含まない）")
    void 出欠チーム別内訳は件数のみ() {
        assertThat(fieldsOf(AttendanceTeamBreakdownResponse.class)).containsExactlyInAnyOrder("scheduleId", "total", "byTeam");
        assertThat(componentsOf(AttendanceTeamBreakdownResponse.TeamBreakdownItem.class))
                .containsExactlyInAnyOrder("teamId", "teamName", "attending", "partial", "absent", "undecided");
        assertThat(componentsOf(AttendanceTeamBreakdownResponse.TeamBreakdownCounts.class))
                .containsExactlyInAnyOrder("attending", "partial", "absent", "undecided");
    }

    @Test
    @DisplayName("V-0159-109-1: 出欠チーム別内訳の CSV（実際の出力）はヘッダー 6 列（チーム名・件数 5 列）で、各行も同じ 6 列（人名・回答本文の列を持たない）")
    void 出欠チーム別内訳CSVは件数のみ() {
        ScheduleAttendanceService service = Mockito.mock(ScheduleAttendanceService.class, Mockito.CALLS_REAL_METHODS);
        AttendanceTeamBreakdownResponse breakdown = new AttendanceTeamBreakdownResponse(10L,
                new AttendanceTeamBreakdownResponse.TeamBreakdownCounts(3, 1, 1, 2),
                List.of(new AttendanceTeamBreakdownResponse.TeamBreakdownItem(1L, "非公開チーム", 2, 1, 0, 1),
                        new AttendanceTeamBreakdownResponse.TeamBreakdownItem(null, null, 1, 0, 1, 1)));
        Mockito.doReturn(breakdown).when(service).getAttendanceTeamBreakdown(10L);

        String csv = service.exportAttendanceTeamBreakdownCsv(10L).replace("\uFEFF", "");
        List<String> rows = csv.lines().toList();

        assertThat(rows.get(0)).isEqualTo("チーム名,出席,一部参加,欠席,未回答,合計");
        assertThat(rows).hasSize(4);
        assertThat(rows.get(1)).isEqualTo("非公開チーム,2,1,0,1,4");
        assertThat(rows.get(2)).isEqualTo("チーム未所属（組織直接メンバー）,1,0,1,1,3");
        assertThat(rows.get(3)).isEqualTo("合計,3,1,1,2,7");
        assertThat(rows).allSatisfy(row -> assertThat(row.split(",", -1)).hasSize(6));
    }

    @Test
    @DisplayName("V-0159-109-2: 組織のチームグループ一覧は所属チーム数・未分類数だけを返す（配下チームの中身を含まない）")
    void チームグループ一覧は件数のみ() {
        assertThat(componentsOf(OrgTeamGroupListResponse.class)).containsExactlyInAnyOrder("data", "meta");
        assertThat(componentsOf(OrgTeamGroupResponse.class))
                .containsExactlyInAnyOrder("id", "name", "description", "sortOrder", "teamCount");
        assertThat(componentsOf(OrgTeamGroupListResponse.Meta.class))
                .containsExactlyInAnyOrder("unassignedTeamCount", "limit");
    }

    @Test
    @DisplayName("V-0159-109-3: 組織の所属チーム一覧はチームの構成情報（名前・人数・公開範囲）だけを返す（配下チームの中身を含まない）")
    void 所属チーム一覧は構成情報のみ() {
        assertThat(fieldsOf(OrgTeamSummaryResponse.class)).containsExactlyInAnyOrder(
                "id", "slug", "numericId", "name", "iconUrl", "visibility", "memberCount", "teamGroup");
        assertThat(componentsOf(OrgTeamSummaryResponse.OrgTeamSummaryGroupRef.class))
                .containsExactlyInAnyOrder("id", "name", "sortOrder");
    }

    private static Set<String> componentsOf(Class<?> record) {
        assertThat(record.isRecord()).as("%s は record", record.getName()).isTrue();
        return Arrays.stream(record.getRecordComponents()).map(RecordComponent::getName)
                .collect(Collectors.toCollection(TreeSet::new));
    }

    private static Set<String> fieldsOf(Class<?> type) {
        return Arrays.stream(type.getDeclaredFields())
                .filter(f -> !Modifier.isStatic(f.getModifiers()) && !f.isSynthetic())
                .map(Field::getName)
                .collect(Collectors.toCollection(TreeSet::new));
    }
}
