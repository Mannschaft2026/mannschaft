package com.mannschaft.app.incident;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import static com.mannschaft.app.incident.IncidentActorRole.ADMIN;
import static com.mannschaft.app.incident.IncidentActorRole.ASSIGNEE;
import static com.mannschaft.app.incident.IncidentActorRole.REPORTER;
import static com.mannschaft.app.incident.IncidentStatus.ACKNOWLEDGED;
import static com.mannschaft.app.incident.IncidentStatus.CLOSED;
import static com.mannschaft.app.incident.IncidentStatus.CONFIRMED;
import static com.mannschaft.app.incident.IncidentStatus.IN_PROGRESS;
import static com.mannschaft.app.incident.IncidentStatus.REOPENED;
import static com.mannschaft.app.incident.IncidentStatus.REPORTED;
import static com.mannschaft.app.incident.IncidentStatus.RESOLVED;
import static org.assertj.core.api.Assertions.assertThat;

/** F07.6 のステータス遷移表の単体テスト。全ての from × to × 役割の組を、仕様から書き起こした表と突き合わせる。 */
@DisplayName("インシデントのステータス遷移表")
class IncidentTransitionPolicyTest {

    /** 仕様（F07.6 §5）から書き起こした「from → to = 実行できる役割」。ここに無い組は遷移できない。 */
    private static final Map<List<IncidentStatus>, Set<IncidentActorRole>> SPEC = new HashMap<>();

    static {
        SPEC.put(List.of(REPORTED, ACKNOWLEDGED), Set.of(ADMIN));
        SPEC.put(List.of(ACKNOWLEDGED, IN_PROGRESS), Set.of(ADMIN, ASSIGNEE));
        SPEC.put(List.of(REOPENED, IN_PROGRESS), Set.of(ADMIN, ASSIGNEE));
        SPEC.put(List.of(IN_PROGRESS, RESOLVED), Set.of(ADMIN, ASSIGNEE));
        SPEC.put(List.of(RESOLVED, CONFIRMED), Set.of(REPORTER));
        SPEC.put(List.of(RESOLVED, REOPENED), Set.of(REPORTER));
        SPEC.put(List.of(REPORTED, CLOSED), Set.of(ADMIN));
        SPEC.put(List.of(ACKNOWLEDGED, CLOSED), Set.of(ADMIN));
        SPEC.put(List.of(IN_PROGRESS, CLOSED), Set.of(ADMIN));
        SPEC.put(List.of(RESOLVED, CLOSED), Set.of(ADMIN));
        SPEC.put(List.of(CONFIRMED, CLOSED), Set.of(ADMIN));
        SPEC.put(List.of(REOPENED, CLOSED), Set.of(ADMIN));
    }

    private static Stream<Set<IncidentActorRole>> allRoleSets() {
        return Stream.of(
                EnumSet.noneOf(IncidentActorRole.class), EnumSet.of(ADMIN), EnumSet.of(ASSIGNEE), EnumSet.of(REPORTER),
                EnumSet.of(ADMIN, ASSIGNEE), EnumSet.of(ADMIN, REPORTER), EnumSet.of(ASSIGNEE, REPORTER),
                EnumSet.allOf(IncidentActorRole.class));
    }

    @Test
    @DisplayName("全ての from × to × 役割の組で、可否が仕様の表と一致する")
    void 全組み合わせが仕様と一致する() {
        for (IncidentStatus from : IncidentStatus.values()) {
            for (IncidentStatus to : IncidentStatus.values()) {
                Set<IncidentActorRole> permittedRoles = SPEC.get(List.of(from, to));
                assertThat(IncidentTransitionPolicy.isDefined(from, to))
                        .as("%s -> %s が遷移表にあるか", from, to)
                        .isEqualTo(permittedRoles != null);
                allRoleSets().forEach(roles -> assertThat(IncidentTransitionPolicy.isPermitted(from, to, roles))
                        .as("%s -> %s を %s が実行できるか", from, to, roles)
                        .isEqualTo(permittedRoles != null && roles.stream().anyMatch(permittedRoles::contains)));
            }
        }
    }

    @Test
    @DisplayName("選べる遷移は、許可された遷移だけを enum の宣言順で返す")
    void 選べる遷移は宣言順で返る() {
        for (IncidentStatus from : IncidentStatus.values()) {
            allRoleSets().forEach(roles -> assertThat(IncidentTransitionPolicy.allowedTransitions(from, roles))
                    .as("%s から %s が選べる遷移", from, roles)
                    .containsExactlyElementsOf(Stream.of(IncidentStatus.values())
                            .filter(to -> SPEC.containsKey(List.of(from, to))
                                    && roles.stream().anyMatch(SPEC.get(List.of(from, to))::contains))
                            .toList()));
        }
        assertThat(IncidentTransitionPolicy.allowedTransitions(RESOLVED, EnumSet.of(ADMIN, REPORTER)))
                .containsExactly(CONFIRMED, REOPENED, CLOSED);
    }

    @Test
    @DisplayName("CLOSED からはどの役割でもどこへも行けない")
    void CLOSEDは終端() {
        assertThat(IncidentTransitionPolicy.allowedTransitions(CLOSED, EnumSet.allOf(IncidentActorRole.class))).isEmpty();
    }
}
