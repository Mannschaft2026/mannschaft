package com.mannschaft.app.webhook.service;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.webhook.repository.WebhookDeliveryLogRepository;
import com.mannschaft.app.webhook.repository.WebhookDeliveryQueueRepository;
import com.mannschaft.app.webhook.repository.WebhookEndpointRepository;
import com.mannschaft.app.webhook.repository.WebhookEndpointRepository.EndpointTarget;
import com.mannschaft.app.webhook.repository.WebhookEventSubscriptionRepository;
import com.mannschaft.app.webhook.repository.WebhookScopeLockRepository;
import com.mannschaft.app.webhook.service.WebhookEndpointService.CreateWebhookEndpointRequest;
import com.mannschaft.app.webhook.service.WebhookEndpointService.UpdateWebhookEndpointRequest;
import com.mannschaft.app.webhook.util.SsrfGuard;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.projection.SpelAwareProxyProjectionFactory;

import java.net.UnknownHostException;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * {@link WebhookEndpointService} の単体テスト。名前解決の失敗と順番待ちの時間切れを、DNS・DB に頼らず再現する。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("WebhookEndpointService: 宛先の名前解決の失敗と、作成の順番待ちの時間切れ")
class WebhookEndpointServiceTest {

    private static final String URL = "https://unknown.example.com/hook";

    @Mock
    private WebhookEndpointRepository endpointRepository;
    @Mock
    private WebhookEventSubscriptionRepository subscriptionRepository;
    @Mock
    private WebhookDeliveryLogRepository deliveryLogRepository;
    @Mock
    private WebhookDeliveryQueueRepository deliveryQueueRepository;
    @Mock
    private SsrfGuard ssrfGuard;
    @Mock
    private AccessControlService accessControlService;

    @Mock
    private WebhookScopeLockRepository scopeLockRepository;

    @InjectMocks
    private WebhookEndpointService service;

    @Test
    @DisplayName("作成は WEBHOOK_015 になり、保存しない")
    void 作成はWEBHOOK_015() throws Exception {
        willThrow(new UnknownHostException("unknown.example.com")).given(ssrfGuard).validate(URL);

        BusinessException ex = catchThrowableOfType(BusinessException.class,
                () -> service.createEndpoint(1L, new CreateWebhookEndpointRequest(
                        "TEAM", 10L, "名前", URL, null, null, List.of(), null)));

        assertThat(ex.getErrorCode().getCode()).isEqualTo("WEBHOOK_015");
        verify(endpointRepository, never()).save(any());
    }

    @Test
    @DisplayName("更新は WEBHOOK_015 になり、宛先の行をロックも書き換えもしない")
    void 更新はWEBHOOK_015() throws Exception {
        EndpointTarget target = new SpelAwareProxyProjectionFactory().createProjection(EndpointTarget.class,
                Map.of("scopeType", "TEAM", "scopeId", 10L, "url", "https://203.0.113.10/hook"));
        given(endpointRepository.findTargetById(5L)).willReturn(Optional.of(target));
        willThrow(new UnknownHostException("unknown.example.com")).given(ssrfGuard).validate(URL);

        BusinessException ex = catchThrowableOfType(BusinessException.class,
                () -> service.updateEndpoint(1L, 5L, new UpdateWebhookEndpointRequest(
                        null, URL, null, null, null, null, null)));

        assertThat(ex.getErrorCode().getCode()).isEqualTo("WEBHOOK_015");
        verify(endpointRepository, never()).findByIdForUpdate(any());
        verify(endpointRepository, never()).save(any());
    }

    @Test
    @DisplayName("作成の順番待ちが時間内に終わらなければ COMMON_003 になり、保存しない")
    void 順番待ちの時間切れはCOMMON_003() {
        given(scopeLockRepository.lockUntilTransactionEnds("TEAM", 10L)).willReturn(false);

        BusinessException ex = catchThrowableOfType(BusinessException.class,
                () -> service.createEndpoint(1L, new CreateWebhookEndpointRequest(
                        "TEAM", 10L, "名前", URL, null, null, List.of(), null)));

        assertThat(ex.getErrorCode().getCode()).isEqualTo("COMMON_003");
        verify(endpointRepository, never()).save(any());
    }
}
