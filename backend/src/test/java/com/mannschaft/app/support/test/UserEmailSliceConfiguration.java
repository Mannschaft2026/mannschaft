package com.mannschaft.app.support.test;

import com.mannschaft.app.auth.service.UserEmailLookup;
import com.mannschaft.app.auth.service.UserEmailRotationState;
import org.mockito.Mockito;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;

/** メールを使わない H2 JPA slice で、MySQL 専用照合を実行しないための依存。 */
@TestConfiguration(proxyBeanMethods = false)
public class UserEmailSliceConfiguration {
    @Bean
    UserEmailLookup userEmailLookup() {
        return Mockito.mock(UserEmailLookup.class);
    }

    @Bean
    UserEmailRotationState userEmailRotationState() {
        return Mockito.mock(UserEmailRotationState.class);
    }
}
