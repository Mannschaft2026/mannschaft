package com.mannschaft.app.publicview.service;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.organization.repository.OrganizationRepository;
import com.mannschaft.app.publicview.dto.NameDisclosureChangeLogResponse;
import com.mannschaft.app.publicview.entity.OrganizationNameDisclosureChangeLogEntity;
import com.mannschaft.app.publicview.entity.TeamNameDisclosureChangeLogEntity;
import com.mannschaft.app.publicview.enums.NameDisclosureMode;
import com.mannschaft.app.publicview.repository.OrganizationNameDisclosureChangeLogRepository;
import com.mannschaft.app.publicview.repository.TeamNameDisclosureChangeLogRepository;
import com.mannschaft.app.team.repository.TeamRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.verify;

/**
 * 名義切替履歴の取得（CMP-261217-1530）。変更者が退会して強匿名化されると {@code changed_by} は NULL になる。
 * その行を含む履歴が、例外にならず {@code changedBy = null} のまま返ることを確かめる。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("SupporterNameDisclosureService 履歴（退会者の changedBy=null）単体テスト")
class SupporterNameDisclosureServiceHistoryTest {

    @Mock
    private TeamRepository teamRepository;
    @Mock
    private OrganizationRepository organizationRepository;
    @Mock
    private TeamNameDisclosureChangeLogRepository teamChangeLogRepository;
    @Mock
    private OrganizationNameDisclosureChangeLogRepository orgChangeLogRepository;
    @Mock
    private ApplicationEventPublisher eventPublisher;
    @Mock
    private AccessControlService accessControlService;

    @InjectMocks
    private SupporterNameDisclosureService service;

    private static final Long SCOPE_ID = 100L;
    private static final Long OPERATOR_ID = 9L;
    private static final LocalDateTime AT = LocalDateTime.of(2026, 1, 2, 3, 4, 5);

    @Test
    @DisplayName("チーム履歴: 匿名化済み（changed_by NULL）の行は changedBy=null、在籍者の行は ID のまま返る")
    void チーム履歴_匿名化済みはnull() {
        // SYSTEM_ADMIN ではなく、対象スコープの ADMIN/DEPUTY_ADMIN として認可を通す（checkAdminOrAbove が例外を投げない）
        given(accessControlService.isSystemAdmin(OPERATOR_ID)).willReturn(false);
        given(teamChangeLogRepository.findByTeamIdOrderByChangedAtDesc(SCOPE_ID)).willReturn(List.of(
                TeamNameDisclosureChangeLogEntity.builder().teamId(SCOPE_ID).changedBy(null)
                        .oldMode(NameDisclosureMode.DISPLAY_NAME).newMode(NameDisclosureMode.REAL_NAME)
                        .confirmed(true).changedAt(AT).build(),
                TeamNameDisclosureChangeLogEntity.builder().teamId(SCOPE_ID).changedBy(77L)
                        .oldMode(NameDisclosureMode.REAL_NAME).newMode(NameDisclosureMode.DISPLAY_NAME)
                        .confirmed(false).changedAt(AT).build()));

        List<NameDisclosureChangeLogResponse> result = service.getTeamChangeHistory(SCOPE_ID, OPERATOR_ID);

        assertThat(result).extracting(NameDisclosureChangeLogResponse::changedBy).containsExactly(null, 77L);
        verify(accessControlService).checkAdminOrAbove(OPERATOR_ID, SCOPE_ID, "TEAM");
    }

    @Test
    @DisplayName("組織履歴: 匿名化済み（changed_by NULL）の行は changedBy=null、在籍者の行は ID のまま返る")
    void 組織履歴_匿名化済みはnull() {
        // SYSTEM_ADMIN ではなく、対象スコープの ADMIN/DEPUTY_ADMIN として認可を通す（checkAdminOrAbove が例外を投げない）
        given(accessControlService.isSystemAdmin(OPERATOR_ID)).willReturn(false);
        given(orgChangeLogRepository.findByOrganizationIdOrderByChangedAtDesc(SCOPE_ID)).willReturn(List.of(
                OrganizationNameDisclosureChangeLogEntity.builder().organizationId(SCOPE_ID).changedBy(null)
                        .oldMode(NameDisclosureMode.DISPLAY_NAME).newMode(NameDisclosureMode.REAL_NAME)
                        .confirmed(true).changedAt(AT).build(),
                OrganizationNameDisclosureChangeLogEntity.builder().organizationId(SCOPE_ID).changedBy(78L)
                        .oldMode(NameDisclosureMode.REAL_NAME).newMode(NameDisclosureMode.DISPLAY_NAME)
                        .confirmed(false).changedAt(AT).build()));

        List<NameDisclosureChangeLogResponse> result = service.getOrganizationChangeHistory(SCOPE_ID, OPERATOR_ID);

        assertThat(result).extracting(NameDisclosureChangeLogResponse::changedBy).containsExactly(null, 78L);
        verify(accessControlService).checkAdminOrAbove(OPERATOR_ID, SCOPE_ID, "ORGANIZATION");
    }
}
