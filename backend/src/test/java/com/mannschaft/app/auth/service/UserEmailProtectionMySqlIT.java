package com.mannschaft.app.auth.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.mannschaft.app.auth.dto.RegisterRequest;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import jakarta.persistence.EntityManager;
import jakarta.validation.Validator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.annotation.Propagation;

/** メール保存方式の変更後も登録・検索・重複判定を実 MySQL で検証する。 */
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class UserEmailProtectionMySqlIT extends AbstractMySqlIntegrationTest {
    @Autowired private AuthRegistrationService registration;
    @Autowired private UserRepository users;
    @Autowired private EntityManager entityManager;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private Validator validator;

    @Test
    @DisplayName("登録したメールは通常検索でき、旧平文列は存在しない")
    void registerAndLookupWithoutLegacyPlaintextColumn() {
        String email = "cmp-email-lookup@example.test";
        registration.register(request(email), "127.0.0.1");
        entityManager.flush();
        entityManager.clear();

        assertThat(users.findByEmail(email)).isPresent()
                .get().extracting(UserEntity::getEmail).isEqualTo(email);
        Long userId = users.findByEmail(email).orElseThrow().getId();
        jdbc.queryForMap("SELECT * FROM users WHERE id = ?", userId).forEach((column, value) -> {
            String stored = value instanceof byte[] bytes
                    ? new String(bytes, StandardCharsets.UTF_8) : String.valueOf(value);
            assertThat(stored).as("users.%s にメール平文を保存しない", column).doesNotContain(email);
        });
        assertThat(users.existsByEmail(email)).isTrue();
        assertThat(users.findByEmail("cmp-email-absent@example.test")).isEmpty();
        Integer oldColumns = jdbc.queryForObject("""
                SELECT COUNT(*) FROM information_schema.columns
                WHERE table_schema = DATABASE() AND table_name = 'users' AND column_name = 'email'
                """, Integer.class);
        assertThat(oldColumns).as("users.email の旧平文列を撤去する").isZero();
    }

    @Test
    @DisplayName("同じメールの直列登録は従来の重複エラーを返す")
    void duplicateRegistration() {
        String email = "cmp-email-duplicate@example.test";
        registration.register(request(email), "127.0.0.1");
        entityManager.flush();
        assertThatThrownBy(() -> registration.register(request(email), "127.0.0.1"))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode().getCode())
                .isEqualTo("AUTH_004");
    }

    @Test
    @DisplayName("退会済みメールは通常検索に現れず、再登録は退会済みエラーを返す")
    void withdrawnEmailRemainsReserved() {
        String email = "cmp-email-withdrawn@example.test";
        registration.register(request(email), "127.0.0.1");
        UserEntity user = users.findByEmail(email).orElseThrow();
        user.requestDeletion();
        entityManager.flush();
        entityManager.clear();

        assertThat(users.findByEmail(email)).isEmpty();
        assertThat(users.findByEmailIncludingDeleted(email)).isPresent();
        assertThatThrownBy(() -> registration.register(request(email), "127.0.0.1"))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode().getCode())
                .isEqualTo("AUTH_041");
    }

    @Test
    @DisplayName("MySQL の照合順序と同じメールを検索し、重複登録を拒否する")
    void lookupAndDuplicateFollowMysqlCollation() {
        assertEquivalent("cmp-case@example.test", "CMP-CASE@example.test");
        assertEquivalent("cmp-cafe@example.test", "cmp-café@example.test");
    }

    private void assertEquivalent(String original, String variant) {
        assertThat(validator.validate(request(original))).isEmpty();
        assertThat(validator.validate(request(variant))).isEmpty();
        Boolean equivalent = jdbc.queryForObject("""
                SELECT CAST(? AS CHAR CHARACTER SET utf8mb4) COLLATE utf8mb4_0900_ai_ci =
                       CAST(? AS CHAR CHARACTER SET utf8mb4) COLLATE utf8mb4_0900_ai_ci
                """, Boolean.class, original, variant);
        assertThat(equivalent).isTrue();
        registration.register(request(original), "127.0.0.1");
        entityManager.flush();
        entityManager.clear();
        assertThat(users.findByEmail(variant)).isPresent()
                .get().extracting(UserEntity::getEmail).isEqualTo(original);
        assertThat(users.existsByEmail(variant)).isTrue();
        assertThatThrownBy(() -> registration.register(request(variant), "127.0.0.1"))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode().getCode())
                .isEqualTo("AUTH_004");
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    @DisplayName("同時登録は独立したトランザクションで一件成功し一件は重複となる")
    void concurrentRegistrationHasOneWinner() throws Exception {
        String email = "cmp-race-" + UUID.randomUUID() + "@example.test";
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        var executor = Executors.newFixedThreadPool(2);
        try {
            var tasks = java.util.stream.IntStream.range(0, 2).mapToObj(i -> executor.submit(() -> {
                ready.countDown();
                if (!start.await(10, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("登録開始を待機できませんでした");
                }
                try {
                    registration.register(request(email), "127.0.0." + (i + 2));
                    return "success";
                } catch (BusinessException e) {
                    return e.getErrorCode().getCode();
                }
            })).toList();
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            assertThat(List.of(tasks.get(0).get(30, TimeUnit.SECONDS), tasks.get(1).get(30, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder("success", "AUTH_004");
            assertThat(users.findByEmail(email)).isPresent();
        } finally {
            start.countDown();
            executor.shutdownNow();
            assertThat(executor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
    }

    private RegisterRequest request(String email) {
        return new RegisterRequest(email, "Passw0rd!", "テスト", "ユーザー", "testuser",
                "123-4567", "ja", "Asia/Tokyo", null, "1990-01-01", true, "1.1.0");
    }
}
