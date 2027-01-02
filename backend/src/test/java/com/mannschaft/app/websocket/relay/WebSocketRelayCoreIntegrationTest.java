package com.mannschaft.app.websocket.relay;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageChannel;
import org.springframework.messaging.simp.SimpMessageHeaderAccessor;
import org.springframework.messaging.simp.SimpMessageType;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.messaging.support.MessageBuilder;
import org.springframework.util.MimeTypeUtils;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.after;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;

/**
 * §7.1.1 手組み結合テスト — broadcast 中継の中核部品（AC-1）とループ防止（AC-6）を実 Valkey で検証する。
 *
 * <p>{@code ValkeyRateLimiterIntegrationTest} の流儀を踏襲（{@code @SpringBootTest} 不使用 = {@code AbstractMySqlIntegrationTest}
 * との TestContext キャッシュ分裂回避）。{@code redis:7-alpine} を Testcontainers で起動し、relay 部品（Publisher / Subscriber）を
 * <b>別 nodeId で 2 セット手組み</b>して「ノード A 発 publish → Valkey → ノード B 受信 → 再注入呼び出し」を検証する。
 * 既存の中核試験はbrokerChannelをモックとする。未読intentの試験は実SimpleBroker・実user resolver・実購読台帳を組み立て、queue到達まで確認する。</p>
 *
 * <h3>red 駆動（skeleton は Publisher.relay / Subscriber.onMessage が no-op）</h3>
 * <ul>
 *   <li><b>AC-1 publisher</b>: {@code publisherA.relay(broadcast)} → Valkey チャネルに封筒が publish される（skeleton 未実装 → red）。</li>
 *   <li><b>AC-1 subscriber</b>: Valkey で受信した cross-origin 封筒 → brokerChannel へ再注入（marker 付き・skeleton 未実装 → red）。</li>
 *   <li><b>AC-6 own-origin drop</b>: 自ノード発封筒は再注入しない（companion。skeleton でも「送らない」は満たすが、出陣後に意味を持つ）。</li>
 *   <li><b>AC-6 marker 抑止 / 解決済み user 無視</b>: マーカー付き・解決済み {@code /queue/...-user*} は publish しない（companion）。</li>
 * </ul>
 */
@DisplayName("§7.1.1 relay 中核 手組み結合（AC-1 broadcast 到達 / AC-6 ループ防止）")
@EnabledIf("com.mannschaft.app.websocket.relay.WebSocketRelayCoreIntegrationTest#isDockerAvailable")
class WebSocketRelayCoreIntegrationTest {

    private static final DockerImageName REDIS_IMAGE = DockerImageName.parse("redis:7-alpine");

    // 環境注記: Wait.forListeningPort() は docker exec 経由の内部ポート確認を伴うが、
    // 開発機の Docker TCP プロキシ環境では exec のストリームハイジャックが正しく中継されず
    // ContainerLaunchException（内部チェックのみタイムアウト）が発生する（外部からの TCP 到達性は問題ない）。
    // ログメッセージ待機（docker logs 経由・exec 不要）に切り替えて回避する（CI の素の Docker でも問題なく動作）。
    @SuppressWarnings("resource")
    private static final GenericContainer<?> REDIS = new GenericContainer<>(REDIS_IMAGE)
            .withExposedPorts(6379)
            .waitingFor(Wait.forLogMessage(".*Ready to accept connections tcp.*\\n", 1)
                    .withStartupTimeout(Duration.ofSeconds(120)));

    private static final String NODE_A = "node-A";
    private static final String NODE_B = "node-B";

    private static LettuceConnectionFactory connectionFactory;
    private static StringRedisTemplate redisTemplate;

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final List<RedisMessageListenerContainer> startedContainers = new ArrayList<>();

    public static boolean isDockerAvailable() {
        try {
            return DockerClientFactory.instance().isDockerAvailable();
        } catch (Exception e) {
            return false;
        }
    }

    @BeforeAll
    static void startContainer() {
        if (!isDockerAvailable()) {
            return;
        }
        try {
            REDIS.start();
        } catch (Exception e) {
            org.junit.jupiter.api.Assumptions.abort("Redisコンテナ起動失敗（環境問題）: " + e.getMessage());
        }
        RedisStandaloneConfiguration standalone =
                new RedisStandaloneConfiguration(REDIS.getHost(), REDIS.getFirstMappedPort());
        connectionFactory = new LettuceConnectionFactory(standalone);
        connectionFactory.afterPropertiesSet();
        redisTemplate = new StringRedisTemplate(connectionFactory);
    }

    @AfterAll
    static void stopContainer() {
        if (connectionFactory != null) {
            connectionFactory.destroy();
        }
        if (REDIS.isRunning()) {
            REDIS.stop();
        }
    }

    @BeforeEach
    void flush() {
        if (connectionFactory != null) {
            connectionFactory.getConnection().serverCommands().flushAll();
        }
    }

    @AfterEach
    void stopListeners() {
        for (RedisMessageListenerContainer c : startedContainers) {
            c.stop();
        }
        startedContainers.clear();
    }

    // ───────────────────────── AC-1 ─────────────────────────

    @Test
    @DisplayName("AC-1: publisher がブロードキャストメッセージを Valkey チャネルへ封筒 publish する（red）")
    void publisher_publishesBroadcastEnvelopeToValkey() throws Exception {
        BlockingQueue<String> received = subscribeRaw(WebSocketRelayConstants.CHANNEL_BROADCAST);

        WebSocketRelayPublisher publisherA = newPublisher(NODE_A);
        Message<byte[]> broadcast = brokerMessage("/topic/channels/42", "{\"text\":\"こんにちは\"}");

        publisherA.relay(broadcast);

        String json = received.poll(3, TimeUnit.SECONDS);
        assertThat(json)
                .as("publisher.relay で /topic 宛メッセージが Valkey broadcast チャネルへ publish されること（出陣で実装）")
                .isNotNull();

        RelayEnvelope envelope = objectMapper.readValue(json, RelayEnvelope.class);
        assertThat(envelope.getMessageType()).isEqualTo(WebSocketRelayConstants.MESSAGE_TYPE_BROADCAST);
        assertThat(envelope.getDestination()).isEqualTo("/topic/channels/42");
        assertThat(envelope.getOriginNodeId()).isEqualTo(NODE_A);
    }

    @Test
    @DisplayName("AC-1: subscriber が他ノード発の封筒を SimpleBroker へリレーマーカー付きで再注入する（red）")
    void subscriber_reinjectsCrossOriginEnvelope() throws Exception {
        MessageChannel brokerChannelB = mock(MessageChannel.class);
        registerSubscriber(NODE_B, brokerChannelB, WebSocketRelayConstants.CHANNEL_BROADCAST);

        // ノード A 発の封筒を Valkey へ流す（ノード B から見れば cross-origin）
        String envelopeJson = objectMapper.writeValueAsString(new RelayEnvelope(
                NODE_A,
                WebSocketRelayConstants.MESSAGE_TYPE_BROADCAST,
                "/topic/channels/42",
                null,
                MimeTypeUtils.APPLICATION_JSON_VALUE,
                java.util.Base64.getEncoder().encodeToString("{\"text\":\"hi\"}".getBytes(StandardCharsets.UTF_8))));
        redisTemplate.convertAndSend(WebSocketRelayConstants.CHANNEL_BROADCAST, envelopeJson);

        ArgumentCaptor<Message<?>> captor = messageCaptor();
        verify(brokerChannelB, timeout(3000))
                .send(captor.capture());

        Message<?> reinjected = captor.getValue();
        assertThat(reinjected.getHeaders().get(SimpMessageHeaderAccessor.DESTINATION_HEADER))
                .as("再注入メッセージの destination が封筒どおりであること（§4.5.2）")
                .isEqualTo("/topic/channels/42");
        assertThat(reinjected.getHeaders().get(WebSocketRelayConstants.RELAY_MARKER_HEADER))
                .as("再注入メッセージにリレーマーカーが付与されること（§4.4 / §4.5.2）")
                .isEqualTo(Boolean.TRUE);
    }

    // ───────────────────────── AC-6 ─────────────────────────

    @Test
    @DisplayName("AC-6: subscriber は自ノード発（originNodeId 一致）の封筒を再注入しない（companion）")
    void subscriber_dropsOwnOriginEnvelope() throws Exception {
        MessageChannel brokerChannelB = mock(MessageChannel.class);
        registerSubscriber(NODE_B, brokerChannelB, WebSocketRelayConstants.CHANNEL_BROADCAST);

        // ノード B 自身が発したものと同一 originNodeId の封筒 → 破棄されるべき（§4.4）
        String selfEnvelope = objectMapper.writeValueAsString(new RelayEnvelope(
                NODE_B,
                WebSocketRelayConstants.MESSAGE_TYPE_BROADCAST,
                "/topic/channels/42",
                null,
                MimeTypeUtils.APPLICATION_JSON_VALUE,
                java.util.Base64.getEncoder().encodeToString("{}".getBytes(StandardCharsets.UTF_8))));
        redisTemplate.convertAndSend(WebSocketRelayConstants.CHANNEL_BROADCAST, selfEnvelope);

        verify(brokerChannelB, after(1500).never())
                .send(org.mockito.ArgumentMatchers.any());
    }

    @Test
    @DisplayName("AC-6: publisher はリレーマーカー付きメッセージを publish しない（再捕捉ループ防止・companion）")
    void publisher_doesNotRelayMarkedMessage() throws Exception {
        BlockingQueue<String> received = subscribeRaw(WebSocketRelayConstants.CHANNEL_BROADCAST);

        WebSocketRelayPublisher publisherB = newPublisher(NODE_B);
        SimpMessageHeaderAccessor accessor = SimpMessageHeaderAccessor.create(SimpMessageType.MESSAGE);
        accessor.setDestination("/topic/channels/42");
        accessor.setHeader(WebSocketRelayConstants.RELAY_MARKER_HEADER, Boolean.TRUE);
        Message<byte[]> marked = MessageBuilder.createMessage("{}".getBytes(StandardCharsets.UTF_8),
                accessor.getMessageHeaders());

        publisherB.relay(marked);

        assertThat(received.poll(1500, TimeUnit.MILLISECONDS))
                .as("リレーマーカー付きメッセージは再 publish されないこと（§4.4）")
                .isNull();
    }

    @Test
    @DisplayName("AC-6: user経路の再実行が生む未解決 /user/... メッセージ（(ii)型）はマーカー付きで、publisher が再publishしない")
    void userReinjection_carriesMarker_andIsNotRepublished() throws Exception {
        // クロスノード無限増幅を止める唯一の防壁の直接検証（§4.3/§4.4）:
        // (ii) 未解決 /user/... は §4.2.1 の destination 判定では中継対象であり、
        // originNodeId もホップ毎（再実行毎）に自ノード ID へ変わるため、マーカーだけがループを断つ。
        long userId = 90777L;
        String subDestination = "/queue/notifications";

        // ノード B の subscriber（convertAndSendToUser の呼び出し内容を捕捉するため mock template を保持）
        SimpMessagingTemplate messagingTemplateB = mock(SimpMessagingTemplate.class);
        WebSocketRelaySubscriber subscriberB = new WebSocketRelaySubscriber(
                NODE_B, objectMapper, mock(MessageChannel.class), messagingTemplateB, new SimpleMeterRegistry());
        RedisMessageListenerContainer containerB = new RedisMessageListenerContainer();
        containerB.setConnectionFactory(connectionFactory);
        containerB.afterPropertiesSet();
        containerB.addMessageListener(subscriberB, new ChannelTopic(WebSocketRelayConstants.CHANNEL_USER));
        containerB.start();
        startedContainers.add(containerB);

        // ノード A 発の USER 封筒を Valkey user チャネルへ流す
        String userEnvelope = objectMapper.writeValueAsString(new RelayEnvelope(
                NODE_A,
                WebSocketRelayConstants.MESSAGE_TYPE_USER,
                subDestination,
                String.valueOf(userId),
                MimeTypeUtils.APPLICATION_JSON_VALUE,
                java.util.Base64.getEncoder().encodeToString(
                        "{\"type\":\"TEST\"}".getBytes(StandardCharsets.UTF_8))));
        redisTemplate.convertAndSend(WebSocketRelayConstants.CHANNEL_USER, userEnvelope);

        // (1) 再実行はヘッダ付きオーバーロードで行われ、ヘッダにリレーマーカーが載っていること（§4.3）
        ArgumentCaptor<Object> payloadCaptor = ArgumentCaptor.forClass(Object.class);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<java.util.Map<String, Object>> headersCaptor =
                ArgumentCaptor.forClass((Class<java.util.Map<String, Object>>) (Class<?>) java.util.Map.class);
        verify(messagingTemplateB, timeout(3000)).convertAndSendToUser(
                org.mockito.ArgumentMatchers.eq(String.valueOf(userId)),
                org.mockito.ArgumentMatchers.eq(subDestination),
                payloadCaptor.capture(),
                headersCaptor.capture());
        java.util.Map<String, Object> reinjectHeaders = headersCaptor.getValue();
        assertThat(reinjectHeaders.get(WebSocketRelayConstants.RELAY_MARKER_HEADER))
                .as("user再実行のヘッダにリレーマーカーが載ること（素の再実行禁止・§4.3/§4.4）")
                .isEqualTo(Boolean.TRUE);

        // (2) その再実行が brokerChannel に生む (ii) 型メッセージ（未解決 /user/... + マーカー）を
        //     publisher が再 publish しないこと（マーカー判定が無限増幅を断つ防壁）
        BlockingQueue<String> receivedUser = subscribeRaw(WebSocketRelayConstants.CHANNEL_USER);
        BlockingQueue<String> receivedBroadcast = subscribeRaw(WebSocketRelayConstants.CHANNEL_BROADCAST);

        SimpMessageHeaderAccessor accessor = SimpMessageHeaderAccessor.create(SimpMessageType.MESSAGE);
        accessor.copyHeaders(reinjectHeaders); // 再実行ヘッダ（マーカー含む）をそのまま引き継ぐ
        accessor.setDestination("/user/" + userId + subDestination);
        accessor.setContentType(MimeTypeUtils.APPLICATION_JSON);
        Message<byte[]> unresolvedUserMessage = MessageBuilder.createMessage(
                objectMapper.writeValueAsBytes(payloadCaptor.getValue()), accessor.getMessageHeaders());

        WebSocketRelayPublisher publisherB = newPublisher(NODE_B);
        publisherB.relay(unresolvedUserMessage);

        assertThat(receivedUser.poll(1500, TimeUnit.MILLISECONDS))
                .as("マーカー付き (ii) 型メッセージは user チャネルへ再 publish されないこと（無限増幅防止・§4.4）")
                .isNull();
        assertThat(receivedBroadcast.poll(1000, TimeUnit.MILLISECONDS))
                .as("broadcast チャネルへも流れないこと")
                .isNull();
    }

    @Test
    @DisplayName("AC-6: publisher は解決済みユーザー宛（/queue/...-user*）を中継しない（§4.2.1(iii)・companion）")
    void publisher_ignoresResolvedUserDestination() throws Exception {
        BlockingQueue<String> received = subscribeRaw(WebSocketRelayConstants.CHANNEL_BROADCAST);
        BlockingQueue<String> receivedUser = subscribeRaw(WebSocketRelayConstants.CHANNEL_USER);

        WebSocketRelayPublisher publisherB = newPublisher(NODE_B);
        Message<byte[]> resolved = brokerMessage("/queue/notifications-user123", "{}");

        publisherB.relay(resolved);

        assertThat(received.poll(1000, TimeUnit.MILLISECONDS)).as("broadcast チャネルへ流れないこと").isNull();
        assertThat(receivedUser.poll(1000, TimeUnit.MILLISECONDS)).as("user チャネルへも流れないこと（解決済みは中継対象外）").isNull();
    }

    @Test
    @DisplayName("未読intentは別ノードのqueue実購読者へ届き、channel topic未購読・資格喪失・購読者0も守る")
    void unreadIntent_跨ノードの実queue購読へ空通知を送る() throws Exception {
        BlockingQueue<String> envelopes = subscribeRaw(WebSocketRelayConstants.CHANNEL_BROADCAST);
        SimpleMeterRegistry metricsB = new SimpleMeterRegistry();
        WebSocketRelayPublisher publisherA = newPublisher(NODE_A);
        WebSocketRelayPublisher publisherB = new WebSocketRelayPublisher(redisTemplate, objectMapper, NODE_B, metricsB);
        var guardA = mock(com.mannschaft.app.chat.service.ChatChannelAccessGuard.class);
        var guardB = mock(com.mannschaft.app.chat.service.ChatChannelAccessGuard.class);
        var allowed = new java.util.concurrent.atomic.AtomicReference<>(java.util.Set.of(42L));
        org.mockito.Mockito.when(guardB.filterUnreadQueueViewers(org.mockito.ArgumentMatchers.eq(7L),
                org.mockito.ArgumentMatchers.anyCollection())).thenAnswer(invocation -> allowed.get());
        var processed = new java.util.concurrent.atomic.AtomicInteger();
        try (UnreadBrokerNode nodeA = new UnreadBrokerNode(publisherA);
             UnreadBrokerNode nodeB = new UnreadBrokerNode(publisherB)) {
            var deliveryA = new com.mannschaft.app.chat.service.ChatUnreadLocalDelivery(nodeA.registry, guardA, nodeA.template);
            var deliveryB = new com.mannschaft.app.chat.service.ChatUnreadLocalDelivery(nodeB.registry, guardB, nodeB.template);
            WebSocketRelaySubscriber subscriberB = new WebSocketRelaySubscriber(NODE_B, objectMapper,
                    nodeB.brokerChannel, nodeB.template, metricsB, channelId -> {
                        deliveryB.deliver(channelId);
                        processed.incrementAndGet();
                    });
            RedisMessageListenerContainer container = new RedisMessageListenerContainer();
            container.setConnectionFactory(connectionFactory);
            container.afterPropertiesSet();
            container.addMessageListener(subscriberB, new ChannelTopic(WebSocketRelayConstants.CHANNEL_BROADCAST));
            container.start();
            startedContainers.add(container);

            nodeA.template.convertAndSend(WebSocketRelayConstants.CHAT_UNREAD_INTENT, 7L);
            deliveryA.deliver(7L);
            org.awaitility.Awaitility.await().untilAsserted(() -> assertThat(processed.get()).isEqualTo(1));
            org.mockito.Mockito.verifyNoInteractions(guardA, guardB);

            // 実SimpleBrokerとUserDestination resolverへqueueだけを登録する。channel topicは購読しない。
            nodeB.subscribeUnread(42L);
            nodeB.subscribeUnread(43L);
            nodeB.subscribeUnread(44L);
            nodeA.template.convertAndSend(WebSocketRelayConstants.CHAT_UNREAD_INTENT, 7L);
            deliveryA.deliver(7L);
            Message<?> received = nodeB.received.poll(3, TimeUnit.SECONDS);
            assertThat(received).isNotNull();
            assertThat(SimpMessageHeaderAccessor.getSessionId(received.getHeaders())).isEqualTo("unread-42");
            assertThat(SimpMessageHeaderAccessor.getSubscriptionId(received.getHeaders())).isEqualTo("unread");
            assertThat(new String((byte[]) received.getPayload(), StandardCharsets.UTF_8)).isEqualTo("{}");
            assertThat(nodeB.registry.getUsers()).allSatisfy(user -> assertThat(user.getSessions())
                    .allSatisfy(session -> assertThat(session.getSubscriptions()).allSatisfy(subscription ->
                            assertThat(subscription.getDestination()).isEqualTo("/user/queue/chat-unread"))));
            org.awaitility.Awaitility.await().untilAsserted(() -> assertThat(processed.get()).isEqualTo(2));
            assertThat(nodeB.received).isEmpty();

            allowed.set(java.util.Set.of());
            nodeA.template.convertAndSend(WebSocketRelayConstants.CHAT_UNREAD_INTENT, 7L);
            org.awaitility.Awaitility.await().untilAsserted(() -> assertThat(processed.get()).isEqualTo(3));
            assertThat(nodeB.received).as("資格を失った実購読者へ次の通知を送らない").isEmpty();
            assertThat(metricsB.get("relay.publish.count").tag("destinationType", "user").counter().count())
                    .as("受信ノードのローカル通知を再relayして増幅しない").isZero();
            for (int i = 0; i < 3; i++) {
                RelayEnvelope envelope = objectMapper.readValue(envelopes.poll(3, TimeUnit.SECONDS), RelayEnvelope.class);
                assertThat(new String(java.util.Base64.getDecoder().decode(envelope.getBody()), StandardCharsets.UTF_8))
                        .as("候補利用者IDを含めずchannelIdだけを中継").isEqualTo("7");
            }
        }
    }

    /** Spring contextを増やさず、実broker・実user resolver・実購読台帳を組み立てる。 */
    private static final class UnreadBrokerNode implements AutoCloseable {
        final org.springframework.messaging.support.ExecutorSubscribableChannel inbound = new org.springframework.messaging.support.ExecutorSubscribableChannel();
        final org.springframework.messaging.support.ExecutorSubscribableChannel outbound = new org.springframework.messaging.support.ExecutorSubscribableChannel();
        final org.springframework.messaging.support.ExecutorSubscribableChannel brokerChannel = new org.springframework.messaging.support.ExecutorSubscribableChannel();
        final org.springframework.web.socket.messaging.DefaultSimpUserRegistry registry = new org.springframework.web.socket.messaging.DefaultSimpUserRegistry();
        final SimpMessagingTemplate template = new SimpMessagingTemplate(brokerChannel);
        final BlockingQueue<Message<?>> received = new LinkedBlockingQueue<>();
        final org.springframework.messaging.simp.broker.SimpleBrokerMessageHandler broker = new org.springframework.messaging.simp.broker.SimpleBrokerMessageHandler(
                inbound, outbound, brokerChannel, List.of("/topic", "/queue"));
        final org.springframework.messaging.simp.user.UserDestinationMessageHandler users = new org.springframework.messaging.simp.user.UserDestinationMessageHandler(
                inbound, brokerChannel, new org.springframework.messaging.simp.user.DefaultUserDestinationResolver(registry));

        UnreadBrokerNode(WebSocketRelayPublisher publisher) {
            template.setMessageConverter(new org.springframework.messaging.converter.MappingJackson2MessageConverter());
            brokerChannel.addInterceptor(publisher);
            outbound.subscribe(message -> {
                if (SimpMessageHeaderAccessor.getMessageType(message.getHeaders()) == SimpMessageType.MESSAGE) received.offer(message);
            });
            broker.start();
            users.start();
        }

        void subscribeUnread(long userId) {
            var principal = new com.mannschaft.app.websocket.StompPrincipal(Long.toString(userId));
            String sessionId = "unread-" + userId;
            SimpMessageHeaderAccessor connected = SimpMessageHeaderAccessor.create(SimpMessageType.CONNECT_ACK);
            connected.setSessionId(sessionId);
            connected.setUser(principal);
            registry.onApplicationEvent(new org.springframework.web.socket.messaging.SessionConnectedEvent(
                    this, MessageBuilder.createMessage(new byte[0], connected.getMessageHeaders()), principal));
            SimpMessageHeaderAccessor connect = SimpMessageHeaderAccessor.create(SimpMessageType.CONNECT);
            connect.setSessionId(sessionId);
            connect.setUser(principal);
            inbound.send(MessageBuilder.createMessage(new byte[0], connect.getMessageHeaders()));
            SimpMessageHeaderAccessor subscribe = SimpMessageHeaderAccessor.create(SimpMessageType.SUBSCRIBE);
            subscribe.setSessionId(sessionId);
            subscribe.setUser(principal);
            subscribe.setSubscriptionId("unread");
            subscribe.setDestination("/user/queue/chat-unread");
            Message<byte[]> message = MessageBuilder.createMessage(new byte[0], subscribe.getMessageHeaders());
            registry.onApplicationEvent(new org.springframework.web.socket.messaging.SessionSubscribeEvent(this, message, principal));
            inbound.send(message);
        }

        @Override
        public void close() {
            users.stop();
            broker.stop();
        }
    }

    // ───────────────────────── ヘルパ ─────────────────────────

    private WebSocketRelayPublisher newPublisher(String nodeId) {
        return new WebSocketRelayPublisher(redisTemplate, objectMapper, nodeId, new SimpleMeterRegistry());
    }

    private void registerSubscriber(String nodeId, MessageChannel brokerChannel, String channel) {
        WebSocketRelaySubscriber subscriber = new WebSocketRelaySubscriber(
                nodeId, objectMapper, brokerChannel, mock(SimpMessagingTemplate.class), new SimpleMeterRegistry());
        RedisMessageListenerContainer container = new RedisMessageListenerContainer();
        container.setConnectionFactory(connectionFactory);
        container.afterPropertiesSet();
        container.addMessageListener(subscriber, new ChannelTopic(channel));
        container.start();
        startedContainers.add(container);
    }

    /** raw MessageListener を張り、受信 JSON 本文をキューに積む。 */
    private BlockingQueue<String> subscribeRaw(String channel) {
        BlockingQueue<String> queue = new LinkedBlockingQueue<>();
        RedisMessageListenerContainer container = new RedisMessageListenerContainer();
        container.setConnectionFactory(connectionFactory);
        container.afterPropertiesSet();
        container.addMessageListener(
                (message, pattern) -> queue.offer(new String(message.getBody(), StandardCharsets.UTF_8)),
                new ChannelTopic(channel));
        container.start();
        startedContainers.add(container);
        return queue;
    }

    private Message<byte[]> brokerMessage(String destination, String jsonBody) {
        SimpMessageHeaderAccessor accessor = SimpMessageHeaderAccessor.create(SimpMessageType.MESSAGE);
        accessor.setDestination(destination);
        accessor.setContentType(MimeTypeUtils.APPLICATION_JSON);
        return MessageBuilder.createMessage(jsonBody.getBytes(StandardCharsets.UTF_8), accessor.getMessageHeaders());
    }

    @SuppressWarnings("unchecked")
    private ArgumentCaptor<Message<?>> messageCaptor() {
        return ArgumentCaptor.forClass((Class<Message<?>>) (Class<?>) Message.class);
    }
}
