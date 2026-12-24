package com.mannschaft.app.common.architecture;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261217-2355 陣 A4-7 T3a: D-3T の監査済み例外に加えた管理用の権限グループ単件割当・解除の 2 入口が、
 * 到達してよい Repository（users 行のロック・在籍の読み取り・課金権限の監査）だけを許すことを固定する。
 * 入口全体の免除や Repository の追加は、ここで赤になる。既存の監査済み例外は 1 件も変えていないことも確かめる。
 */
@Tag(ArchUnitTestTag.ARCHUNIT)
@DisplayName("D-3T 監査済み例外: 管理用の権限グループ単件割当・解除（A4-7 T3a）")
class PermissionGroupSingleAssignmentAuditedTxTest {

    private static final String SERVICE = "com.mannschaft.app.role.service.PermissionGroupService.";
    private static final String SIGNATURE =
            "(java.lang.Long, java.lang.Long, java.lang.Long, java.lang.String, java.lang.Long)";

    @Test
    @DisplayName("単件割当・解除の 2 入口は users 行のロック・在籍の読み取り・監査の 3 Repository だけ")
    void 単件割当と解除の到達先() {
        Map<String, Set<String>> audited = CrossDomainTransactionalTransitiveArchTest.AUDITED_CROSS_DOMAIN_TRANSACTIONS;
        for (String method : new String[]{"addUserPermissionGroup", "removeUserPermissionGroup"}) {
            assertThat(audited.get(SERVICE + method + SIGNATURE)).as(method)
                    .containsExactlyInAnyOrder(
                            "com.mannschaft.app.auth.repository.UserRepository",
                            "com.mannschaft.app.membership.repository.MembershipRepository",
                            "com.mannschaft.app.auth.repository.AuditLogRepository");
        }
    }

    @Test
    @DisplayName("全件置換の入口（凍結済みの負債）は監査済み例外に入れない。監査済み例外は既存 9 件・単件の 2 件・モジュール上限の直列化 2 入口（A4-7 T1）の計 13 件")
    void 全件置換は免除しない() {
        Map<String, Set<String>> audited = CrossDomainTransactionalTransitiveArchTest.AUDITED_CROSS_DOMAIN_TRANSACTIONS;
        assertThat(audited.keySet()).noneMatch(key -> key.startsWith(SERVICE + "assignUserPermissionGroups("));
        assertThat(audited).hasSize(13);
    }
}
