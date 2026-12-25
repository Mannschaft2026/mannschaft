package com.mannschaft.app.auth.service;

import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.repository.UserRepository;
import java.time.LocalDateTime;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.given;

@ExtendWith(MockitoExtension.class)
class BillingUserQueryServiceTest {
    private static final long PAYER = 100L;
    @Mock private UserRepository userRepository;
    @InjectMocks private BillingUserQueryService service;

    @Test
    @DisplayName("残債2: resolveEmailForStripeCustomer はアクティブユーザーの実メールを返す")
    void resolveEmailForStripeCustomer_activeUser_returnsEmail() {
        UserEntity user = UserEntity.builder()
                .email("real-user@example.co.jp")
                .build();
        given(userRepository.findById(PAYER)).willReturn(Optional.of(user));

        Optional<String> email = service.resolveEmailForStripeCustomer(PAYER);

        assertThat(email).contains("real-user@example.co.jp");
    }

    @Test
    @DisplayName("残債2: resolveEmailForStripeCustomer は退会済み（deletedAt 非 null）ユーザーには空を返す")
    void resolveEmailForStripeCustomer_withdrawnUser_returnsEmpty() {
        UserEntity user = UserEntity.builder()
                .email("withdrawn-xxx@deleted.mannschaft.internal")
                .deletedAt(LocalDateTime.now().minusDays(1))
                .build();
        given(userRepository.findById(PAYER)).willReturn(Optional.of(user));

        Optional<String> email = service.resolveEmailForStripeCustomer(PAYER);

        assertThat(email).isEmpty();
    }

    @Test
    @DisplayName("残債2: resolveEmailForStripeCustomer は対象ユーザー不在なら空を返す")
    void resolveEmailForStripeCustomer_notFound_returnsEmpty() {
        given(userRepository.findById(PAYER)).willReturn(Optional.empty());

        Optional<String> email = service.resolveEmailForStripeCustomer(PAYER);

        assertThat(email).isEmpty();
    }
}
