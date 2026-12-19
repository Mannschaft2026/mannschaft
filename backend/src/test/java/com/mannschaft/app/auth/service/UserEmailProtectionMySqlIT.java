package com.mannschaft.app.auth.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.mannschaft.app.auth.dto.RegisterRequest;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import jakarta.persistence.EntityManager;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

/** メール保存方式の変更後も登録・検索・重複判定を実 MySQL で検証する。 */
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class UserEmailProtectionMySqlIT extends AbstractMySqlIntegrationTest {
    @Autowired private AuthRegistrationService registration;
    @Autowired private UserRepository users;
    @Autowired private EntityManager entityManager;
    @Autowired private JdbcTemplate jdbc;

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

    private RegisterRequest request(String email) {
        return new RegisterRequest(email, "Passw0rd!", "テスト", "ユーザー", "testuser",
                "123-4567", "ja", "Asia/Tokyo", null, "1990-01-01", true, "1.1.0");
    }
}
