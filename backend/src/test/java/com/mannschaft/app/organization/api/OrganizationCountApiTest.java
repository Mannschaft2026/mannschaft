package com.mannschaft.app.organization.api;

import com.mannschaft.app.organization.service.OrganizationCountService;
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
@DisplayName("OrganizationCountApi")
class OrganizationCountApiTest {

    @Mock
    private OrganizationCountService organizationCountService;

    @InjectMocks
    private OrganizationCountApi api;

    @Test
    void countOrganizations_delegatesTheUntruncatedCount() {
        given(organizationCountService.countOrganizations()).willReturn(3_000_000_000L);

        assertThat(api.countOrganizations()).isEqualTo(3_000_000_000L);

        verify(organizationCountService).countOrganizations();
    }
}
