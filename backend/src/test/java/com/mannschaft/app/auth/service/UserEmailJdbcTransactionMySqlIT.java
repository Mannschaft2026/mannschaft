package com.mannschaft.app.auth.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

/** 実アプリの JPA と JDBC が同じ TX 接続を使うことを確認する。 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class UserEmailJdbcTransactionMySqlIT extends AbstractMySqlIntegrationTest {
    @Autowired private EntityManager entityManager;
    @Autowired private JdbcTemplate jdbc;

    @Test
    @Transactional
    void entityManagerAndJdbcTemplateUseSameConnection() {
        Number entityConnection = (Number) entityManager.createNativeQuery("SELECT CONNECTION_ID()").getSingleResult();
        Long jdbcConnection = jdbc.queryForObject("SELECT CONNECTION_ID()", Long.class);
        assertThat(jdbcConnection).isEqualTo(entityConnection.longValue());
    }
}
