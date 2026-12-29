package com.mannschaft.app.webhook.service;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.NameResolverService;
import com.mannschaft.app.common.ratelimit.ValkeyRateLimiter;
import com.mannschaft.app.webhook.WebhookDeliveryFormat;
import com.mannschaft.app.webhook.repository.WebhookEndpointRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.time.Clock;

/** 送信 Webhook のテスト送信。 */
@Service
@RequiredArgsConstructor
public class WebhookTestSendService {

    private final WebhookEndpointRepository endpointRepository;
    private final AccessControlService accessControlService;
    private final NameResolverService nameResolverService;
    private final WebhookPayloadFactory payloadFactory;
    private final WebhookSender sender;
    private final ValkeyRateLimiter rateLimiter;
    private final Clock clock;

    public record WebhookTestSendResponse(
            boolean success,
            Integer statusCode,
            WebhookDeliveryFailure failureReason,
            WebhookDeliveryFormat deliveryFormat
    ) {}

    public WebhookTestSendResponse send(Long actorUserId, Long endpointId) {
        throw new UnsupportedOperationException();
    }
}
