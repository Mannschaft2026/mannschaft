package com.mannschaft.app.auth.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.service.UserEmailLookup;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.annotation.Transactional;

/** 実MySQLの2列照合で欠損行と異なるIDへの一致を確認する。 */
@TestPropertySource(properties = {"mannschaft.user-email.lookup-next-key-id=v2",
        "mannschaft.user-email.lookup-next-key=AgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgI="})
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@Transactional
class UserEmailDualLookupMySqlIT extends AbstractMySqlIntegrationTest {
    @Autowired private UserRepository users;
    @Autowired private UserEmailRepositoryImpl fragment;
    @Autowired private UserEmailLookup lookup;
    @Autowired private JdbcTemplate jdbc;

    @Test
    void partiallyBackfilledRowIsFoundAndDifferentIdsAreRejected() {
        String email = "dual-lookup-" + UUID.randomUUID() + "@example.test";
        var keys = lookup.dualValues(email, UserEmailLookup.Slot.A);
        UserEntity first = save(email);
        assertThat(fragment.findByLookupSlots(keys.a(), keys.b(), false)).isPresent()
                .get().extracting(UserEntity::getId).isEqualTo(first.getId());

        UserEntity other = save("dual-other-" + UUID.randomUUID() + "@example.test");
        jdbc.update("UPDATE users SET email_lookup_next = ? WHERE id = ?", keys.b(), other.getId());
        assertThatThrownBy(() -> fragment.findByLookupSlots(keys.a(), keys.b(), false))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("異なる利用者");
    }

    private UserEntity save(String email) {
        return users.saveAndFlush(UserEntity.builder().email(email)
                .lastName("照合").firstName("試験").displayName("照合試験")
                .status(UserEntity.UserStatus.ACTIVE).isSearchable(true).locale("ja").timezone("Asia/Tokyo")
                .build());
    }
}
