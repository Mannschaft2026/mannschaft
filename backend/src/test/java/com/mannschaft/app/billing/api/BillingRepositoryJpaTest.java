package com.mannschaft.app.billing.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.support.test.UserEmailSliceConfiguration;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;

/** 請求リポジトリとトランザクション境界の試練で共有する H2 の構成。 */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@DataJpaTest(properties = {
        "spring.flyway.enabled=false",
        "spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.H2Dialect",
        "spring.jpa.hibernate.ddl-auto=create-drop"
})
@Import({UserEmailSliceConfiguration.class, BillingQuoteRepositoryAdapter.class,
        BillingReturnStateNonceRepositoryAdapter.class, BillingApiIdempotencyRepositoryAdapter.class,
        BillingRepositoryJpaTest.ObjectMapperConfig.class})
public @interface BillingRepositoryJpaTest {

    @TestConfiguration(proxyBeanMethods = false)
    class ObjectMapperConfig {
        @Bean
        ObjectMapper objectMapper() {
            return new ObjectMapper();
        }
    }
}
