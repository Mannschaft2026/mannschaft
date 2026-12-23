package com.mannschaft.app.admin.batch;

import com.mannschaft.app.membership.domain.ScopeType;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.LongStream;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** ページ制御を素の値と記録で検証する。実DBの整合性は別の試練で検証する。 */
class ScopeInactivityArchiveBatchTest {
    @Test
    void finitePagesContinueAfterFailureAndDoNotStartOrganizations() {
        var visited = new ArrayList<Long>();
        var phases = new ArrayList<ScopeType>();
        assertThatThrownBy(() -> ScopeInactivityArchiveBatch.runPhases(
                type -> { phases.add(type); return 101; },
                (type, cursor, upper, limit) -> LongStream.rangeClosed(cursor + 1, Math.min(upper, cursor + limit)).boxed().toList(),
                (type, id) -> {
                    visited.add(id);
                    if (id == 1) throw new IllegalStateException("合成失敗");
                    return ScopeInactivityArchiveWorker.Outcome.INELIGIBLE;
                })).isInstanceOf(IllegalStateException.class);
        assertThat(visited).hasSize(101).endsWith(101L);
        assertThat(phases).containsExactly(ScopeType.TEAM);
    }

    @Test
    void emptyOrSkippedTeamsAdvanceToOrganizations() {
        for (boolean empty : List.of(true, false)) {
            var phases = new ArrayList<ScopeType>();
            ScopeInactivityArchiveBatch.runPhases(
                    type -> { phases.add(type); return empty ? 0 : 1; },
                    (type, cursor, upper, limit) -> List.of(1L),
                    (type, id) -> ScopeInactivityArchiveWorker.Outcome.INELIGIBLE);
            assertThat(phases).containsExactly(ScopeType.TEAM, ScopeType.ORGANIZATION);
        }
    }

    @Test
    void candidateBeyondFixedUpperBoundIsRejected() {
        assertThatThrownBy(() -> ScopeInactivityArchiveBatch.runPhases(
                type -> 1, (type, cursor, upper, limit) -> List.of(2L),
                (type, id) -> ScopeInactivityArchiveWorker.Outcome.ARCHIVED))
                .isInstanceOf(IllegalStateException.class);
    }
}
