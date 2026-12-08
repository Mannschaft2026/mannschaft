package com.mannschaft.app.social.announcement;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.visibility.ContentVisibilityChecker;
import com.mannschaft.app.common.visibility.ReferenceType;
import com.mannschaft.app.organization.OrgErrorCode;
import com.mannschaft.app.organization.service.OrganizationService;
import com.mannschaft.app.team.TeamErrorCode;
import com.mannschaft.app.team.service.TeamService;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.annotation.Transactional;

import java.lang.reflect.Method;
import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * CMP-261206-1822: お知らせ一覧のスコープの門 {@link AnnouncementScopeAccessGate} の単体テスト（試練）。
 *
 * <p>チームは {@link TeamService#assertActiveTeamExists} → {@link ContentVisibilityChecker#canView}(TEAM)、
 * 組織は {@link OrganizationService#assertActiveOrganizationExists} → canView(ORGANIZATION) の順で評価し
 * （{@code BlogScopeAccessGuard#resolveVisible} の数値 ID 経路と同じ）、拒否・例外はすべて
 * {@link CommonErrorCode#COMMON_005}（不在 slug の 404 と同一）に畳む（fail-closed・存在秘匿）。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("AnnouncementScopeAccessGate（CMP-261206-1822）")
class AnnouncementScopeAccessGateTest {

    private static final Long VIEWER = 7L;
    private static final Long TEAM_ID = 3L;
    private static final Long ORG_ID = 9L;

    @Mock private TeamService teamService;
    @Mock private OrganizationService organizationService;
    @Mock private ContentVisibilityChecker visibilityChecker;

    private AnnouncementScopeAccessGate gate;

    @BeforeEach
    void setUp() {
        gate = new AnnouncementScopeAccessGate(teamService, organizationService, visibilityChecker);
    }

    // ── チーム ──────────────────────────────────────────────

    @Test
    @DisplayName("[判定順] ACTIVE かつ可視のチームは通す（実在確認 assertActiveTeamExists → 可視判定 canView(TEAM) の順。組織側は呼ばない）")
    void activeVisibleTeamPasses() {
        lenient().when(visibilityChecker.canView(ReferenceType.TEAM, TEAM_ID, VIEWER)).thenReturn(true);

        assertThatCode(() -> gate.assertVisible(AnnouncementScopeType.TEAM, TEAM_ID, VIEWER))
                .doesNotThrowAnyException();

        InOrder order = inOrder(teamService, visibilityChecker);
        order.verify(teamService).assertActiveTeamExists(TEAM_ID);
        order.verify(visibilityChecker).canView(ReferenceType.TEAM, TEAM_ID, VIEWER);
        verifyNoInteractions(organizationService);
    }

    @Test
    @DisplayName("[PROVISIONED・論理削除・不在] 実在確認で拒否（TEAM_001）されたチームは COMMON_005 に畳み、canView を呼ばない")
    void inactiveTeamIsNotFoundWithoutCanView() {
        doThrow(new BusinessException(TeamErrorCode.TEAM_001)).when(teamService).assertActiveTeamExists(TEAM_ID);

        assertNotFound(() -> gate.assertVisible(AnnouncementScopeType.TEAM, TEAM_ID, VIEWER));
        verify(visibilityChecker, never()).canView(any(), any(), any());
    }

    @Test
    @DisplayName("[SYSTEM_ADMIN] 閲覧者が可視判定で通る者（SYSTEM_ADMIN 相当）でも PROVISIONED のチームは COMMON_005（門は役割で短絡しない）")
    void provisionedTeamIsNotFoundEvenForSystemAdmin() {
        // SYSTEM_ADMIN なら canView は true を返しうるが、実在確認の拒否が先に効くこと
        lenient().when(visibilityChecker.canView(any(), any(), any())).thenReturn(true);
        doThrow(new BusinessException(TeamErrorCode.TEAM_001)).when(teamService).assertActiveTeamExists(TEAM_ID);

        assertNotFound(() -> gate.assertVisible(AnnouncementScopeType.TEAM, TEAM_ID, VIEWER));
        verify(visibilityChecker, never()).canView(any(), any(), any());
    }

    @Test
    @DisplayName("[アーカイブ・公開範囲外] 不可視（canView=false）のチームは COMMON_005")
    void invisibleTeamIsNotFound() {
        lenient().when(visibilityChecker.canView(ReferenceType.TEAM, TEAM_ID, VIEWER)).thenReturn(false);

        assertNotFound(() -> gate.assertVisible(AnnouncementScopeType.TEAM, TEAM_ID, VIEWER));
    }

    @Test
    @DisplayName("[fail-closed] チームの実在確認・可視判定で起きた RuntimeException は COMMON_005（原因例外を保持する）")
    void teamExceptionsAreNotFound() {
        IllegalStateException dbDown = new IllegalStateException("db down");
        doThrow(dbDown).when(teamService).assertActiveTeamExists(TEAM_ID);
        assertNotFound(() -> gate.assertVisible(AnnouncementScopeType.TEAM, TEAM_ID, VIEWER))
                .hasCause(dbDown);

        IllegalStateException resolverDown = new IllegalStateException("resolver down");
        lenient().when(visibilityChecker.canView(ReferenceType.TEAM, 4L, VIEWER)).thenThrow(resolverDown);
        assertNotFound(() -> gate.assertVisible(AnnouncementScopeType.TEAM, 4L, VIEWER))
                .hasCause(resolverDown);
    }

    @Test
    @DisplayName("[fail-closed] 実在確認が COMMON_005 以外の BusinessException（例: 権限系）を投げても COMMON_005 に畳む")
    void otherBusinessExceptionIsNotFound() {
        doThrow(new BusinessException(CommonErrorCode.COMMON_002)).when(teamService).assertActiveTeamExists(TEAM_ID);

        assertNotFound(() -> gate.assertVisible(AnnouncementScopeType.TEAM, TEAM_ID, VIEWER));
    }

    // ── 組織 ────────────────────────────────────────────────

    @Test
    @DisplayName("[判定順] ACTIVE かつ可視の組織は通す（assertActiveOrganizationExists → canView(ORGANIZATION) の順。チーム側は呼ばない）")
    void activeVisibleOrganizationPasses() {
        lenient().when(visibilityChecker.canView(ReferenceType.ORGANIZATION, ORG_ID, VIEWER)).thenReturn(true);

        assertThatCode(() -> gate.assertVisible(AnnouncementScopeType.ORGANIZATION, ORG_ID, VIEWER))
                .doesNotThrowAnyException();

        InOrder order = inOrder(organizationService, visibilityChecker);
        order.verify(organizationService).assertActiveOrganizationExists(ORG_ID);
        order.verify(visibilityChecker).canView(ReferenceType.ORGANIZATION, ORG_ID, VIEWER);
        verifyNoInteractions(teamService);
    }

    @Test
    @DisplayName("[PROVISIONED・論理削除・不在] 実在確認で拒否（ORG_001）された組織は COMMON_005 に畳み、canView を呼ばない（SYSTEM_ADMIN 相当でも）")
    void inactiveOrganizationIsNotFoundWithoutCanView() {
        lenient().when(visibilityChecker.canView(any(), any(), any())).thenReturn(true);
        doThrow(new BusinessException(OrgErrorCode.ORG_001))
                .when(organizationService).assertActiveOrganizationExists(ORG_ID);

        assertNotFound(() -> gate.assertVisible(AnnouncementScopeType.ORGANIZATION, ORG_ID, VIEWER));
        verify(visibilityChecker, never()).canView(any(), any(), any());
    }

    @Test
    @DisplayName("[アーカイブ・PRIVATE の非所属] 不可視の組織は COMMON_005")
    void invisibleOrganizationIsNotFound() {
        lenient().when(visibilityChecker.canView(ReferenceType.ORGANIZATION, ORG_ID, VIEWER)).thenReturn(false);

        assertNotFound(() -> gate.assertVisible(AnnouncementScopeType.ORGANIZATION, ORG_ID, VIEWER));
    }

    @Test
    @DisplayName("[fail-closed] 組織の実在確認・可視判定で起きた RuntimeException は COMMON_005（原因例外を保持する）")
    void organizationExceptionsAreNotFound() {
        IllegalStateException dbDown = new IllegalStateException("db down");
        doThrow(dbDown).when(organizationService).assertActiveOrganizationExists(ORG_ID);
        assertNotFound(() -> gate.assertVisible(AnnouncementScopeType.ORGANIZATION, ORG_ID, VIEWER))
                .hasCause(dbDown);

        IllegalStateException resolverDown = new IllegalStateException("resolver down");
        lenient().when(visibilityChecker.canView(ReferenceType.ORGANIZATION, 11L, VIEWER)).thenThrow(resolverDown);
        assertNotFound(() -> gate.assertVisible(AnnouncementScopeType.ORGANIZATION, 11L, VIEWER))
                .hasCause(resolverDown);
    }

    // ── 不正な入力 ──────────────────────────────────────────

    @Test
    @DisplayName("[fail-closed] スコープ種別 null・COMMITTEE、スコープ ID null は COMMON_005（何も呼ばない）")
    void malformedInputIsNotFound() {
        assertNotFound(() -> gate.assertVisible(null, TEAM_ID, VIEWER));
        assertNotFound(() -> gate.assertVisible(AnnouncementScopeType.COMMITTEE, TEAM_ID, VIEWER));
        assertNotFound(() -> gate.assertVisible(AnnouncementScopeType.TEAM, null, VIEWER));
        assertNotFound(() -> gate.assertVisible(AnnouncementScopeType.ORGANIZATION, null, VIEWER));
        verifyNoInteractions(teamService, organizationService, visibilityChecker);
    }

    // ── 設計 ────────────────────────────────────────────────

    @Test
    @DisplayName("[設計] 門には @Transactional を付けない（クラス・メソッドとも。取引の外で評価する）")
    void gateHasNoTransactional() {
        assertThat(AnnouncementScopeAccessGate.class.isAnnotationPresent(Transactional.class)).isFalse();
        assertThat(AnnouncementScopeAccessGate.class.isAnnotationPresent(
                jakarta.transaction.Transactional.class)).isFalse();
        assertThat(Arrays.stream(AnnouncementScopeAccessGate.class.getDeclaredMethods())
                .filter(m -> m.isAnnotationPresent(Transactional.class)
                        || m.isAnnotationPresent(jakarta.transaction.Transactional.class))
                .map(Method::getName)).isEmpty();
    }

    private static org.assertj.core.api.AbstractThrowableAssert<?, ? extends Throwable> assertNotFound(
            ThrowingCallable action) {
        var thrown = assertThatThrownBy(action).isInstanceOf(BusinessException.class);
        thrown.extracting(e -> ((BusinessException) e).getErrorCode()).isEqualTo(CommonErrorCode.COMMON_005);
        return thrown;
    }
}
