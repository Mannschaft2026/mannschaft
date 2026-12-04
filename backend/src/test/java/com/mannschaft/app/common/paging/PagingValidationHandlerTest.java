package com.mannschaft.app.common.paging;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.ErrorResponse;
import com.mannschaft.app.common.GlobalExceptionHandler;
import com.mannschaft.app.errorreport.ErrorReportSeverity;
import com.mannschaft.app.errorreport.service.ErrorReportNotifier;
import com.mannschaft.app.errorreport.service.ErrorReportService;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.i18n.LocaleContextHolder;
import org.springframework.context.support.ResourceBundleMessageSource;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.List;
import java.util.Locale;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * CMP-261204-1815 AC-9（ハンドラ単体）: {@link PageRequests} の入力エラーは
 * {@link GlobalExceptionHandler#handleBusinessException} で 400 になり、error_reports へ記録しない。
 * 陽性対照として、是正前と同じ生の {@link PageRequest#of(int, int)} の例外は 500 で記録されることも確かめる
 * （「記録されない」がモックの配線切れによる見かけの緑でないことの裏付け）。
 */
@DisplayName("ページング入力エラーのハンドラ応答と error_reports 非記録（AC-9 単体）")
class PagingValidationHandlerTest {

    private ErrorReportService service;
    private ErrorReportNotifier notifier;

    @BeforeEach
    void ja() {
        LocaleContextHolder.setLocale(Locale.JAPANESE);
    }

    @AfterEach
    void reset() {
        LocaleContextHolder.resetLocaleContext();
    }

    @SuppressWarnings("unchecked")
    private GlobalExceptionHandler newHandler() {
        service = mock(ErrorReportService.class);
        notifier = mock(ErrorReportNotifier.class);
        ObjectProvider<ErrorReportService> serviceProvider = mock(ObjectProvider.class);
        ObjectProvider<ErrorReportNotifier> notifierProvider = mock(ObjectProvider.class);
        lenient().when(serviceProvider.getIfAvailable()).thenReturn(service);
        lenient().when(notifierProvider.getIfAvailable()).thenReturn(notifier);
        ResourceBundleMessageSource messageSource = new ResourceBundleMessageSource();
        messageSource.setBasename("messages");
        messageSource.setDefaultEncoding("UTF-8");
        return new GlobalExceptionHandler(messageSource, serviceProvider, notifierProvider);
    }

    @Test
    @DisplayName("page/size/limit/cursor/桁あふれの入力エラーは 400 COMMON_001 で、記録・通知は呼ばれない")
    void ページング入力エラー_400で記録も通知もされない() {
        List<Supplier<Object>> invalidCalls = List.of(
                () -> PageRequests.of(-1, 20),
                () -> PageRequests.of(0, 0),
                () -> PageRequests.of(Integer.MAX_VALUE, 20),
                () -> PageRequests.limit(0, 20, 50),
                () -> PageRequests.cursorId("abc"));
        for (Supplier<Object> call : invalidCalls) {
            GlobalExceptionHandler handler = newHandler();

            Throwable thrown = catchThrowable(call::get);
            assertThat(thrown).isInstanceOf(BusinessException.class);

            ResponseEntity<ErrorResponse> resp =
                    handler.handleBusinessException((BusinessException) thrown, mock(HttpServletRequest.class));
            assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(resp.getBody()).isNotNull();
            assertThat(resp.getBody().getError().getCode()).isEqualTo("COMMON_001");
            assertThat(resp.getBody().getError().getFieldErrors()).hasSize(1);
            verifyNoInteractions(service, notifier);
        }
    }

    @Test
    @DisplayName("陽性対照: 是正前と同じ生の PageRequest.of(-1, 20) の例外は 500 で error_reports へ記録される")
    void 陽性対照_5xxの例外は記録が呼ばれる() {
        GlobalExceptionHandler handler = newHandler();
        HttpServletRequest request = mock(HttpServletRequest.class);
        Throwable raw = catchThrowable(() -> PageRequest.of(-1, 20));
        assertThat(raw).isInstanceOf(IllegalArgumentException.class);

        ResponseEntity<ErrorResponse> resp = handler.handleUnexpectedException((Exception) raw, request);

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        verify(service).recordBackendException(eq(raw), eq(request), any(ErrorReportSeverity.class));
    }
}
