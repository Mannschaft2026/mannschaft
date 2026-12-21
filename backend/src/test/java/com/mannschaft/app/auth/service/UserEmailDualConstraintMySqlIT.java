package com.mannschaft.app.auth.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doReturn;

import com.mannschaft.app.auth.dto.RegisterRequest;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.repository.UserEmailRepositoryImpl;
import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.common.BusinessException;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.aopalliance.intercept.MethodInterceptor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.springframework.aop.framework.Advised;
import org.springframework.aop.support.DefaultPointcutAdvisor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

/** 実DB制約のA/Bそれぞれを、登録事前照合の後に競合させる。 */
@EnabledIf("com.mannschaft.app.auth.service.UserEmailRotationMySqlTestSupport#dockerAvailable")
@ResourceLock(UserEmailRotationMySqlTestSupport.SCHEMA_LOCK)
class UserEmailDualConstraintMySqlIT extends UserEmailRotationMySqlTestSupport {
    @Autowired private AuthRegistrationService registration;
    @Autowired private UserRepository users;
    @Autowired private UserEmailLookup lookup;
    @Autowired private UserEmailKeySet keys;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private UserEmailRepositoryImpl fragment;

    @Test
    void slotAConstraintBecomesAuth004() throws Exception { runConflict(false); }

    @Test
    void slotBConstraintBecomesAuth004() throws Exception { runConflict(true); }

    private void runConflict(boolean slotB) throws Exception {
        String email = "dual-constraint-" + UUID.randomUUID() + "@example.test";
        var slots = lookup.dualValues(email, UserEmailLookup.Slot.A);
        CountDownLatch checked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Advised repository = (Advised) fragment;
        var barrier = new DefaultPointcutAdvisor((MethodInterceptor) invocation -> {
            Object result = invocation.proceed();
            if (invocation.getMethod().getName().equals("findByEmailIncludingDeleted")
                    && email.equals(invocation.getArguments()[0])) {
                assertThat((Optional<?>) result).isEmpty();
                checked.countDown();
                if (!release.await(30, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("事前照合の同期に失敗しました");
                }
            }
            return result;
        });
        var pool = Executors.newSingleThreadExecutor();
        UserEntity other = null;
        boolean metadataChanged = false;
        boolean advisorAdded = false;
        try {
            other = users.saveAndFlush(UserEntity.builder()
                    .email("dual-fixture-" + UUID.randomUUID() + "@example.test")
                    .lastName("照合").firstName("試験").displayName("照合試験")
                    .status(UserEntity.UserStatus.ACTIVE).isSearchable(true).locale("ja").timezone("Asia/Tokyo")
                    .build());
            doReturn(true).when(dualAuthorization).allowed();
            int updated = jdbc.update("UPDATE user_email_key_metadata SET migration_state = 'DUAL', pending_key_id = ?, "
                            + "pending_key_check = ? WHERE singleton_key = 1 AND migration_state = 'SINGLE'",
                    keys.nextId(), keys.next("users.email.lookup-key-check:v1"));
            metadataChanged = updated == 1;
            assertThat(updated).isEqualTo(1);
            repository.addAdvisor(barrier);
            advisorAdded = true;
            var result = pool.submit(() -> {
                try {
                    registration.register(new RegisterRequest(email, "Passw0rd!", "テスト", "ユーザー", "testuser",
                            "123-4567", "ja", "Asia/Tokyo", null, "1990-01-01", true, "1.1.0"), "127.0.0.1");
                    return "success";
                } catch (BusinessException e) {
                    return e.getErrorCode().getCode();
                }
            });
            assertThat(checked.await(30, TimeUnit.SECONDS)).isTrue();
            // 試験だけで不整合を作り、A/B の各制約を独立して競合させる。
            String column = slotB ? "email_lookup_next" : "email_lookup";
            jdbc.update("UPDATE users SET " + column + " = ? WHERE id = ?", slotB ? slots.b() : slots.a(), other.getId());
            release.countDown();
            assertThat(result.get(30, TimeUnit.SECONDS)).isEqualTo("AUTH_004");
        } finally {
            release.countDown();
            pool.shutdownNow();
            try {
                assertThat(pool.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
            } finally {
                if (advisorAdded) {
                    repository.removeAdvisor(barrier);
                }
                try {
                    if (other != null) {
                        jdbc.update("DELETE FROM users WHERE id = ?", other.getId());
                    }
                } finally {
                    if (metadataChanged) {
                        jdbc.update("UPDATE user_email_key_metadata SET migration_state = 'SINGLE', pending_key_id = NULL, "
                                + "pending_key_check = NULL WHERE singleton_key = 1");
                    }
                }
            }
        }
    }
}
