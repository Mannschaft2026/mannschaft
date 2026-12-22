package com.mannschaft.app.auth.service;

import java.time.Duration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;

/** 全購入元で同じ短命な支払承認ストアを使う。 */
@Configuration
public class PaymentApprovalConfiguration {
    @Bean
    PaymentApprovalStore paymentApprovalStore(StringRedisTemplate redis) {
        return new PaymentApprovalStore(redis, Duration.ofMinutes(5));
    }
}
