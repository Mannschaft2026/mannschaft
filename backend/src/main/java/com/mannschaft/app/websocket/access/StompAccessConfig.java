package com.mannschaft.app.websocket.access;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.websocket.WebSocketNodeIdProvider;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;

/**
 * WebSocket の受信資格の失効（世代番号・既存購読の再認可）の構成（CMP-261124-0159 PR-WS・F00 §20.5.5）。
 *
 * <p>relay 無効（{@code mannschaft.websocket.relay.enabled} が無いか false。単一ノード）はノード内の世代番号だけを使う。
 * relay 有効（複数ノード）は世代番号を Valkey に置き、既存購読の再認可を Valkey Pub/Sub で他ノードへ配る。</p>
 */
@Configuration
public class StompAccessConfig {

    private static final String RELAY_PROPERTY_PREFIX = "mannschaft.websocket.relay";

    @Bean
    @ConditionalOnProperty(prefix = RELAY_PROPERTY_PREFIX, name = "enabled", havingValue = "false", matchIfMissing = true)
    public StompAccessGenerationStore localStompAccessGenerationStore() {
        return new LocalStompAccessGenerationStore();
    }

    @Bean
    @ConditionalOnProperty(prefix = RELAY_PROPERTY_PREFIX, name = "enabled", havingValue = "true")
    public ValkeyStompAccessGenerationStore valkeyStompAccessGenerationStore(StringRedisTemplate stringRedisTemplate) {
        return new ValkeyStompAccessGenerationStore(stringRedisTemplate);
    }

    /** 期限切れの失効処理中の印の定期回収（relay 有効時だけ）。 */
    @Bean
    @ConditionalOnProperty(prefix = RELAY_PROPERTY_PREFIX, name = "enabled", havingValue = "true")
    public StompAccessPendingSweeper stompAccessPendingSweeper(ValkeyStompAccessGenerationStore store) {
        return new StompAccessPendingSweeper(store);
    }

    @Bean
    @ConditionalOnProperty(prefix = RELAY_PROPERTY_PREFIX, name = "enabled", havingValue = "true")
    public StompAccessRevocationRelay stompAccessRevocationRelay(StringRedisTemplate stringRedisTemplate,
                                                                 ObjectMapper objectMapper,
                                                                 WebSocketNodeIdProvider nodeIdProvider,
                                                                 StompAccessRevoker revoker) {
        return new StompAccessRevocationRelay(stringRedisTemplate, objectMapper, nodeIdProvider.getNodeId(), revoker);
    }

    /** 失効通知の購読コンテナ（relay 有効時だけ）。 */
    @Bean
    @ConditionalOnProperty(prefix = RELAY_PROPERTY_PREFIX, name = "enabled", havingValue = "true")
    public RedisMessageListenerContainer stompAccessRevocationListenerContainer(
            ObjectProvider<RedisConnectionFactory> connectionFactoryProvider,
            StringRedisTemplate stringRedisTemplate,
            StompAccessRevocationRelay relay) {
        RedisConnectionFactory connectionFactory = connectionFactoryProvider.getIfAvailable();
        if (connectionFactory == null) {
            connectionFactory = stringRedisTemplate.getConnectionFactory();
        }
        RedisMessageListenerContainer container = new RedisMessageListenerContainer();
        container.setConnectionFactory(connectionFactory);
        container.addMessageListener(relay, new ChannelTopic(StompAccessRevocationRelay.CHANNEL));
        return container;
    }
}
