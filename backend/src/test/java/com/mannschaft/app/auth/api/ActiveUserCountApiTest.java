package com.mannschaft.app.auth.api;

import com.mannschaft.app.auth.service.ActiveUserCountService;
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
@DisplayName("ActiveUserCountApi")
class ActiveUserCountApiTest {

    @Mock
    private ActiveUserCountService activeUserCountService;

    @InjectMocks
    private ActiveUserCountApi api;

    @Test
    void countActiveUsers_delegatesTheUntruncatedCount() {
        given(activeUserCountService.countActiveUsers()).willReturn(3_000_000_000L);

        assertThat(api.countActiveUsers()).isEqualTo(3_000_000_000L);

        verify(activeUserCountService).countActiveUsers();
    }
}
