package com.mannschaft.app.member;

import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.member.dto.CopyMembersRequest;
import com.mannschaft.app.member.dto.PublishRequest;
import com.mannschaft.app.member.entity.MemberProfileEntity;
import com.mannschaft.app.member.entity.TeamPageEntity;
import com.mannschaft.app.member.service.MemberProfileService;
import com.mannschaft.app.member.service.TeamPageService;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

/**
 * CMP-260926-0030: 認可先読みと保存の間の再読、member 内の原子的な書き込みを実 MySQL で検査する。
 *
 * <p>既存の MemberTxBoundaryITSupport の context・spy・MySQL を共有する。試験全体を TX で包まず、
 * 実 Service proxy を直接呼ぶ内部境界試験であり、HTTP 契約試験は MemberOrganizationDraftAccessIT が担う。
 * 将来の Writer クラスを参照せず、既存入口に対する状態不変・拒否を red とする。
 * 保存途中の SQL 失敗の2本は既存原子性の characterization（初回 green が正常）である。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-260926-0030 下書きの再読と原子性")
class MemberOrganizationDraftBoundaryIT extends MemberTxBoundaryITSupport {
    @Autowired private TeamPageService pageService;
    @Autowired private MemberProfileService profileService;
    @Autowired private UserRepository users;

    private Long deputy;
    private Long target;
    private Long alternateOrg;
    private String trigger;

    @BeforeEach
    void draftFixture() {
        deputy = users.save(UserEntity.builder().email("draft-boundary-" + nonce + "@example.com")
                .lastName("試練").firstName("副管理者").displayName("副管理者").isSearchable(true).locale("ja")
                .timezone("Asia/Tokyo").status(UserEntity.UserStatus.ACTIVE).build()).getId();
        inNewTx(() -> {
            MembershipTestHelper.insertMembership(em, deputy, ScopeType.ORGANIZATION, orgId, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, deputy, "DEPUTY_ADMIN", null, orgId);
            alternateOrg = TeamOrgFixtureHelper.insertOrganization(em, "再読の別組織", "draft-race-" + nonce);
        });
        target = teamPageRepository.save(TeamPageEntity.builder().organizationId(orgId).title("コピー先")
                .slug("draft-target-" + nonce).pageType(PageType.YEARLY).status(PageStatus.PUBLISHED).build()).getId();
    }

    @AfterEach
    void cleanDraftFixture() {
        if (trigger != null) jdbc.execute("DROP TRIGGER " + trigger);
        if (target != null) {
            jdbc.update("DELETE FROM member_profiles WHERE team_page_id = ?", target);
            jdbc.update("DELETE FROM team_pages WHERE id = ?", target);
        }
        if (deputy != null) {
            jdbc.update("DELETE FROM user_roles WHERE user_id = ?", deputy);
            jdbc.update("DELETE FROM memberships WHERE user_id = ?", deputy);
            jdbc.update("DELETE FROM users WHERE id = ?", deputy);
        }
        if (alternateOrg != null) jdbc.update("DELETE FROM organizations WHERE id = ?", alternateOrg);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void 状態変更の先読後に下書き化またはscope変更が確定したら拒否する(boolean changeScope) {
        AtomicBoolean changed = new AtomicBoolean();
        doAnswer(inv -> {
            Object permitted = callReal(inv);
            if (deputy.equals(inv.getArgument(0)) && orgId.equals(inv.getArgument(1))
                    && changed.compareAndSet(false, true)) {
                replacePageState(changeScope);
            }
            return permitted;
        }).when(accessControlService).isAdminOrAbove(any(), any(), any());

        assertThatThrownBy(() -> pageService.changeStatus(deputy, pubPageId, new PublishRequest("PUBLISHED")))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getErrorCode()).isEqualTo(MemberErrorCode.PAGE_NOT_FOUND);
        assertThat(changed).as("初回の親読取後・保存前に別TXの変更を確定した").isTrue();
        assertExternalChangeOnly(changeScope);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void コピー元の先読後に下書き化またはscope変更が確定したら複製しない(boolean changeScope) {
        AtomicBoolean changed = new AtomicBoolean();
        doAnswer(inv -> {
            Object permitted = callReal(inv);
            if (deputy.equals(inv.getArgument(0)) && orgId.equals(inv.getArgument(1))
                    && changed.compareAndSet(false, true)) {
                replacePageState(changeScope);
            }
            return permitted;
        }).when(accessControlService).hasRoleOrAbove(any(), any(), any(), any());

        assertThatThrownBy(() -> profileService.copyMembers(deputy, target, new CopyMembersRequest(pubPageId)))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getErrorCode()).isEqualTo(MemberErrorCode.PAGE_NOT_FOUND);
        assertThat(changed).as("コピー元の初回読取後・保存前に別TXの変更を確定した").isTrue();
        assertThat(targetCount()).isZero();
        assertExternalChangeOnly(changeScope);
    }

    @Test
    void 状態変更の権限照会はmemberのTX外で行う() {
        observeAccessControlAndNameResolver();
        pageService.changeStatus(admId, pubPageId, new PublishRequest("DRAFT"));
        assertOutsideMemberTx(observations);
        assertThat(jdbc.queryForObject("SELECT status FROM team_pages WHERE id = ?", String.class, pubPageId))
                .isEqualTo("DRAFT");
    }

    @Test
    void コピー元と先の権限照会はmemberのTX外で行う() {
        observeAccessControlAndNameResolver();
        profileService.copyMembers(admId, target, new CopyMembersRequest(pubPageId));
        assertOutsideMemberTx(observations);
        assertThat(targetCount()).isEqualTo(1);
    }

    @Test
    void 二件目のコピー保存が失敗したら一件目も残さない() {
        profileRepository.save(MemberProfileEntity.builder().teamPageId(pubPageId)
                .displayName("copy-second-" + nonce).sortOrder(1).build());
        trigger = "draft_copy_fail_" + nonce;
        jdbc.execute("CREATE TRIGGER " + trigger + " BEFORE INSERT ON member_profiles FOR EACH ROW BEGIN "
                + "IF NEW.team_page_id = " + target + " AND NEW.display_name = 'copy-second-" + nonce + "' THEN "
                + "SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'draft copy rollback probe'; END IF; END");

        assertThatThrownBy(() -> profileService.copyMembers(admId, target, new CopyMembersRequest(pubPageId)))
                .hasStackTraceContaining("draft copy rollback probe");
        assertThat(targetCount()).as("別TXに分かれた一件目を残してはならない").isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM member_profiles WHERE team_page_id = ?",
                Long.class, pubPageId)).isEqualTo(2);
    }

    @Test
    void ステータス保存が失敗したら元の状態が残る() {
        trigger = "draft_status_fail_" + nonce;
        jdbc.execute("CREATE TRIGGER " + trigger + " BEFORE UPDATE ON team_pages FOR EACH ROW BEGIN "
                + "IF NEW.id = " + pubPageId + " AND NEW.status = 'DRAFT' THEN "
                + "SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'draft status rollback probe'; END IF; END");

        assertThatThrownBy(() -> pageService.changeStatus(admId, pubPageId, new PublishRequest("DRAFT")))
                .hasStackTraceContaining("draft status rollback probe");
        assertThat(jdbc.queryForObject("SELECT status FROM team_pages WHERE id = ?", String.class, pubPageId))
                .isEqualTo("PUBLISHED");
    }

    private void replacePageState(boolean changeScope) {
        // 別TXでコミットする。呼出元のmember TXと同じスナップショットを更新する試験にしない。
        inNewTx(() -> {
            if (changeScope) {
                em.createQuery("UPDATE TeamPageEntity p SET p.organizationId = :org WHERE p.id = :id")
                        .setParameter("org", alternateOrg).setParameter("id", pubPageId).executeUpdate();
            } else {
                em.createQuery("UPDATE TeamPageEntity p SET p.status = :status WHERE p.id = :id")
                        .setParameter("status", PageStatus.DRAFT).setParameter("id", pubPageId).executeUpdate();
            }
        });
    }

    private void assertExternalChangeOnly(boolean changedScope) {
        assertThat(jdbc.queryForObject("SELECT status FROM team_pages WHERE id = ?", String.class, pubPageId))
                .isEqualTo(changedScope ? "PUBLISHED" : "DRAFT");
        assertThat(jdbc.queryForObject("SELECT organization_id FROM team_pages WHERE id = ?", Long.class, pubPageId))
                .isEqualTo(changedScope ? alternateOrg : orgId);
    }

    private long targetCount() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM member_profiles WHERE team_page_id = ?", Long.class, target);
    }
}
