package com.mannschaft.app.auth.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.mannschaft.app.auth.dto.RegisterRequest;
import com.mannschaft.app.auth.repository.UserEmailRepositoryImpl;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.aopalliance.intercept.MethodInterceptor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.aop.framework.Advised;
import org.springframework.aop.support.DefaultPointcutAdvisor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** 両TXが最後の存在確認を通過した後に同時登録する。 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class UserEmailRaceDeterministicMySqlIT extends AbstractMySqlIntegrationTest {
    @Autowired private AuthRegistrationService registration;
    @Autowired private UserEmailRepositoryImpl emailRepository;

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void concurrentRegistrationsAfterBothPrechecks() throws Exception {
        String email = "cmp-barrier-" + UUID.randomUUID() + "@example.test";
        CountDownLatch checked = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);
        Advised repository = (Advised) emailRepository;
        var barrier = new DefaultPointcutAdvisor((MethodInterceptor) invocation -> {
            Object result = invocation.proceed();
            if (invocation.getMethod().getName().equals("findByEmailIncludingDeleted")
                    && email.equals(invocation.getArguments()[0])) {
                assertThat((Optional<?>) result).isEmpty();
                checked.countDown();
                if (!release.await(30, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("事前確認の同期に失敗しました");
                }
            }
            return result;
        });
        var pool = Executors.newFixedThreadPool(2);
        repository.addAdvisor(barrier);
        try {
            var tasks = java.util.stream.IntStream.range(0, 2).mapToObj(i -> pool.submit(() -> {
                try {
                    registration.register(new RegisterRequest(email, "Passw0rd!", "テスト", "ユーザー", "testuser",
                            "123-4567", "ja", "Asia/Tokyo", null, "1990-01-01", true, "1.1.0"), "127.0.0.1");
                    return "success";
                } catch (BusinessException e) {
                    return e.getErrorCode().getCode();
                }
            })).toList();
            assertThat(checked.await(30, TimeUnit.SECONDS)).isTrue();
            release.countDown();
            assertThat(List.of(tasks.get(0).get(30, TimeUnit.SECONDS), tasks.get(1).get(30, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder("success", "AUTH_004");
        } finally {
            release.countDown();
            pool.shutdownNow();
            try {
                assertThat(pool.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
            } finally {
                assertThat(repository.removeAdvisor(barrier)).isTrue();
            }
        }
    }
}
