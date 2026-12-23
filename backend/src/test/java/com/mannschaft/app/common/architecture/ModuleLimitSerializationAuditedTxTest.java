package com.mannschaft.app.common.architecture;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261217-2355 陣 A4-7 T1: D-3T の監査済み例外に加えたモジュールの切替・テンプレート適用の 2 入口が、
 * 到達してよい Repository（チーム行のロックと有料資格の読み取り）だけを許すことを固定する（マスター裁可 2026-12-23）。
 * 入口や Repository を足すと、ここで赤になる。組織側の切替は従来の凍結のままで、監査済み例外に入れていないことも確かめる。
 */
@Tag(ArchUnitTestTag.ARCHUNIT)
@DisplayName("D-3T 監査済み例外: モジュール上限の直列化と適用の資格判定（A4-7 T1）")
class ModuleLimitSerializationAuditedTxTest {

    private static final String SERVICE = "com.mannschaft.app.template.service.ModuleService.";

    @Test
    @DisplayName("toggleTeamModule は TeamRepository だけ、applyTemplate は TeamRepository と資格判定の 2 Repository だけ")
    void 到達先は4件だけ() {
        Map<String, Set<String>> audited = CrossDomainTransactionalTransitiveArchTest.AUDITED_CROSS_DOMAIN_TRANSACTIONS;
        assertThat(audited.get(SERVICE + "toggleTeamModule("
                + "java.lang.Long, com.mannschaft.app.template.dto.ToggleModuleRequest, java.lang.Long)"))
                .containsExactly("com.mannschaft.app.team.repository.TeamRepository");
        assertThat(audited.get(SERVICE + "applyTemplate(java.lang.Long, java.lang.Long, java.lang.Long)"))
                .containsExactlyInAnyOrder(
                        "com.mannschaft.app.team.repository.TeamRepository",
                        "com.mannschaft.app.organization.repository.OrganizationRepository",
                        "com.mannschaft.app.team.repository.TeamOrgMembershipRepository");
    }

    @Test
    @DisplayName("ModuleService の監査済み例外はこの 2 入口だけ（組織側の切替は凍結のまま）")
    void ほかの入口は免除しない() {
        assertThat(CrossDomainTransactionalTransitiveArchTest.AUDITED_CROSS_DOMAIN_TRANSACTIONS.keySet())
                .filteredOn(key -> key.startsWith(SERVICE))
                .hasSize(2);
    }
}
