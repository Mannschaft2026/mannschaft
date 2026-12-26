package com.mannschaft.app.cms.publication;

import com.mannschaft.app.role.service.RoleService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.annotation.Transactional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261207-0834 掲載申請の通知の宛先（AC-17・18・69 のうち「権限なしの副管理者に届かない」）。
 *
 * <p>通知の本体（{@link BlogPublicationNotificationIT}）は commit 後の非同期配送を待つためトランザクションを持てない。
 * 宛先の関数
 * （{@link RoleService#getAdminAndDelegatedDeputyUserIdsByTeamId}・{@link RoleService#getAdminAndDelegatedDeputyUserIdsByOrganizationId}。
 * 通知のリスナーが MANAGE_CONTENT で呼ぶ）はここで確かめる（副管理者は権限グループの委任だけを数える。
 * CMP-261224-1218）。</p>
 */
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261207-0834 掲載申請の通知の宛先")
class BlogPublicationNotificationRecipientIT extends BlogPublicationItSupport {

    @Autowired
    private RoleService roleService;

    @Test
    @DisplayName("AC-17・18: サッカー部の宛先は部長と副部長A（MANAGE_CONTENT あり）だけで、副部長B・佐藤さん・鈴木さん・運営は入らない")
    void チームの宛先() {
        assertThat(roleService.getAdminAndDelegatedDeputyUserIdsByTeamId(c.soccer, MANAGE_CONTENT))
                .containsExactlyInAnyOrder(c.bucho, c.deputyA);
    }

    @Test
    @DisplayName("AC-68: 副管理者のいないフットサル部の宛先は監督だけ")
    void 副管理者のいないチーム() {
        assertThat(roleService.getAdminAndDelegatedDeputyUserIdsByTeamId(c.futsal, MANAGE_CONTENT))
                .containsExactly(c.kantoku);
    }

    @Test
    @DisplayName("AC-69: 協会の宛先は会長と副会長A（MANAGE_CONTENT あり）だけで、副会長B・山田さんは入らない")
    void 組織の宛先() {
        assertThat(roleService.getAdminAndDelegatedDeputyUserIdsByOrganizationId(c.association, MANAGE_CONTENT))
                .containsExactlyInAnyOrder(c.kaicho, c.fukuA);
    }

    @Test
    @DisplayName("脱退した部長は宛先に入らない")
    void 脱退した管理者は入らない() {
        leaveTeam(c.bucho, c.soccer);
        assertThat(roleService.getAdminAndDelegatedDeputyUserIdsByTeamId(c.soccer, MANAGE_CONTENT))
                .containsExactly(c.deputyA);
    }
}
