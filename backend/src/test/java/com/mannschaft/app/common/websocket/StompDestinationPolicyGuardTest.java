package com.mannschaft.app.common.websocket;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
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
            new Publisher("notification/service/NotificationDispatchService.java", "\"/queue/notifications\"",
                    "/user/queue/notifications"));

    /** 宛先リテラル・配信呼び出しを持つが、具体的な配信先を持たないファイル（理由つき）。 */
    private static final Map<String, String> EXCLUDED = Map.of(
            "common/websocket/StompDestinationPolicyInterceptor.java", "許可リスト本体",
            "chat/ws/ChatChannelSubscriptionInterceptor.java", "購読認可（名前空間の判定。配信しない）",
            "match/live/MatchLiveSubscriptionInterceptor.java", "購読認可（名前空間の判定。配信しない）",
            "signage/websocket/SignageSocketDestination.java", "掲示の宛先解析（配信しない）",
            "websocket/relay/WebSocketRelayPublisher.java", "ノード間中継の捕捉（宛先は元の配信をそのまま運ぶ）",
            "websocket/relay/WebSocketRelaySubscriber.java", "ノード間中継の再注入（宛先は元の配信をそのまま運ぶ）");

    @Test
    @DisplayName("(a) 宛先リテラル・convertAndSend を持つ main のファイルはすべて配信元表か除外表に載っている")
    void 配信元の網羅() {
        Set<String> found = mainSources().entrySet().stream()
                .filter(e -> DESTINATION_SOURCE.matcher(withoutComments(e.getValue())).find())
                .map(Map.Entry::getKey)
                .collect(Collectors.toCollection(TreeSet::new));
        Set<String> declared = new TreeSet<>(EXCLUDED.keySet());
        PUBLISHERS.forEach(p -> declared.add(p.file()));

        assertThat(found)
                .as("新しい STOMP 配信元は StompDestinationPolicyInterceptor の許可リストと本番人の配信元表へ同時に載せること")
                .isEqualTo(declared);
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
