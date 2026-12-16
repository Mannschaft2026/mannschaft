package com.mannschaft.app.organization.service;

import com.mannschaft.app.organization.entity.OrganizationEntity;
import com.mannschaft.app.organization.repository.OrganizationRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.lang.reflect.Method;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.verify;

@ExtendWith(MockitoExtension.class)
@DisplayName("OrganizationCountService")
class OrganizationCountServiceTest {

    @Mock
    private OrganizationRepository organizationRepository;

    @InjectMocks
    private OrganizationCountService service;

    @Test
    void countOrganizations_returnsZeroAndQueriesOnce() {
        given(organizationRepository.count()).willReturn(0L);

        assertThat(service.countOrganizations()).isZero();

        verify(organizationRepository).count();
    }

    @Test
    void countOrganizations_propagatesRepositoryFailure() {
        RuntimeException failure = new RuntimeException("database unavailable");
        given(organizationRepository.count()).willThrow(failure);

        assertThatThrownBy(() -> service.countOrganizations()).isSameAs(failure);
    }

    @Test
    void countOrganizations_isReadOnlyRequiredTransactionBoundaryUsingJpaCount() throws NoSuchMethodException {
        Method method = OrganizationCountService.class.getMethod("countOrganizations");
        Transactional transactional = method.getAnnotation(Transactional.class);

        assertThat(transactional).isNotNull();
        assertThat(transactional.readOnly()).isTrue();
        assertThat(transactional.propagation()).isEqualTo(Propagation.REQUIRED);
        assertThat(OrganizationRepository.class.getMethod("count").getDeclaringClass()).isEqualTo(
                org.springframework.data.repository.CrudRepository.class);
        assertThat(OrganizationEntity.class.getAnnotation(org.hibernate.annotations.SQLRestriction.class).value())
                .isEqualTo("deleted_at IS NULL");
    }
}
