package com.mannschaft.app.circulation.service;

import com.mannschaft.app.circulation.dto.AttachmentResponse;
import com.mannschaft.app.circulation.dto.CreateAttachmentRequest;
import com.mannschaft.app.common.storage.R2StorageService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.transaction.TransactionSystemException;

import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * 登録のコミットの成否が分からなくなったときの後始末の単体テスト（CMP-261227-0758）。
 * DB を実際に使う流れと競合は IT で確かめる。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("CirculationAttachmentRegistrationService 単体テスト")
class CirculationAttachmentRegistrationServiceTest {

    private static final Long DOCUMENT_ID = 100L;
    private static final Long USER_ID = 10L;
    private static final String TEMPORARY_KEY = "tmp/circulation/TEAM/1/100/uuid";
    private static final CreateAttachmentRequest REQUEST =
            new CreateAttachmentRequest(TEMPORARY_KEY, "f.pdf", 1024L, "application/pdf");

    @Mock private CirculationAttachmentRegistrar registrar;
    @Mock private R2StorageService r2StorageService;
    @InjectMocks private CirculationAttachmentRegistrationService service;

    private final AtomicReference<String> copiedKey = new AtomicReference<>();
    private final TransactionSystemException commitFailure = new TransactionSystemException("応答が失われた");

    @BeforeEach
    void setUp() {
        given(registrar.preflight(DOCUMENT_ID, USER_ID, REQUEST)).willReturn(Optional.empty());
        given(r2StorageService.objectExists(TEMPORARY_KEY)).willReturn(true);
        given(r2StorageService.getObjectSize(anyString())).willReturn(1024L);
        willAnswer(inv -> {
            copiedKey.set(inv.getArgument(1));
            return null;
        }).given(r2StorageService).copyObject(eq(TEMPORARY_KEY), anyString());
        given(registrar.register(eq(DOCUMENT_ID), eq(USER_ID), anyString(), any())).willThrow(commitFailure);
    }

    @Test
    @DisplayName("コミットの応答だけが失われて登録は確定していたら、実体を消さずに成功を返す")
    void 確定していたら成功を返す() {
        given(registrar.findSettledRegistration(eq(DOCUMENT_ID), anyString())).willAnswer(inv -> Optional.of(
                new AttachmentResponse(1L, DOCUMENT_ID, copiedKey.get(), "f.pdf", 1024L, "application/pdf", null)));

        assertThat(service.register(DOCUMENT_ID, USER_ID, REQUEST).getFileKey()).isEqualTo(copiedKey.get());
        verify(r2StorageService, never()).delete(copiedKey.get());
        verify(r2StorageService).delete(TEMPORARY_KEY);
    }

    @Test
    @DisplayName("登録されていないと確かめられたら、自分のコピー先を消して元の失敗を返す")
    void 確定していなければ消す() {
        given(registrar.findSettledRegistration(eq(DOCUMENT_ID), anyString())).willReturn(Optional.empty());

        assertThatThrownBy(() -> service.register(DOCUMENT_ID, USER_ID, REQUEST)).isSameAs(commitFailure);
        verify(r2StorageService).delete(copiedKey.get());
        verify(r2StorageService, never()).delete(TEMPORARY_KEY);
    }

    @Test
    @DisplayName("成否を確かめられなければ、何も消さずに元の失敗を返す")
    void 確かめられなければ消さない() {
        given(registrar.findSettledRegistration(eq(DOCUMENT_ID), anyString()))
                .willThrow(new PessimisticLockingFailureException("ロック待ちの時間切れ"));

        assertThatThrownBy(() -> service.register(DOCUMENT_ID, USER_ID, REQUEST)).isSameAs(commitFailure);
        verify(r2StorageService, never()).delete(anyString());
    }
}
