package com.mannschaft.app.team.api;

import com.mannschaft.app.team.service.TeamCountService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.verify;

@ExtendWith(MockitoExtension.class)
@DisplayName("TeamCountApi")
class TeamCountApiTest {

    @Mock
    private TeamCountService teamCountService;

    @InjectMocks
    private TeamCountApi api;

    @Test
    void countTeams_delegatesTheUntruncatedCount() {
        given(teamCountService.countTeams()).willReturn(3_000_000_000L);

        assertThat(api.countTeams()).isEqualTo(3_000_000_000L);

        verify(teamCountService).countTeams();
    }
}
