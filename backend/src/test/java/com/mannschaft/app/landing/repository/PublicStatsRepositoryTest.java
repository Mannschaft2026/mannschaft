package com.mannschaft.app.landing.repository;

import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceException;
import jakarta.persistence.Query;
import java.math.BigInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class PublicStatsRepositoryTest {

    @Mock
    private EntityManager entityManager;

    @Mock
    private Query query;

    @InjectMocks
    private PublicStatsRepository repository;

    @ParameterizedTest
    @CsvSource({"0, 0, 0", "3000000000, 10, 11"})
    void readsAllCountsWithOneStatement(long users, int teams, long organizations) {
        when(entityManager.createNativeQuery(anyString())).thenReturn(query);
        when(query.getSingleResult()).thenReturn(new Object[]{BigInteger.valueOf(users), teams, organizations});

        var result = repository.readCounts();

        assertThat(result.getTotalUsers()).isEqualTo(users);
        assertThat(result.getTotalTeams()).isEqualTo(teams);
        assertThat(result.getTotalOrganizations()).isEqualTo(organizations);
        assertThat(result.getCountryBreakdown()).isNull();
        var statement = ArgumentCaptor.forClass(String.class);
        verify(entityManager).createNativeQuery(statement.capture());
        assertThat(statement.getValue())
                .contains("v_auth_landing_active_user_count", "v_team_landing_team_count",
                        "v_organization_landing_organization_count");
        verify(query).getSingleResult();
        verifyNoMoreInteractions(entityManager, query);
    }

    @Test
    void propagatesQueryFailureWithoutReturningPartialCounts() {
        var failure = new PersistenceException("aggregate query failed");
        when(entityManager.createNativeQuery(anyString())).thenReturn(query);
        when(query.getSingleResult()).thenThrow(failure);

        assertThatThrownBy(repository::readCounts).isSameAs(failure);
        verify(entityManager).createNativeQuery(anyString());
        verify(query).getSingleResult();
        verifyNoMoreInteractions(entityManager, query);
    }
}
