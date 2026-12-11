package com.mannschaft.app.corkboard.service;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.MembersOnlyTeamQuery;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.corkboard.entity.CorkboardEntity;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.BDDMockito.given;

/**
 * CMP-261124-0159 PR-SA 回帰: 非公開チームにサポーター在籍の SYSTEM_ADMIN は、ALL_MEMBERS ボードの編集資格を従来どおり持たない
 * （閲覧者本人の読み取り用の SYSTEM_ADMIN 免除（区分 (a)）を編集の資格へ広げない。F00 §20.2 規則 6）。
 * 実物の共通の門を {@link AccessControlService} のモックの上で動かす。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("CMP-261124-0159 PR-SA: コルクボードの編集資格に SYSTEM_ADMIN の上限免除を広げない")
class CorkboardEditSystemAdminCapTest {

    private static final Long TEAM_ID = 10L;
    private static final Long USER = 7L;

    @Mock private AccessControlService accessControlService;
    @Mock private MembersOnlyTeamQuery membersOnlyTeamQuery;

    @Test
    @DisplayName("ALL_MEMBERS ボード: サポーター在籍の SYSTEM_ADMIN は編集できず部外者と同一の CORKBOARD_001、閲覧は従来どおり")
    void サポーター在籍のSYSTEM_ADMINは編集できない() {
        ScopeContentAccessGate gate = new ScopeContentAccessGate(accessControlService, membersOnlyTeamQuery);
        CorkboardPermissionService service = new CorkboardPermissionService(accessControlService, gate);
        given(membersOnlyTeamQuery.findMembersOnlyTeamIds(anyCollection())).willReturn(Set.of(TEAM_ID));
        given(accessControlService.isMember(USER, TEAM_ID, "TEAM")).willReturn(true);
        given(accessControlService.isRegularMemberOrAbove(USER, TEAM_ID, "TEAM")).willReturn(false);
        given(accessControlService.isAdminOrAbove(USER, TEAM_ID, "TEAM")).willReturn(false);
        given(accessControlService.isSystemAdmin(USER)).willReturn(true);
        CorkboardEntity board = CorkboardEntity.builder()
                .scopeType("TEAM").scopeId(TEAM_ID).editPolicy("ALL_MEMBERS").name("チームボード").build();

        assertThatThrownBy(() -> service.checkEditPermission(board, USER))
                .isInstanceOf(BusinessException.class)
                .satisfies(e -> assertThat(((BusinessException) e).getErrorCode().getCode()).isEqualTo("CORKBOARD_001"));
        assertThat(service.canEdit(board, USER)).isFalse();
        // 閲覧者本人の読み取り（区分 (a)）は従来どおり許可（checkMembership を通過していた）
        assertThat(gate.canAccessScopeContent(USER, TEAM_ID, "TEAM")).isTrue();
    }
}
