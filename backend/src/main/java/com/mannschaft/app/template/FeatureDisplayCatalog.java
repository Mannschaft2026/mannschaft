package com.mannschaft.app.template;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

/** F01.3.1の安定機能キー。モジュール有効化や業務APIの認可とは独立している。 */
public final class FeatureDisplayCatalog {
    private static final List<String> COMMON = List.of("announcements", "chat", "bulletin", "timeline", "blog",
            "schedule", "annual-plan", "market", "member-profiles", "circulation", "safety", "todos", "workflows",
            "forms", "projects", "incidents", "equipment", "parking", "files", "guide", "billing", "surveys",
            "tournaments", "info", "members", "activities", "gallery");
    private static final List<String> TEAM = Stream.concat(COMMON.stream(), Stream.of("shifts", "duties", "matches",
            "match-analytics", "skills", "repair-plan", "analytics", "league-transfers", "reservations", "nav", "member-info",
            "timetable", "kb")).toList();
    private static final List<String> ORGANIZATION = Stream.concat(COMMON.stream(), Stream.of("events", "timetable",
            "voting", "committees", "facilities", "residents", "kb", "queue", "timeline-digest", "translations",
            "payments", "member-teams", "children")).toList();

    /**
     * 先行リリースの範囲外の機能キー（陣 A4-7 T4）。{@link #route} の実ルートが
     * {@code docs/features/early_release/scope-out-routes.txt} にあるものと完全一致させる
     * （{@code FeatureDisplayExtendedScopeTest} が照合する）。閉鎖中は応答から除き、更新は拒否する。
     * ルートの分類を変えたら本表も直す。
     */
    private static final Set<String> EXTENDED_TEAM = Set.of("market", "workflows", "forms", "incidents", "equipment",
            "parking", "files", "billing", "tournaments", "shifts", "duties", "matches", "match-analytics", "skills",
            "repair-plan", "analytics", "league-transfers", "reservations", "timetable", "kb");
    private static final Set<String> EXTENDED_ORGANIZATION = Set.of("market", "workflows", "forms", "incidents",
            "equipment", "parking", "files", "billing", "tournaments", "events", "timetable", "committees", "facilities",
            "residents", "kb", "queue", "translations", "payments");

    /** 専用の画面ルートを持たないキーと理由。分類の照合対象が無いので範囲内として扱う。 */
    private static final Map<String, String> ROUTELESS_ORGANIZATION = Map.of(
            "announcements", "組織には告知の専用画面が無い（告知の画面はチームの /teams/*/announcements だけで、範囲内）");

    private FeatureDisplayCatalog() { }

    /** 範囲外の機能キーか。 */
    public static boolean isExtendedScope(FeatureDisplayScope scope, String key) {
        return (scope == FeatureDisplayScope.TEAM ? EXTENDED_TEAM : EXTENDED_ORGANIZATION).contains(key);
    }

    /** 機能キーの実ルート（scope-in／scope-out-routes の表記）。専用ルートの無いキーは空。 */
    public static Optional<String> route(FeatureDisplayScope scope, String key) {
        if (routelessReasons(scope).containsKey(key)) {
            return Optional.empty();
        }
        String prefix = scope == FeatureDisplayScope.TEAM ? "/teams/*/" : "/organizations/*/";
        // FE の featureForSidebar と同じ対応（billing だけ画面パスが settings/billing）。
        return Optional.of(prefix + ("billing".equals(key) ? "settings/billing" : key));
    }

    /** 専用ルートの無いキーと、その理由。 */
    public static Map<String, String> routelessReasons(FeatureDisplayScope scope) {
        return scope == FeatureDisplayScope.TEAM ? Map.of() : ROUTELESS_ORGANIZATION;
    }

    public static List<String> keys(FeatureDisplayScope scope) {
        return scope == FeatureDisplayScope.TEAM ? TEAM : ORGANIZATION;
    }
}
