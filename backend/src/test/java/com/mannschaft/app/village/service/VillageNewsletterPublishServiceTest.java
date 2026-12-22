package com.mannschaft.app.village.service;

import com.mannschaft.app.auth.service.AuditLogService;
import com.mannschaft.app.village.entity.VillageNewsletterIssueEntity;
import com.mannschaft.app.village.entity.enums.VillageNewsletterFrequency;
import com.mannschaft.app.village.entity.enums.VillageNewsletterIssueStatus;
import com.mannschaft.app.village.entity.enums.VillageNewsletterIssueType;
import com.mannschaft.app.village.entity.enums.VillageNewsletterVisibility;
import com.mannschaft.app.village.repository.VillageNewsletterIssueRepository;
import com.mannschaft.app.village.repository.VillageNewsletterSendLogRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDateTime;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * {@link VillageNewsletterPublishService#cancelIssue} の単体テスト（陣 A2b・再開時の下限）。
 *
 * <p>配信しない FROZEN 号が CANCELED に遷移して永続化され、送信ログ・監査は作られないことを固定する。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("VillageNewsletterPublishService#cancelIssue 単体テスト")
class VillageNewsletterPublishServiceTest {

    @Mock private VillageNewsletterIssueRepository issueRepository;
    @Mock private VillageNewsletterSendLogRepository sendLogRepository;
    @Mock private AuditLogService auditLogService;

    private static final UUID ISSUE_ID = UUID.fromString("01956c00-0000-7000-8000-000000000e02");

    @InjectMocks
    private VillageNewsletterPublishService service;

    private VillageNewsletterIssueEntity issue(VillageNewsletterIssueStatus status) {
        VillageNewsletterIssueEntity issue = VillageNewsletterIssueEntity.builder()
                .villageId(UUID.fromString("01956c00-0000-7000-8000-000000000e01"))
                .newsletterId(UUID.fromString("01956c00-0000-7000-8000-000000000e03"))
                .frequency(VillageNewsletterFrequency.WEEKLY)
                .issueType(VillageNewsletterIssueType.REGULAR)
                .status(status)
                .title("村だより")
                .visibility(VillageNewsletterVisibility.VILLAGE_MEMBERS)
                .periodStart(LocalDateTime.of(2026, 6, 8, 0, 0))
                .periodEnd(LocalDateTime.of(2026, 6, 15, 0, 0))
                .scheduledPublishAt(LocalDateTime.of(2026, 6, 19, 18, 0))
                .digestPostCount(1)
                .build();
        issue.setId(ISSUE_ID);
        return issue;
    }

    @Test
    @DisplayName("FROZEN 号は CANCELED になって保存され、送信ログも監査も作られない")
    void FROZEN号がCANCELEDで永続化される() {
        VillageNewsletterIssueEntity issue = issue(VillageNewsletterIssueStatus.FROZEN);
        given(issueRepository.findById(ISSUE_ID)).willReturn(Optional.of(issue));

        assertThat(service.cancelIssue(ISSUE_ID)).isTrue();

        ArgumentCaptor<VillageNewsletterIssueEntity> captor =
                ArgumentCaptor.forClass(VillageNewsletterIssueEntity.class);
        verify(issueRepository).save(captor.capture());
        assertThat(captor.getValue().getStatus()).isEqualTo(VillageNewsletterIssueStatus.CANCELED);
        verify(sendLogRepository, never()).save(any());
        verify(auditLogService, never()).record(any(), any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("既に PUBLISHED の号は取り消さず false（配信済みを巻き戻さない）")
    void 公開済みは取り消さない() {
        VillageNewsletterIssueEntity issue = issue(VillageNewsletterIssueStatus.PUBLISHED);
        given(issueRepository.findById(ISSUE_ID)).willReturn(Optional.of(issue));

        assertThat(service.cancelIssue(ISSUE_ID)).isFalse();

        assertThat(issue.getStatus()).isEqualTo(VillageNewsletterIssueStatus.PUBLISHED);
        verify(issueRepository, never()).save(any());
    }
}
