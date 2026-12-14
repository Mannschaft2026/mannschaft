package com.mannschaft.app.receipt.service;

import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.service.UserRowLockService;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.receipt.ReceiptScopeType;
import com.mannschaft.app.receipt.dto.ManualIssueReceiptRequest;
import com.mannschaft.app.receipt.dto.ReceiptResponse;
import com.mannschaft.app.receipt.entity.ReceiptIssuerSettingsEntity;
import com.mannschaft.app.receipt.entity.ReceiptManualRequestEntity;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.receipt.entity.ReceiptRecipientDefaultsEntity;
import com.mannschaft.app.receipt.repository.ReceiptIssuerSettingsRepository;
import com.mannschaft.app.receipt.repository.ReceiptManualRequestRepository;
import com.mannschaft.app.receipt.repository.ReceiptRecipientDefaultsRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import java.math.BigDecimal;
import java.util.Optional;
import java.util.UUID;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class ReceiptManualIssueServiceTest {
    @Mock AccessControlService access;
    @Mock UserRowLockService users;
    @org.mockito.Spy com.fasterxml.jackson.databind.ObjectMapper objectMapper = new com.fasterxml.jackson.databind.ObjectMapper();
    @org.mockito.Spy com.mannschaft.app.common.EncryptionService encryption = new com.mannschaft.app.common.EncryptionService(new byte[32], new byte[32]);
    @Mock ReceiptRecipientDefaultsService eligibility;
    @Mock ReceiptIssuerSettingsRepository issuerSettings;
    @Mock ReceiptManualRequestRepository requests;
    @Mock ReceiptRecipientDefaultsRepository defaults;
    @Mock ReceiptService receipts;
    @Mock ReceiptManagementReadFacade readFacade;
    @InjectMocks ReceiptManualIssueTransaction service;

    @Test void 確定した空欄を記憶する() {
        var type = ReceiptScopeType.TEAM;
        var request = new ManualIssueReceiptRequest(UUID.randomUUID(), 2L, "受領者", "", "", "会費", BigDecimal.TEN);
        when(issuerSettings.findByScopeTypeAndScopeIdForUpdate(type, 3L)).thenReturn(Optional.of(mock(ReceiptIssuerSettingsEntity.class)));
        when(receipts.createManualReceipt(eq(type), eq(3L), eq(1L), any(), any(), any())).thenReturn(ReceiptResponse.builder().id(4L).recipientName("受領者").build());
        service.issue(type, 3L, 1L, request, "受領者", "digest");
        var captured = ArgumentCaptor.forClass(ReceiptRecipientDefaultsEntity.class);
        verify(defaults).save(captured.capture());
        assertThat(captured.getValue().getRecipientPostalCode()).isEmpty();
        assertThat(captured.getValue().getRecipientAddress()).isEmpty();
        verify(requests).save(any());
    }
    @Test void 同じ要求IDで異なる内容は拒否する() {
        var type = ReceiptScopeType.TEAM;
        var id = UUID.randomUUID();
        var request = new ManualIssueReceiptRequest(id, 2L, "別の宛名", "", "", "会費", BigDecimal.TEN);
        when(issuerSettings.findByScopeTypeAndScopeIdForUpdate(type, 3L)).thenReturn(Optional.of(mock(ReceiptIssuerSettingsEntity.class)));
        when(requests.findByScopeTypeAndScopeIdAndRequestId(type, 3L, id.toString()))
                .thenReturn(Optional.of(ReceiptManualRequestEntity.builder().recipientUserId(2L).requestDigest("異なる内容").receiptId(4L).build()));
        assertThatThrownBy(() -> service.issue(type, 3L, 1L, request, "受領者", "digest")).isInstanceOf(BusinessException.class);
        verifyNoInteractions(receipts, defaults);
    }

    @Test void 同じ要求の再送は既存領収書を返す() {
        var type = ReceiptScopeType.TEAM;
        var id = UUID.randomUUID();
        var request = new ManualIssueReceiptRequest(id, 2L, "受領者", "", "", "会費", BigDecimal.TEN);
        var existing = ReceiptResponse.builder().id(4L).build();
        when(issuerSettings.findByScopeTypeAndScopeIdForUpdate(type, 3L)).thenReturn(Optional.of(mock(ReceiptIssuerSettingsEntity.class)));
        when(requests.findByScopeTypeAndScopeIdAndRequestId(type, 3L, id.toString()))
                .thenReturn(Optional.of(ReceiptManualRequestEntity.builder().recipientUserId(2L).requestDigest("digest").receiptId(4L).build()));
        when(receipts.getReceipt(type, 3L, 4L)).thenReturn(existing);
        assertThat(service.issue(type, 3L, 1L, request, "受領者", "digest")).isSameAs(existing);
        verifyNoInteractions(defaults);
        verify(receipts, never()).createManualReceipt(any(), anyLong(), anyLong(), any(), anyString(), any());
    }

}
