package com.mannschaft.app.common.authzpatrol;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;

/** 巡回が作った利用者・チーム・組織の ID（記録済みの集合）。後始末と状態比較の「巡回の持ち物」の定義。 */
record PatrolScope(List<Long> users, List<Long> teams, List<Long> orgs) {

    String usersCsv() {
        return csv(users);
    }

    String teamsCsv() {
        return csv(teams);
    }

    String orgsCsv() {
        return csv(orgs);
    }

    /** {@code {users}}・{@code {teams}}・{@code {orgs}} を ID の列挙（空なら NULL）へ置換する。 */
    String expand(String template) {
        return template.replace("{users}", usersCsv()).replace("{teams}", teamsCsv()).replace("{orgs}", orgsCsv());
    }

    /** そのテーブルの列から「巡回の持ち物」を選ぶ条件（該当する列が無ければ null）。 */
    String ownerWhere(Set<String> columns) {
        List<String> conds = new ArrayList<>();
        if (columns.contains("user_id")) {
            conds.add("user_id IN (" + usersCsv() + ")");
        }
        if (columns.contains("team_id")) {
            conds.add("team_id IN (" + teamsCsv() + ")");
        }
        if (columns.contains("organization_id")) {
            conds.add("organization_id IN (" + orgsCsv() + ")");
        }
        if (columns.contains("scope_type") && columns.contains("scope_id")) {
            conds.add("(scope_type = 'TEAM' AND scope_id IN (" + teamsCsv() + "))");
            conds.add("(scope_type = 'ORGANIZATION' AND scope_id IN (" + orgsCsv() + "))");
        }
        return conds.isEmpty() ? null : String.join(" OR ", conds);
    }

    private static String csv(Collection<Long> ids) {
        if (ids.isEmpty()) {
            return "NULL";
        }
        return String.join(",", ids.stream().map(String::valueOf).toList());
    }
}
