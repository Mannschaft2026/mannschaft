package com.mannschaft.app.property.event;

import com.mannschaft.app.auth.service.AuditLogService;
import com.mannschaft.app.incident.entity.IncidentEntity;
import com.mannschaft.app.incident.event.IncidentStatusChangedEvent;
import com.mannschaft.app.incident.repository.IncidentRepository;
import com.mannschaft.app.incident.service.IncidentSnapshotQueryService;
import com.mannschaft.app.property.repository.PropertyWorkPackageRepository;
import com.mannschaft.app.property.service.PropertyWorkPackageService;
import com.mannschaft.app.property.service.VendorService;
import com.mannschaft.app.timeline.service.TimelinePostService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.verify;

@ExtendWith(MockitoExtension.class)
@DisplayName("PropertyWorkPackageEventListener（自動生成の失敗の扱い）")
class PropertyWorkPackageEventListenerTest {

    @Mock
    private PropertyWorkPackageRepository packageRepository;
    @Mock
    private VendorService vendorService;
    @Mock
    private TimelinePostService timelinePostService;
    @Mock
    private IncidentRepository incidentRepository;
    @Mock
    private AuditLogService auditLogService;

    @ParameterizedTest
    @CsvSource({"TEAM,5,", "ORGANIZATION,,5"})
    @DisplayName("タイムライン投稿の失敗は発行元へ伝わらず、スコープ付きで監査ログに残る")
    void タイムライン投稿の失敗(String scopeType, Long teamId, Long organizationId) {
        given(incidentRepository.findByIdAndDeletedAtIsNull(33L)).willReturn(Optional.of(IncidentEntity.builder()
                .scopeType(scopeType).scopeId(5L).title("水漏れ").description("漏水")
                .status("CONFIRMED").priority("HIGH").reportedBy(7L).build()));
        given(packageRepository.save(any())).willAnswer(inv -> inv.getArgument(0));
        given(timelinePostService.createSystemPost(any(), any())).willThrow(new IllegalStateException("投稿失敗"));
        PropertyWorkPackageEventListener listener = new PropertyWorkPackageEventListener(
                new PropertyWorkPackageService(packageRepository, vendorService, new ObjectMapper(), timelinePostService),
                new IncidentSnapshotQueryService(incidentRepository), auditLogService);

        assertThatCode(() -> listener.onIncidentStatusChanged(new IncidentStatusChangedEvent(
                33L, scopeType, 5L, "RESOLVED", "CONFIRMED", 7L))).doesNotThrowAnyException();

        verify(auditLogService).record("PROPERTY_HISTORY_AUTO_CREATE_FAILED", 7L, null, teamId, organizationId,
                null, null, null, "{\"incident_id\":33,\"exception\":\"IllegalStateException\"}");
    }
}
