package com.mannschaft.app.incident;

import java.util.List;
import java.util.Set;

/** インシデントのステータス遷移表（F07.6 §5）。試練用の骨格。 */
public final class IncidentTransitionPolicy {

    private IncidentTransitionPolicy() {
    }

    public static boolean isDefined(IncidentStatus from, IncidentStatus to) {
        throw new UnsupportedOperationException("未実装");
    }

    public static boolean isPermitted(IncidentStatus from, IncidentStatus to, Set<IncidentActorRole> roles) {
        throw new UnsupportedOperationException("未実装");
    }

    public static List<IncidentStatus> allowedTransitions(IncidentStatus from, Set<IncidentActorRole> roles) {
        throw new UnsupportedOperationException("未実装");
    }
}
