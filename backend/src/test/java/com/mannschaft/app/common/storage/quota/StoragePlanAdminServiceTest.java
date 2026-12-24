package com.mannschaft.app.common.storage.quota;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.service.AuditLogService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.storage.quota.dto.StoragePlanAdminResponse;
import com.mannschaft.app.common.storage.quota.dto.UpdateStoragePlanRequest;
import com.mannschaft.app.common.storage.quota.entity.StoragePlanEntity;
import com.mannschaft.app.common.storage.quota.repository.StoragePlanRepository;
import com.mannschaft.app.common.storage.quota.repository.StorageSubscriptionRepository;
import com.mannschaft.app.organization.service.OrganizationService;
import com.mannschaft.app.team.service.TeamService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

@ExtendWith(MockitoExtension.class)
@DisplayName("StoragePlanAdminService（CMP-261224-1648）")
class StoragePlanAdminServiceTest {

    @Mock private StoragePlanRepository planRepository;
    @Mock private StorageSubscriptionRepository subscriptionRepository;
    @Mock private TeamService teamService;
    @Mock private OrganizationService organizationService;
    @Mock private AuditLogService auditLogService;
    @Spy private ObjectMapper objectMapper = new ObjectMapper();
    @InjectMocks private StoragePlanAdminService service;

    private static StoragePlanEntity plan(Long maxBytes, BigDecimal perExtraGb) {
        return StoragePlanEntity.builder().id(1L).name("旧").scopeLevel("TEAM").includedBytes(100L)
                .maxBytes(maxBytes).priceMonthly(BigDecimal.TEN).pricePerExtraGb(perExtraGb)
                .isDefault(true).sortOrder((short) 1).build();
    }

    @Test
    @DisplayName("超過課金なしは上限も無料枠と同じにし、前後の値を監査に残す")
    void 上限と監査() {
        given(planRepository.findForUpdate(1L)).willReturn(Optional.of(plan(null, null)));

        StoragePlanAdminResponse response =
                service.updatePlan(1L, new UpdateStoragePlanRequest(" 新\"名 ", 50L, "旧", 100L), 9L);

        assertThat(response.name()).isEqualTo("新\"名");
        assertThat(response.maxBytes()).isEqualTo(50L);
        ArgumentCaptor<String> metadata = ArgumentCaptor.forClass(String.class);
        verify(auditLogService).record(eq("STORAGE_PLAN_UPDATED"), eq(9L), isNull(), isNull(), isNull(),
                isNull(), isNull(), isNull(), metadata.capture());
        assertThat(metadata.getValue()).isEqualTo("{\"planId\":1,\"previousName\":\"旧\",\"name\":\"新\\\"名\","
                + "\"previousIncludedBytes\":100,\"includedBytes\":50}");
    }

    @Test
    @DisplayName("超過課金ありで上限が無いプランは、上限なしのまま")
    void 上限なしは保つ() {
        given(planRepository.findForUpdate(1L)).willReturn(Optional.of(plan(null, BigDecimal.ONE)));

        assertThat(service.updatePlan(1L, new UpdateStoragePlanRequest("a", 50L, "旧", 100L), 9L).maxBytes()).isNull();
    }

    @Test
    @DisplayName("存在しないプランは PLAN_NOT_FOUND で、監査も残さない")
    void 不在() {
        given(planRepository.findForUpdate(2L)).willReturn(Optional.empty());

        assertThatThrownBy(() -> service.updatePlan(2L, new UpdateStoragePlanRequest("a", 1L, "旧", 100L), 9L))
                .isInstanceOfSatisfying(BusinessException.class, e ->
                        assertThat(e.getErrorCode()).isEqualTo(StorageQuotaErrorCode.PLAN_NOT_FOUND));
        verifyNoInteractions(auditLogService);
    }
}
