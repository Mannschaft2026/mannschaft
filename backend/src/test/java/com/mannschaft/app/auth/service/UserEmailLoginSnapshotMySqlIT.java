package com.mannschaft.app.auth.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.mannschaft.app.auth.dto.LoginRequest;
import com.mannschaft.app.auth.dto.LoginResponse;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.BoundSqlCapture;
import com.mannschaft.app.support.test.MembershipTestHelper;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** ログイン照合途中にメールが変わっても別時点のメールを返さない。 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class UserEmailLoginSnapshotMySqlIT extends AbstractMySqlIntegrationTest {
    @Autowired private AuthService authService;
    @Autowired private UserRepository users;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PasswordEncoder passwordEncoder;

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void loginDoesNotReturnEmailFromLaterSnapshot() throws Exception {
        String oldEmail = "login-old-" + UUID.randomUUID() + "@example.test";
        String newEmail = "login-new-" + UUID.randomUUID() + "@example.test";
        String password = "Passw0rd!";
        UserEntity fixture = users.saveAndFlush(UserEntity.builder().email(oldEmail)
                .passwordHash(passwordEncoder.encode(password)).lastName("照合").firstName("試験")
                .displayName("照合試験").status(UserEntity.UserStatus.ACTIVE).isSearchable(true)
                .locale("ja").timezone("Asia/Tokyo").build());
        var reached = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var pool = Executors.newSingleThreadExecutor();
        try {
            var future = pool.submit(() -> {
                try (var ignored = BoundSqlCapture.pauseAfterEmailSnapshot(reached, release)) {
                    try {
                        Object body = authService.login(new LoginRequest(oldEmail, password, false, null),
                                "127.0.0.1", "synthetic-test").getData();
                        assertThat(body).isInstanceOf(LoginResponse.class);
                        return ((LoginResponse) body).getEmail();
                    } catch (BusinessException e) {
                        assertThat(e.getErrorCode().getCode()).isEqualTo("AUTH_001");
                        return null;
                    }
                }
            });
            assertThat(reached.await(30, TimeUnit.SECONDS)).isTrue();
            var columns = MembershipTestHelper.userEmailColumns(jdbc, newEmail);
            assertThat(jdbc.update("UPDATE users SET email_ciphertext = ?, email_lookup = ? WHERE id = ?",
                    columns.ciphertext(), columns.lookup(), fixture.getId())).isEqualTo(1);
            release.countDown();
            String observedEmail = future.get(30, TimeUnit.SECONDS);
            assertThat(observedEmail).isNull();
            Object newLogin = authService.login(new LoginRequest(newEmail, password, false, null),
                    "127.0.0.1", "synthetic-test").getData();
            assertThat(newLogin).isInstanceOf(LoginResponse.class);
            assertThat(((LoginResponse) newLogin).getEmail()).isEqualTo(newEmail);
        } finally {
            release.countDown();
            pool.shutdownNow();
            assertThat(pool.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
    }
    @Test
    @Transactional
    void lookupDoesNotReturnStaleManagedEmailAfterDatabaseChange() {
        String oldEmail = "managed-old-" + UUID.randomUUID() + "@example.test";
        String newEmail = "managed-new-" + UUID.randomUUID() + "@example.test";
        UserEntity managed = users.saveAndFlush(UserEntity.builder().email(oldEmail)
                .passwordHash(passwordEncoder.encode("Passw0rd!")).lastName("照合").firstName("試験")
                .displayName("照合試験").status(UserEntity.UserStatus.ACTIVE).isSearchable(true)
                .locale("ja").timezone("Asia/Tokyo").build());
        var columns = MembershipTestHelper.userEmailColumns(jdbc, newEmail);
        assertThat(jdbc.update("UPDATE users SET email_ciphertext = ?, email_lookup = ? WHERE id = ?",
                columns.ciphertext(), columns.lookup(), managed.getId())).isEqualTo(1);
        var found = users.findByEmail(newEmail);
        assertThat(found.isEmpty() || newEmail.equals(found.orElseThrow().getEmail())).isTrue();
    }

    @Test
    @Transactional
    void lookupDoesNotReturnStaleCaseVariantFromManagedEntity() {
        String oldEmail = "case-old-" + UUID.randomUUID() + "@example.test";
        String newEmail = oldEmail.toUpperCase(java.util.Locale.ROOT);
        UserEntity managed = users.saveAndFlush(UserEntity.builder().email(oldEmail)
                .passwordHash(passwordEncoder.encode("Passw0rd!")).lastName("照合").firstName("試験")
                .displayName("照合試験").status(UserEntity.UserStatus.ACTIVE).isSearchable(true)
                .locale("ja").timezone("Asia/Tokyo").build());
        var columns = MembershipTestHelper.userEmailColumns(jdbc, newEmail);
        assertThat(jdbc.update("UPDATE users SET email_ciphertext = ?, email_lookup = ? WHERE id = ?",
                columns.ciphertext(), columns.lookup(), managed.getId())).isEqualTo(1);
        var found = users.findByEmail(newEmail);
        assertThat(found.isEmpty() || newEmail.equals(found.orElseThrow().getEmail())).isTrue();
    }

}
