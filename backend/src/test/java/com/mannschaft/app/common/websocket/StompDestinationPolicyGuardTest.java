package com.mannschaft.app.common.websocket;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.messaging.MessageChannel;
import org.springframework.messaging.core.MessageSendingOperations;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.AnnotatedElement;
import java.lang.reflect.GenericArrayType;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.lang.reflect.TypeVariable;
import java.lang.reflect.WildcardType;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 番人: STOMP 宛先ポリシーの許可リスト（{@link StompDestinationPolicyInterceptor#SUBSCRIBABLE_DESTINATIONS}）と、
 * サーバが実際に配信する宛先・FE が実際に購読／送信する宛先の一致を検査する（設計書 websocket_external_broker_valkey.md §2.7）。
 *
 * <ul>
 *   <li>(a) 配信元の網羅: {@code src/main/java} で STOMP 宛先リテラル（{@code "/topic/}・{@code "/queue/}）か
 *       {@code convertAndSend} を持つファイルは、下の配信元表か除外表のどちらかに載っていること（新しい配信元の書き忘れ検出）。</li>
 *   <li>(a') 配信部品の注入からの網羅: 配信部品（{@link MessageSendingOperations}。{@code SimpMessagingTemplate}・
 *       {@code SimpMessageSendingOperations} を含む）をフィールド・コンストラクタ引数・メソッド引数で受け取るクラスは、
 *       配信元表か除外表に載っていること。文字列の書き方（定数の連結・別名の呼び出し）に依らず、型から配信元を見つける。</li>
 *   <li>(a'') 死んだ行なし: 配信元表・除外表の各ファイルは、(a) か (a') のどちらかに当たること。</li>
 *   <li>(b) 配信元表の実在: 表の各ファイルが、記載した宛先リテラルの断片を今も含むこと。</li>
 *   <li>(c) 死んだ行・欠けた行なし: 許可リストのテンプレート集合と配信元表のテンプレート集合が一致すること。</li>
 *   <li>(d) 許可リストの正しさ: 配信元表の各テンプレートを具体値に展開した宛先が、ポリシーの SUBSCRIBE を通ること。</li>
 *   <li>(e) FE 非破壊: {@code frontend/app} の購読先リテラルはポリシーを通り、送信先リテラルは {@code /app/} 宛てであること。</li>
 * </ul>
 */
@DisplayName("番人: STOMP 宛先ポリシーの許可リストと実在の配信先・FE 利用の一致")
class StompDestinationPolicyGuardTest {

    private static final Path MAIN_ROOT = Path.of("src/main/java/com/mannschaft/app");

    /** 宛先リテラル・配信呼び出しの検出。 */
    private static final Pattern DESTINATION_SOURCE = Pattern.compile("\"/(?:topic|queue)/|convertAndSend");

    /** 具体値への展開に使う値。 */
    private static final String SAMPLE_ID = "42";
    private static final String SAMPLE_UUID = "01890000-0000-7000-8000-000000000001";

    /**
     * 配信元表: ファイル（{@code com/mannschaft/app} からの相対パス）→ (含むべき宛先リテラル断片, 許可リストのテンプレート)。
     * ユーザー宛は、クライアントが購読する形（{@code /user/queue/...}）をテンプレートに書く。
     */
    private static final List<Publisher> PUBLISHERS = List.of(
            new Publisher("chat/service/ChatMessagePublisher.java", "\"/topic/channels/%d\"", "/topic/channels/{id}"),
            new Publisher("chat/controller/ChatTypingController.java", "\"/topic/channels/\"", "/topic/channels/{id}"),
            new Publisher("chat/service/ChatChannelEventPublisher.java", "\"/topic/channels/%d/events\"",
                    "/topic/channels/{id}/events"),
            new Publisher("corkboard/event/CorkboardEventListener.java", "\"/topic/corkboard/%d\"",
                    "/topic/corkboard/{id}"),
            new Publisher("match/live/MatchLiveBroadcastListener.java", "\"/topic/matches/%s/live\"",
                    "/topic/matches/{uuid}/live"),
            new Publisher("reservation/EmergencyClosureBroadcastListener.java",
                    "\"/topic/teams/%s/emergency-closures/%s/confirmations\"",
                    "/topic/teams/{id}/emergency-closures/{id}/confirmations"),
            new Publisher("village/service/VillageLobbyPresenceService.java",
                    "\"/topic/villages/\" + villageId + \"/lobby/presence\"", "/topic/villages/{uuid}/lobby/presence"),
            new Publisher("signage/websocket/SignageWebSocketPublisher.java", "\"/topic/signage/\" + screenId + \"/emergency\"",
                    "/topic/signage/{id}/emergency"),
            new Publisher("signage/websocket/SignageWebSocketPublisher.java", "\"/topic/signage/\" + screenId + \"/update\"",
                    "/topic/signage/{id}/update"),
            new Publisher("chat/service/ChatUnreadLocalDelivery.java", "\"/queue/chat-unread\"",
                    "/user/queue/chat-unread"),
            new Publisher("chat/service/ChatUnreadNotificationListener.java", "\"/queue/chat-unread\"",
                    "/user/queue/chat-unread"),
            new Publisher("notification/service/NotificationDispatchService.java", "\"/queue/notifications\"",
                    "/user/queue/notifications"),
            new Publisher("admin/websocket/MaintenanceStompSendInterceptor.java", "\"/queue/errors\"",
                    "/user/queue/errors"));

    /** 宛先リテラル・配信呼び出し・配信部品の受け取りを持つが、具体的な配信先を持たないファイル（理由つき）。 */
    private static final Map<String, String> EXCLUDED = Map.of(
            "common/websocket/StompDestinationPolicyInterceptor.java", "許可リスト本体",
            "chat/ws/ChatChannelSubscriptionInterceptor.java", "購読認可（名前空間の判定。配信しない）",
            "match/live/MatchLiveSubscriptionInterceptor.java", "購読認可（名前空間の判定。配信しない）",
            "signage/websocket/SignageSocketDestination.java", "掲示の宛先解析（配信しない）",
            "websocket/relay/WebSocketRelayPublisher.java", "ノード間中継の捕捉（宛先は元の配信をそのまま運ぶ）",
            "websocket/relay/WebSocketRelaySubscriber.java", "ノード間中継の再注入（宛先は元の配信をそのまま運ぶ）",
            "websocket/relay/WebSocketRelayConstants.java", "サーバー内部中継専用topicの定数定義（配信しない。クライアント購読はStompDestinationPolicyInterceptorが拒否）",
            "websocket/relay/WebSocketRelayConfig.java", "ノード間中継の Bean 組み立て（配信部品を受け渡すだけで配信しない）",
            "websocket/access/StompAccessRevocationRelay.java",
            "受信資格の失効通知の Valkey Pub/Sub（STOMP の宛先へは配信しない。CMP-261124-0159 PR-WS）");

    @Test
    @DisplayName("(a) 宛先リテラル・convertAndSend を持つ main のファイルはすべて配信元表か除外表に載っている")
    void 配信元の網羅() {
        assertThat(declaredFiles())
                .as("新しい STOMP 配信元は StompDestinationPolicyInterceptor の許可リストと本番人の配信元表へ同時に載せること")
                .containsAll(filesWithDestinationLiterals());
    }

    @Test
    @DisplayName("(a') 配信部品（MessageSendingOperations）を受け取る main のクラスはすべて配信元表か除外表に載っている")
    void 配信部品の注入からの網羅() {
        Set<String> injecting = filesReceivingSendingOperations();
        assertThat(injecting).as("配信部品を受け取るクラスを 1 つも見つけられない（走査の故障）").isNotEmpty();
        assertThat(declaredFiles())
                .as("配信部品を受け取るクラスは、配信元表（配信する）か除外表（理由つき）に載せること")
                .containsAll(injecting);
    }

    @Test
    @DisplayName("(a') の対照: 定数連結の宛先でも、配信部品を受け取るだけで検出し、受け取らない型は検出しない")
    void 配信部品の検出の対照() {
        assertThat(receivesSendingOperations(ConcatenatedPublisherSample.class)).isTrue();
        assertThat(receivesSendingOperations(OuterWithNestedPublisherSample.class)).as("入れ子の型も辿る").isTrue();
        assertThat(receivesSendingOperations(NonPublisherSample.class)).isFalse();
    }

    @Test
    @DisplayName("(a') の対照: 総称型の型引数（ObjectProvider・Optional・ワイルドカード）で受け取る配信部品も検出する")
    void 総称型で受け取る配信部品の検出() {
        assertThat(receivesSendingOperations(ProviderPublisherSample.class)).as("ObjectProvider<SimpMessagingTemplate>").isTrue();
        assertThat(receivesSendingOperations(OptionalCtorPublisherSample.class)).as("コンストラクタ引数の Optional<…>").isTrue();
        assertThat(receivesSendingOperations(WildcardMethodPublisherSample.class)).as("メソッド引数の List<? extends …>").isTrue();
        assertThat(receivesSendingOperations(NonPublisherGenericSample.class)).as("無関係な総称型は検出しない").isFalse();
        assertThat(receivesSendingOperations(SelfReferentialTypeVariableSample.class))
                .as("自己参照する型変数でも停止し、配信部品でなければ検出しない").isFalse();
    }

    @Test
    @DisplayName("(a') の対照: @Qualifier(\"brokerChannel\") 付き・名前が brokerChannel の MessageChannel を検出し、他の MessageChannel は検出しない")
    void ブローカーチャネルの検出() {
        assertThat(receivesSendingOperations(QualifiedBrokerChannelFieldSample.class)).as("フィールドの @Qualifier").isTrue();
        assertThat(receivesSendingOperations(QualifiedBrokerChannelCtorSample.class)).as("コンストラクタ引数の @Qualifier").isTrue();
        assertThat(receivesSendingOperations(NamedBrokerChannelSample.class)).as("名前 brokerChannel のフィールド").isTrue();
        assertThat(receivesSendingOperations(ProviderBrokerChannelSample.class))
                .as("@Qualifier 付き ObjectProvider<MessageChannel>").isTrue();
        assertThat(receivesSendingOperations(InboundChannelSample.class))
                .as("clientInboundChannel など brokerChannel 以外の MessageChannel は配信部品ではない").isFalse();
    }

    @SuppressWarnings("unused")
    private static final class ProviderPublisherSample {
        private org.springframework.beans.factory.ObjectProvider<org.springframework.messaging.simp.SimpMessagingTemplate> template;
    }

    @SuppressWarnings("unused")
    private static final class OptionalCtorPublisherSample {
        OptionalCtorPublisherSample(
                java.util.Optional<org.springframework.messaging.simp.SimpMessageSendingOperations> operations) {
        }
    }

    @SuppressWarnings("unused")
    private static final class WildcardMethodPublisherSample {
        void setOperations(List<? extends MessageSendingOperations<String>> operations) {
        }
    }

    @SuppressWarnings("unused")
    private static final class NonPublisherGenericSample {
        private org.springframework.beans.factory.ObjectProvider<String> names;
        private Map<String, List<Integer>> table;
    }

    @SuppressWarnings("unused")
    private static final class SelfReferentialTypeVariableSample {
        <T extends Comparable<T>> void sort(List<T> values) {
        }
    }

    @SuppressWarnings("unused")
    private static final class QualifiedBrokerChannelFieldSample {
        @Qualifier("brokerChannel")
        private MessageChannel channel;
    }

    @SuppressWarnings("unused")
    private static final class QualifiedBrokerChannelCtorSample {
        QualifiedBrokerChannelCtorSample(
                @Qualifier("brokerChannel") org.springframework.messaging.SubscribableChannel channel) {
        }
    }

    @SuppressWarnings("unused")
    private static final class NamedBrokerChannelSample {
        private MessageChannel brokerChannel;
    }

    @SuppressWarnings("unused")
    private static final class ProviderBrokerChannelSample {
        @Qualifier("brokerChannel")
        private org.springframework.beans.factory.ObjectProvider<MessageChannel> channel;
    }

    @SuppressWarnings("unused")
    private static final class InboundChannelSample {
        @Qualifier("clientInboundChannel")
        private MessageChannel channel;
    }

    /** 宛先リテラルを持たない（定数の連結で組み立てる）配信元の見本。 */
    @SuppressWarnings("unused")
    private static final class ConcatenatedPublisherSample {
        private static final String PREFIX = "/to" + "pic";
        private final org.springframework.messaging.simp.SimpMessageSendingOperations operations;

        ConcatenatedPublisherSample(org.springframework.messaging.simp.SimpMessageSendingOperations operations) {
            this.operations = operations;
        }
    }

    @SuppressWarnings("unused")
    private static final class OuterWithNestedPublisherSample {
        private static final class Inner {
            private org.springframework.messaging.simp.SimpMessagingTemplate template;
        }
    }

    @SuppressWarnings("unused")
    private static final class NonPublisherSample {
        private String name;
    }

    @Test
    @DisplayName("(a'') 配信元表・除外表に、(a)(a') のどちらにも当たらない死んだ行が無い")
    void 表に死んだ行が無い() {
        Set<String> live = new TreeSet<>(filesWithDestinationLiterals());
        live.addAll(filesReceivingSendingOperations());
        assertThat(live).as("配信元表・除外表の行は、宛先リテラルか配信部品の受け取りのどちらかを今も持つこと")
                .containsAll(declaredFiles());
    }

    private static Set<String> declaredFiles() {
        Set<String> declared = new TreeSet<>(EXCLUDED.keySet());
        PUBLISHERS.forEach(p -> declared.add(p.file()));
        return declared;
    }

    private static Set<String> filesWithDestinationLiterals() {
        return mainSources().entrySet().stream()
                .filter(e -> DESTINATION_SOURCE.matcher(withoutComments(e.getValue())).find())
                .map(Map.Entry::getKey)
                .collect(Collectors.toCollection(TreeSet::new));
    }

    /** 型宣言の名前（クラス・インタフェース・列挙・レコード・注釈型）。 */
    private static final Pattern TYPE_DECLARATION =
            Pattern.compile("\\b(?:class|interface|enum|record)\\s+([A-Z][A-Za-z0-9_]*)");

    /**
     * 配信部品を受け取る型を宣言している main のファイル。1 ファイルに複数のトップレベル型を置く書き方もあるため、
     * ファイル名でなく、ファイル中の型宣言の名前ごとにクラスを読み込んで調べる（入れ子の型は外側から辿る）。
     */
    private static Set<String> filesReceivingSendingOperations() {
        ClassLoader loader = StompDestinationPolicyGuardTest.class.getClassLoader();
        Set<String> injecting = new TreeSet<>();
        int loaded = 0;
        for (Map.Entry<String, String> source : mainSources().entrySet()) {
            String file = source.getKey();
            int slash = file.lastIndexOf('/');
            String pkg = "com.mannschaft.app" + (slash < 0 ? "" : "." + file.substring(0, slash).replace('/', '.'));
            Matcher declaration = TYPE_DECLARATION.matcher(withoutComments(source.getValue()));
            while (declaration.find()) {
                Class<?> type;
                try {
                    type = Class.forName(pkg + "." + declaration.group(1), false, loader);
                } catch (ClassNotFoundException e) {
                    // 入れ子の型（外側のクラスから辿る）か、文字列中の語。トップレベルの型ではない。
                    continue;
                }
                loaded++;
                if (receivesSendingOperations(type)) {
                    injecting.add(file);
                }
            }
        }
        assertThat(loaded).as("main の型を 1 つも読み込めない（走査の故障）").isPositive();
        return injecting;
    }

    /** ブローカーへ直接載せる inbound 外の配信路（{@code AbstractMessageBrokerConfiguration#brokerChannel}）の Bean 名。 */
    private static final String BROKER_CHANNEL_BEAN = "brokerChannel";

    /**
     * フィールド・コンストラクタ引数・メソッド引数のいずれかで配信部品を受け取るか（入れ子クラスを含む）。
     *
     * <p>配信部品とみなすもの:</p>
     * <ul>
     *   <li>{@link MessageSendingOperations} の実装型。総称型の型引数に現れるもの
     *       （{@code ObjectProvider<SimpMessagingTemplate>}・{@code Optional<SimpMessageSendingOperations>}・
     *       {@code List<? extends MessageSendingOperations<String>>} 等）も含む。</li>
     *   <li>{@code @Qualifier("brokerChannel")} 付き、または名前が {@code brokerChannel} の {@link MessageChannel}
     *       （テンプレートを経ずにブローカーへ直接載せる経路）。総称型の型引数に現れるものも含む。</li>
     * </ul>
     */
    private static boolean receivesSendingOperations(Class<?> type) {
        boolean direct = Arrays.stream(type.getDeclaredFields())
                        .anyMatch(f -> isSendingPart(f.getGenericType(), isBrokerChannelNamed(f.getName(), f)))
                || Stream.concat(
                                Arrays.stream(type.getDeclaredConstructors()).flatMap(c -> Arrays.stream(c.getParameters())),
                                Arrays.stream(type.getDeclaredMethods()).flatMap(m -> Arrays.stream(m.getParameters())))
                        .anyMatch(p -> isSendingPart(p.getParameterizedType(),
                                isBrokerChannelNamed(p.isNamePresent() ? p.getName() : "", p)));
        return direct || Arrays.stream(type.getDeclaredClasses())
                .anyMatch(StompDestinationPolicyGuardTest::receivesSendingOperations);
    }

    /** 要素（フィールド・引数）が {@code brokerChannel} を指すか（{@code @Qualifier} の値か名前）。 */
    private static boolean isBrokerChannelNamed(String name, AnnotatedElement element) {
        Qualifier qualifier = element.getAnnotation(Qualifier.class);
        return BROKER_CHANNEL_BEAN.equals(name)
                || (qualifier != null && BROKER_CHANNEL_BEAN.equals(qualifier.value()));
    }

    /** 宣言型（総称型の型引数・ワイルドカードの境界・配列の要素型まで辿る）が配信部品か。 */
    private static boolean isSendingPart(Type declared, boolean brokerChannelNamed) {
        return isSendingPart(declared, brokerChannelNamed, new java.util.HashSet<>());
    }

    /**
     * {@link #isSendingPart(Type, boolean)} の本体。{@code T extends Comparable<T>} のような自己参照する型変数で
     * 無限に辿らないよう、辿った型変数を {@code visited} に積む。
     */
    private static boolean isSendingPart(Type declared, boolean brokerChannelNamed, Set<TypeVariable<?>> visited) {
        if (declared instanceof Class<?> raw) {
            if (raw.isArray()) {
                return isSendingPart(raw.getComponentType(), brokerChannelNamed, visited);
            }
            return MessageSendingOperations.class.isAssignableFrom(raw)
                    || (brokerChannelNamed && MessageChannel.class.isAssignableFrom(raw));
        }
        if (declared instanceof ParameterizedType parameterized) {
            return isSendingPart(parameterized.getRawType(), brokerChannelNamed, visited)
                    || Arrays.stream(parameterized.getActualTypeArguments())
                            .anyMatch(arg -> isSendingPart(arg, brokerChannelNamed, visited));
        }
        if (declared instanceof WildcardType wildcard) {
            return Stream.concat(Arrays.stream(wildcard.getUpperBounds()), Arrays.stream(wildcard.getLowerBounds()))
                    .anyMatch(bound -> isSendingPart(bound, brokerChannelNamed, visited));
        }
        if (declared instanceof GenericArrayType array) {
            return isSendingPart(array.getGenericComponentType(), brokerChannelNamed, visited);
        }
        if (declared instanceof TypeVariable<?> variable && visited.add(variable)) {
            return Arrays.stream(variable.getBounds())
                    .anyMatch(bound -> isSendingPart(bound, brokerChannelNamed, visited));
        }
        return false;
    }

    @Test
    @DisplayName("(b) 配信元表の各ファイルは記載した宛先リテラルを今も含む")
    void 配信元表の実在() {
        Map<String, String> sources = mainSources();
        for (Publisher publisher : PUBLISHERS) {
            assertThat(sources.get(publisher.file()))
                    .as("%s に %s が無い（宛先を変えたなら許可リストと本表を直すこと）", publisher.file(), publisher.fragment())
                    .isNotNull()
                    .contains(publisher.fragment());
        }
    }

    @Test
    @DisplayName("(c) 許可リストに死んだ行・欠けた行が無い（テンプレート集合が配信元表と一致）")
    void 許可リストと配信元表の一致() {
        Set<String> allowed = StompDestinationPolicyInterceptor.SUBSCRIBABLE_DESTINATIONS.stream()
                .map(StompDestinationPolicyInterceptor.SubscribableDestination::template)
                .collect(Collectors.toCollection(TreeSet::new));
        Set<String> published = PUBLISHERS.stream()
                .map(Publisher::template)
                .collect(Collectors.toCollection(TreeSet::new));

        assertThat(allowed).isEqualTo(published);
    }

    @Test
    @DisplayName("(d) 配信元表のテンプレートを具体値に展開した宛先は SUBSCRIBE の許可リストを通る")
    void 展開した宛先が許可リストを通る() {
        for (Publisher publisher : PUBLISHERS) {
            String concrete = publisher.template().replace("{id}", SAMPLE_ID).replace("{uuid}", SAMPLE_UUID);
            assertThat(StompDestinationPolicyInterceptor.isCanonical(concrete)
                    && StompDestinationPolicyInterceptor.isSubscribable(concrete))
                    .as(concrete)
                    .isTrue();
        }
    }

    /** FE の文字列・テンプレートリテラルのうち STOMP 宛先に見えるもの。 */
    private static final Pattern FE_DESTINATION_LITERAL =
            Pattern.compile("['\"`](/(?:topic|queue|user/queue|app)/[^'\"`\\s]*)['\"`]");

    /** FE リテラル中の差し込み（{@code ${x}}）・説明用の差し込み（{@code {x}}）。 */
    private static final Pattern PLACEHOLDER = Pattern.compile("\\$?\\{[^}]*}");

    @Test
    @DisplayName("(e) FE の購読先はポリシーを通り、送信先は /app/ 宛てである")
    void FEの利用宛先がポリシーを通る() {
        Map<String, List<String>> violations = new TreeMap<>();
        int checked = 0;
        for (Map.Entry<String, String> source : frontendSources().entrySet()) {
            Matcher matcher = FE_DESTINATION_LITERAL.matcher(source.getValue());
            while (matcher.find()) {
                String literal = matcher.group(1);
                checked++;
                if (literal.startsWith("/app/")) {
                    continue;
                }
                boolean accepted = Stream.of(SAMPLE_ID, SAMPLE_UUID)
                        .map(sample -> PLACEHOLDER.matcher(literal).replaceAll(sample))
                        .anyMatch(d -> StompDestinationPolicyInterceptor.isCanonical(d)
                                && StompDestinationPolicyInterceptor.isSubscribable(d));
                if (!accepted) {
                    violations.computeIfAbsent(source.getKey(), k -> new ArrayList<>()).add(literal);
                }
            }
        }
        assertThat(checked).as("FE の STOMP 宛先リテラルを 1 つも拾えていない（走査の故障）").isPositive();
        assertThat(violations)
                .as("FE が使う STOMP 宛先が宛先ポリシーで拒否される。許可リストか FE を直すこと")
                .isEmpty();
    }

    /** 説明文中の言及を拾わないよう、ブロックコメントと行コメントを除く（粗い除去で足りる用途）。 */
    private static String withoutComments(String source) {
        return LINE_COMMENT.matcher(BLOCK_COMMENT.matcher(source).replaceAll("")).replaceAll("");
    }

    private static final Pattern BLOCK_COMMENT = Pattern.compile("/\\*.*?\\*/", Pattern.DOTALL);

    private static final Pattern LINE_COMMENT = Pattern.compile("(?m)^\\s*//.*$");

    private static Map<String, String> mainSources() {
        try (Stream<Path> paths = Files.walk(MAIN_ROOT)) {
            Map<String, String> sources = new TreeMap<>();
            paths.filter(p -> p.toString().endsWith(".java"))
                    .forEach(p -> sources.put(MAIN_ROOT.relativize(p).toString().replace('\\', '/'), read(p)));
            return sources;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static Map<String, String> frontendSources() {
        Path root = frontendAppDir();
        try (Stream<Path> paths = Files.walk(root)) {
            Map<String, String> sources = new TreeMap<>();
            paths.filter(p -> {
                        String name = p.toString().replace('\\', '/');
                        return (name.endsWith(".ts") || name.endsWith(".vue"))
                                && !name.endsWith(".spec.ts")
                                && !name.contains("/types/generated/");
                    })
                    .forEach(p -> sources.put(root.relativize(p).toString().replace('\\', '/'), read(p)));
            return sources;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static Path frontendAppDir() {
        // Gradle のテストは backend/ を作業ディレクトリに実行する。リポジトリ直下から実行された場合も拾う。
        for (String candidate : List.of("../frontend/app", "frontend/app")) {
            Path dir = Path.of(candidate).toAbsolutePath().normalize();
            if (Files.isDirectory(dir)) {
                return dir;
            }
        }
        throw new AssertionError("FE のソース（frontend/app）が見つからない。リポジトリ全体をチェックアウトして実行すること");
    }

    private static String read(Path path) {
        try {
            return Files.readString(path);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * 配信元表の 1 行。
     *
     * @param file     {@code com/mannschaft/app} からの相対パス
     * @param fragment ファイルに含まれるべき宛先リテラルの断片
     * @param template 許可リストのテンプレート
     */
    private record Publisher(String file, String fragment, String template) {
    }
}
