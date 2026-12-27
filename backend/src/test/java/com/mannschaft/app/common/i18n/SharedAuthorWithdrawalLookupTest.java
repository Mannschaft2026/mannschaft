package com.mannschaft.app.common.i18n;

import com.mannschaft.app.auth.service.UserStatusLookupService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Arrays;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

@ExtendWith(MockitoExtension.class)
class SharedAuthorWithdrawalLookupTest {
    @Mock private UserStatusLookupService users;
    @InjectMocks private SharedAuthorWithdrawalLookup lookup;

    @Test
    void batchesDistinctPositiveIdsAndTreatsOnlyMissingOrZeroAsWithdrawn() {
        given(users.filterExisting(Set.of(1L, 2L))).willReturn(Set.of(1L));
        assertThat(lookup.findWithdrawn(Arrays.asList(null, 0L, -1L, 1L, 2L, 2L)))
                .containsExactlyInAnyOrder(0L, 2L);
        verify(users).filterExisting(Set.of(1L, 2L));
    }

    @Test
    void zeroAndNullDoNotQuery() {
        assertThat(lookup.findWithdrawn(Arrays.asList(null, 0L, -1L))).containsExactly(0L);
        verifyNoInteractions(users);
    }

    @Test
    void failureIsPropagated() {
        var failure = new IllegalStateException("lookup failed");
        given(users.filterExisting(any())).willThrow(failure);
        assertThatThrownBy(() -> lookup.findWithdrawn(List.of(1L))).isSameAs(failure);
    }
}
