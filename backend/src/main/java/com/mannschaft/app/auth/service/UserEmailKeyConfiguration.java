package com.mannschaft.app.auth.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** メール専用の照合鍵を明示的に設定する。共有鍵へのフォールバックはしない。 */
@Configuration
public class UserEmailKeyConfiguration {
    @Bean
    public UserEmailKeySet userEmailKeySet(@Value("${mannschaft.encryption.key}") String encryptionKey,
            @Value("${mannschaft.user-email.lookup-key-id:}") String currentId,
            @Value("${mannschaft.user-email.lookup-key:}") String currentKey,
            @Value("${mannschaft.user-email.lookup-next-key-id:}") String nextId,
            @Value("${mannschaft.user-email.lookup-next-key:}") String nextKey) {
        UserEmailKeySet keys = UserEmailKeySet.fromBase64(encryptionKey, currentId, currentKey, nextId, nextKey);
        UserEmailKeySetHolder.set(keys);
        return keys;
    }
}
