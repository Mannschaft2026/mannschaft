package com.mannschaft.app.cms;

import com.mannschaft.app.support.test.AbstractFlywaySchemaIntegrationTest;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261224-1218 実 Flyway スキーマで、{@code MANAGE_CONTENT} の既定付与が ADMIN だけであることを固定する
 * （DEPUTY_ADMIN の行は V309 で取り除いた）。
 */
@DisplayName("CMP-261224-1218 MANAGE_CONTENT の既定付与は ADMIN だけ（Flyway 実スキーマ）")
class ManageContentDeputyDefaultFlywayIT extends AbstractFlywaySchemaIntegrationTest {

    @PersistenceContext
    private EntityManager em;

    @Test
    @DisplayName("role_permissions の MANAGE_CONTENT は ADMIN の行だけ")
    void manageContentIsGrantedToAdminOnly() {
        @SuppressWarnings("unchecked")
        List<Object> roles = em.createNativeQuery(
                        "SELECT r.name FROM role_permissions rp "
                                + "JOIN roles r ON r.id = rp.role_id "
                                + "JOIN permissions p ON p.id = rp.permission_id "
                                + "WHERE p.name = 'MANAGE_CONTENT'")
                .getResultList();
        assertThat(roles).extracting(String::valueOf).containsExactly("ADMIN");
    }
}
