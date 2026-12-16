package com.mannschaft.app.social.announcement;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.ScopeContentAccessGate;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * CMP-261124-0159 PR-W10（AC-0159-97）: 告知範囲テンプレート一覧（{@link AnnouncementRangeTemplateService#findAll}）の在籍確認を
 * 共通の門へ委ねることの単体テスト。TEAM の非公開チームの上限は門の真偽表（ScopeContentAccessGateTruthTableTest）と
 * Matrix IT（SocialScopeContentAccessMatrixIT）で検証する。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("CMP-261124-0159 PR-W10 告知範囲テンプレート一覧の共通の門（AC-0159-97）")
class AnnouncementRangeTemplateServiceScopeGateTest {

    @Mock private AnnouncementRangeTemplateRepository templateRepository;
    @Mock private AccessControlService accessControlService;
    @Mock private AnnouncementRangeTemplateAuthorizer authorizer;
    @Mock private ScopeContentAccessGate scopeContentAccessGate;

    @InjectMocks private AnnouncementRangeTemplateService service;

    private static final Long USER_ID = 7L;
    private static final Long SCOPE_ID = 70L;

    @Test
    @DisplayName("V-0159-97-2: TEAM・ORGANIZATION とも共通の門で判定し、在籍確認を直接呼ばない（組織は門が checkMembership と同一判定のため本戦役前と同一）")
    void チームも組織も共通の門で判定する() {
        given(templateRepository.findByScopeTypeAndScopeIdOrderByCreatedAtDesc(any(), any())).willReturn(List.of());

        assertThat(service.findAll("TEAM", SCOPE_ID, USER_ID)).isEmpty();
        assertThat(service.findAll("ORGANIZATION", SCOPE_ID, USER_ID)).isEmpty();

        verify(scopeContentAccessGate).checkScopeContentAccess(USER_ID, SCOPE_ID, "TEAM");
        verify(scopeContentAccessGate).checkScopeContentAccess(USER_ID, SCOPE_ID, "ORGANIZATION");
        verify(accessControlService, never()).checkMembership(any(), any(), any());
    }

    @Test
    @DisplayName("V-0159-97-2: 門が拒否したらテンプレートを読まずに部外者と同一の 403 COMMON_002")
    void 門の拒否ではテンプレートを読まない() {
        willThrow(new BusinessException(CommonErrorCode.COMMON_002))
                .given(scopeContentAccessGate).checkScopeContentAccess(USER_ID, SCOPE_ID, "TEAM");

        assertThatThrownBy(() -> service.findAll("TEAM", SCOPE_ID, USER_ID))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(CommonErrorCode.COMMON_002);
        verify(templateRepository, never()).findByScopeTypeAndScopeIdOrderByCreatedAtDesc(any(), any());
    }
}
