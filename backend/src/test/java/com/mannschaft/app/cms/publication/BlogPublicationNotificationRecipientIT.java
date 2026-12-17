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
 * <p>通知の本体（{@link BlogPublicationNotificationIT}）は commit 後の非同期配送を待つためトランザクションを持てず、
 * DEPUTY_ADMIN の MANAGE_CONTENT の既定付与を外すと共有の DB を書き換えてしまう。宛先の関数
 * （{@link RoleService#getAdminAndPermittedDeputyUserIdsByTeamId}・{@link RoleService#getAdminAndPermittedDeputyUserIdsByOrganizationId}。
 * 通知のリスナーが MANAGE_CONTENT で呼ぶ）はここで、既定をテストのトランザクションの中だけで外して確かめる
 * （{@link BlogPublicationItSupport} の土台が外す）。</p>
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
        assertThat(roleService.getAdminAndPermittedDeputyUserIdsByTeamId(c.soccer, MANAGE_CONTENT))
                .containsExactlyInAnyOrder(c.bucho, c.deputyA);
    }

    @Test
    @DisplayName("AC-68: 副管理者のいないフットサル部の宛先は監督だけ")
    void 副管理者のいないチーム() {
        assertThat(roleService.getAdminAndPermittedDeputyUserIdsByTeamId(c.futsal, MANAGE_CONTENT))
                .containsExactly(c.kantoku);
    }

    @Test
    @DisplayName("AC-69: 協会の宛先は会長と副会長A（MANAGE_CONTENT あり）だけで、副会長B・山田さんは入らない")
    void 組織の宛先() {
        assertThat(roleService.getAdminAndPermittedDeputyUserIdsByOrganizationId(c.association, MANAGE_CONTENT))
                .containsExactlyInAnyOrder(c.kaicho, c.fukuA);
    }

    @Test
    @DisplayName("脱退した部長は宛先に入らない")
    void 脱退した管理者は入らない() {
        leaveTeam(c.bucho, c.soccer);
        assertThat(roleService.getAdminAndPermittedDeputyUserIdsByTeamId(c.soccer, MANAGE_CONTENT))
                .containsExactly(c.deputyA);
    }
}
