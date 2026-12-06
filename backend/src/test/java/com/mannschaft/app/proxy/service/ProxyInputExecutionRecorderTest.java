package com.mannschaft.app.proxy.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.service.AuditLogService;
import com.mannschaft.app.proxy.ProxyAuditEventTypes;
import com.mannschaft.app.proxy.ProxyInputContext;
import com.mannschaft.app.proxy.service.ProxyInputRecordWriter.ProxyInputRecordCommand;
import com.mannschaft.app.proxy.service.ProxyInputRecordWriter.ProxyInputRecordResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * {@link ProxyInputExecutionRecorder} の単体テスト（CMP-261124-2329・F14.1 PROXY_INPUT_EXECUTED）。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("ProxyInputExecutionRecorder 単体テスト")
class ProxyInputExecutionRecorderTest {

    @Mock
    private ProxyInputRecordWriter writer;

    @Mock
    private AuditLogService auditLogService;

    private final ObjectMapper objectMapper = new ObjectMapper();
    private ProxyInputContext context;
    private ProxyInputExecutionRecorder recorder;

    @BeforeEach
    void setUp() {
        context = new ProxyInputContext();
        recorder = new ProxyInputExecutionRecorder(context, writer, auditLogService, objectMapper);
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken("200", null, List.of()));
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @Test
    @DisplayName("代理記録を保存し、PROXY_INPUT_EXECUTED を source=PROXY_INPUT_RECORD・source_id=記録IDつきで監査に残す")
    void 記録と監査() throws Exception {
        context.activate(100L, 3L, "PAPER_FORM", "cabinet-A", Set.of(), 500L);
        given(writer.record(any())).willReturn(new ProxyInputRecordResult(9L, true));

        Long recordId = recorder.recordExecution("PARKING_APPLICATION", "PARKING_SUBLEASE_APPLICATION", 77L, 40L);

        assertThat(recordId).isEqualTo(9L);
        ArgumentCaptor<ProxyInputRecordCommand> command = ArgumentCaptor.forClass(ProxyInputRecordCommand.class);
        verify(writer).record(command.capture());
        assertThat(command.getValue()).isEqualTo(new ProxyInputRecordCommand(
                3L, 100L, 200L, "PARKING_APPLICATION", "PARKING_SUBLEASE_APPLICATION", 77L, "PAPER_FORM", "cabinet-A"));

        ArgumentCaptor<String> metadata = ArgumentCaptor.forClass(String.class);
        verify(auditLogService).recordSync(eq(ProxyAuditEventTypes.PROXY_INPUT_EXECUTED), eq(200L), eq(100L),
                eq(40L), eq(500L), eq(null), eq(null), eq(null), metadata.capture());
        JsonNode json = objectMapper.readTree(metadata.getValue());
        assertThat(json.path("source").asText()).isEqualTo("PROXY_INPUT_RECORD");
        assertThat(json.path("source_id").asLong()).isEqualTo(9L);
        assertThat(json.path("target_entity_type").asText()).isEqualTo("PARKING_SUBLEASE_APPLICATION");
        assertThat(json.path("target_entity_id").asLong()).isEqualTo(77L);
        assertThat(json.path("proxy_input_consent_id").asLong()).isEqualTo(3L);
    }

    @Test
    @DisplayName("既存の代理記録を再利用したとき（冪等）は監査を二重に残さない")
    void 冪等の再利用は監査なし() {
        context.activate(100L, 3L, "PAPER_FORM", "cabinet-A", Set.of(), 500L);
        given(writer.record(any())).willReturn(new ProxyInputRecordResult(9L, false));

        assertThat(recorder.recordExecution("PARKING_APPLICATION", "PARKING_SUBLEASE_APPLICATION", 77L, null))
                .isEqualTo(9L);

        verify(auditLogService, never()).recordSync(anyString(), any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("代理記録の保存失敗は例外で返し、監査も残さない（呼び出し元が業務行を補償する）")
    void 保存失敗は例外() {
        context.activate(100L, 3L, "PAPER_FORM", "cabinet-A", Set.of(), 500L);
        IllegalStateException failure = new IllegalStateException("db down");
        given(writer.record(any())).willThrow(failure);

        assertThatThrownBy(() -> recorder.recordExecution("PARKING_APPLICATION", "PARKING_SUBLEASE_APPLICATION", 77L, null))
                .isSameAs(failure);
        verifyNoInteractions(auditLogService);
    }

    @Test
    @DisplayName("代理入力モードでなければ IllegalStateException（呼び出し側の分岐漏れを黙認しない）")
    void 代理入力でなければ例外() {
        assertThatThrownBy(() -> recorder.recordExecution("PARKING_APPLICATION", "PARKING_SUBLEASE_APPLICATION", 77L, null))
                .isInstanceOf(IllegalStateException.class);
        verifyNoInteractions(writer, auditLogService);
    }
}
