package com.mannschaft.app.auth.service;

import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.entity.UserEntity.UserStatus;
import com.mannschaft.app.auth.repository.UserRepository;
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
@DisplayName("ActiveUserCountService")
class ActiveUserCountServiceTest {

    @Mock
    private UserRepository userRepository;

    @InjectMocks
    private ActiveUserCountService service;

    @Test
    void countActiveUsers_returnsZeroAndQueriesActiveUsersOnce() {
        given(userRepository.countByStatus(UserStatus.ACTIVE)).willReturn(0L);

        assertThat(service.countActiveUsers()).isZero();

        verify(userRepository).countByStatus(UserStatus.ACTIVE);
    }

    @Test
    void countActiveUsers_propagatesRepositoryFailure() {
        RuntimeException failure = new RuntimeException("database unavailable");
        given(userRepository.countByStatus(UserStatus.ACTIVE)).willThrow(failure);

        assertThatThrownBy(() -> service.countActiveUsers()).isSameAs(failure);
    }

    @Test
    void countActiveUsers_isReadOnlyRequiredTransactionBoundaryUsingDerivedCount() throws NoSuchMethodException {
        Method method = ActiveUserCountService.class.getMethod("countActiveUsers");
        Transactional transactional = method.getAnnotation(Transactional.class);

        assertThat(transactional).isNotNull();
        assertThat(transactional.readOnly()).isTrue();
        assertThat(transactional.propagation()).isEqualTo(Propagation.REQUIRED);
        assertThat(UserRepository.class.getMethod("countByStatus", UserStatus.class).getAnnotation(
                org.springframework.data.jpa.repository.Query.class)).isNull();
        assertThat(UserEntity.class.getAnnotation(org.hibernate.annotations.SQLRestriction.class).value())
                .isEqualTo("deleted_at IS NULL");
    }
}
