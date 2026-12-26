package com.mannschaft.app.incident;

import java.util.Arrays;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * インシデントのステータス遷移表（F07.6 §5「ステータス遷移フロー」）。
 *
 * <p>「どの状態からどの状態へ、誰が変えられるか」はここだけで決める。更新 API の判定と、画面に返す
 * {@code allowedTransitions} の両方がこの表から導かれるため、画面の選択肢と実際の可否は食い違わない。</p>
 */
public final class IncidentTransitionPolicy {

    private static final Map<IncidentStatus, Map<IncidentStatus, Set<IncidentActorRole>>> TABLE = buildTable();

    private IncidentTransitionPolicy() {
    }

    private static Map<IncidentStatus, Map<IncidentStatus, Set<IncidentActorRole>>> buildTable() {
        Map<IncidentStatus, Map<IncidentStatus, Set<IncidentActorRole>>> table = new EnumMap<>(IncidentStatus.class);
        for (IncidentStatus from : IncidentStatus.values()) {
            table.put(from, new EnumMap<>(IncidentStatus.class));
            if (from != IncidentStatus.CLOSED) {
                table.get(from).put(IncidentStatus.CLOSED, Set.of(IncidentActorRole.ADMIN));
            }
        }
        Set<IncidentActorRole> adminOrAssignee = Set.of(IncidentActorRole.ADMIN, IncidentActorRole.ASSIGNEE);
        table.get(IncidentStatus.REPORTED).put(IncidentStatus.ACKNOWLEDGED, Set.of(IncidentActorRole.ADMIN));
        table.get(IncidentStatus.ACKNOWLEDGED).put(IncidentStatus.IN_PROGRESS, adminOrAssignee);
        table.get(IncidentStatus.REOPENED).put(IncidentStatus.IN_PROGRESS, adminOrAssignee);
        table.get(IncidentStatus.IN_PROGRESS).put(IncidentStatus.RESOLVED, adminOrAssignee);
        // 解決したかどうかを決めるのは報告者本人だけ。管理者も代行できない（管理者は CLOSED にできる）
        table.get(IncidentStatus.RESOLVED).put(IncidentStatus.CONFIRMED, Set.of(IncidentActorRole.REPORTER));
        table.get(IncidentStatus.RESOLVED).put(IncidentStatus.REOPENED, Set.of(IncidentActorRole.REPORTER));
        return table;
    }

    /** 遷移表にある遷移か（誰が実行できるかは問わない）。同じ状態への変更と CLOSED からの遷移は無い。 */
    public static boolean isDefined(IncidentStatus from, IncidentStatus to) {
        return TABLE.get(from).containsKey(to);
    }

    /** 指定した役割のいずれかで実行できる遷移か。 */
    public static boolean isPermitted(IncidentStatus from, IncidentStatus to, Set<IncidentActorRole> roles) {
        return TABLE.get(from).getOrDefault(to, Set.of()).stream().anyMatch(roles::contains);
    }

    /** 指定した役割で選べる遷移先を {@link IncidentStatus} の宣言順で返す。 */
    public static List<IncidentStatus> allowedTransitions(IncidentStatus from, Set<IncidentActorRole> roles) {
        return Arrays.stream(IncidentStatus.values()).filter(to -> isPermitted(from, to, roles)).toList();
    }
}
