package com.mannschaft.app.auth.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

/** 実MySQLの2列照合で欠損行と異なるIDへの一致を確認する。 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@Transactional
class UserEmailDualLookupMySqlIT extends AbstractMySqlIntegrationTest {
    @Autowired private UserRepository users;
    @Autowired private UserEmailRepositoryImpl fragment;
    @Autowired private JdbcTemplate jdbc;

    @Test
    void partiallyBackfilledRowIsFoundAndDifferentIdsAreRejected() {
        String email = "dual-lookup-" + UUID.randomUUID() + "@example.test";
        UserEntity first = save(email);
        // 物理列を照合するSQLに、未補完の予備照合値を渡す。
        String pendingLookup = UUID.randomUUID().toString().replace("-", "").repeat(2);
        assertThat(fragment.findByLookupSlots(first.getEmailLookup(), pendingLookup, false)).isPresent()
                .get().extracting(UserEntity::getId).isEqualTo(first.getId());

        UserEntity other = save("dual-other-" + UUID.randomUUID() + "@example.test");
        jdbc.update("UPDATE users SET email_lookup_next = ? WHERE id = ?", pendingLookup, other.getId());
        assertThatThrownBy(() -> fragment.findByLookupSlots(first.getEmailLookup(), pendingLookup, false))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("異なる利用者");
    }

    private UserEntity save(String email) {
        return users.saveAndFlush(UserEntity.builder().email(email)
                .lastName("照合").firstName("試験").displayName("照合試験")
                .status(UserEntity.UserStatus.ACTIVE).isSearchable(true).locale("ja").timezone("Asia/Tokyo")
                .build());
    }
}
