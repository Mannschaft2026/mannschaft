package com.mannschaft.app.common.architecture;

import com.mannschaft.app.common.architecture.EarlyReleaseClosureGuardTest.ScopeIn;
import com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy;
import com.mannschaft.app.config.websocket.ExtendedScopeStompClosureInterceptor;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.util.AntPathMatcher;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static com.mannschaft.app.common.architecture.JavaSourceScanningUtils.maskCommentsOnly;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 先行リリースの範囲外<b>背景処理と STOMP</b> の閉鎖の番人（陣 A2・受け入れ条件 AC12）。
 *
 * <p>A1（{@link EarlyReleaseClosureGuardTest}）は人間の入口（{@code @RestController}）を閉じた。A2 は裏口
 * （{@code @Scheduled} バッチ・STOMP の購読/送信/配信）を閉じる。範囲の正本は A1 と同じ
 * {@code docs/features/early_release/scope-in.txt}（読み方も {@link EarlyReleaseClosureGuardTest#parseScopeIn} を共用）。</p>
 *
 * <ul>
 *   <li>(a) 範囲外の全 {@code @Scheduled} メソッドが、次のどちらか:
 *       「{@code SKIP_WHEN_DISABLED} かつ gateKeys に閉鎖キー {@value #CLOSURE_KEY} を含む」
 *       ／「{@code ALWAYS} かつ {@code background-keep-running.txt} に載っている」。</li>
 *   <li>(b) keep-running 一覧の要素が実在する範囲外 {@code ALWAYS} の {@code @Scheduled} メソッドで、
 *       一覧と「範囲外 ALWAYS の @Scheduled 全体」が<b>完全一致</b>する。区分は K1/K2 のいずれか（F は A2b で 0 件にし、区分として認めない）で、
 *       K1 ⇔ {@link BackgroundEntryPolicyDeclarationGuardTest#FORBIDDEN_TO_STOP} に当たる（相互に一致）。</li>
 *   <li>(c) 範囲内の {@code @BackgroundFeaturePolicy}（バッチ・リスナーとも）は閉鎖キーを使わない。</li>
 *   <li>(d) 走査件数の下限（範囲外 {@code @Scheduled} が {@value #MIN_OUT_OF_SCOPE_SCHEDULED} 件以上）と、
 *       合成入力の陽性/陰性対照（{@link SyntheticControls}）。</li>
 *   <li>(e) {@code inventory.md} 全体合計表の (b) 行（件数と (b'') の内訳）が実測と一致する。</li>
 *   <li>(f) 範囲外パッケージの STOMP 宛先（{@code "/topic/"}・{@code "/app/"}・{@code "/queue/"}・{@code "/user/"}
 *       で始まる文字列リテラルと {@code @MessageMapping}/{@code @SubscribeMapping} の宛先）がすべて
 *       {@link ExtendedScopeStompClosureInterceptor#CLOSED_DESTINATIONS} に当たり、範囲内の宛先は当たらず、
 *       宛先表の各パターンが範囲外の宛先に少なくとも 1 つ当たる（死んだ行を残さない）。</li>
 *   <li>(g) は A1 番人（{@link EarlyReleaseClosureGuardTest} の (a)）側で、{@code @RequestMapping} 系を持つ
 *       {@code @Controller} にも拡張している。</li>
 * </ul>
 *
 * <h2>background-keep-running.txt の書式（試練で定めた。出陣で新設する）</h2>
 * <ul>
 *   <li>1 行 1 要素: {@code <FQCN>#<メソッド名> <区分> [# 備考]}。区分は {@code K1}（FORBIDDEN_TO_STOP）／
 *       {@code K2}（実質理由で止めない）。かつて {@code F}（gate_key 無し）があったが A2b で 0 件にした。F は区分として認めない。</li>
 *   <li>行頭（空白を除く）が {@code #} の行はコメント、空行は無視。行中の {@code " #"}（空白＋#）以降は備考。</li>
 *   <li>FQCN は {@link Class#getName()}（入れ子クラスは {@code $} 区切り）。</li>
 * </ul>
 *
 * <h2>走査の作法</h2>
 * <p>ソースは 1 ファイルずつ読んで捨てる（{@link BackgroundEntryPolicyDeclarationGuardTest} の OOM の教訓）。
 * {@code @Scheduled} の検出と gateKeys の読み取りは、ソースを手掛かりに候補クラスを絞ってから
 * <b>リフレクション</b>で行う（{@code @Schedules} コンテナ・定数式の gateKeys を取り違えない）。</p>
 */
@DisplayName("先行リリース 範囲外の背景処理・STOMP 閉鎖の番人（陣 A2・AC12）")
class EarlyReleaseBackgroundClosureGuardTest {

    static final String CLOSURE_KEY = "FEATURE_EXTENDED_SCOPE_ENABLED";
    // 走査の退行（0 件→違反 0 で緑）を防ぐ下限。陣 A3-6 で mail・health・proxy の 8 件が範囲内へ移り、実測は 101 → 93 件。
    // 範囲の変更で実測が下がったので下限も実測の少し下へ合わせる（判定そのものは緩めない）。
    static final int MIN_OUT_OF_SCOPE_SCHEDULED = 90;
    static final Set<String> CATEGORIES = Set.of("K1", "K2");
    static final String APP_PACKAGE = "com.mannschaft.app.";

    private static final Path SCOPE_IN = Paths.get("docs/features/early_release/scope-in.txt");
    private static final Path KEEP_RUNNING = Paths.get("docs/features/early_release/background-keep-running.txt");
    private static final Path INVENTORY = Paths.get("docs/features/early_release/inventory.md");
    private static final Path APP_ROOT = Paths.get("backend/src/main/java/com/mannschaft/app");

    private static final Pattern STRING_LITERAL = Pattern.compile("\"((?:[^\"\\\\\\n]|\\\\.)*)\"");
    private static final Pattern MESSAGE_MAPPING = Pattern.compile(
            "@(?:[\\w.]+\\.)?(?:MessageMapping|SubscribeMapping)\\s*\\(([^)]*)\\)", Pattern.DOTALL);
    private static final Pattern CONVERT_AND_SEND_TO_USER = Pattern.compile("\\bconvertAndSendToUser\\s*\\(");

    private static final List<String> STOMP_PREFIXES = List.of("/topic/", "/app/", "/queue/", "/user/");
    private static final Pattern INVENTORY_B_ROW = Pattern.compile(
            "\\|\\s*\\(b\\) 範囲外 `@Scheduled` メソッド数\\s*\\|\\s*(\\d+)\\s*\\|([^|\\n]*)\\|");
    private static final Pattern INVENTORY_B2_SKIP = Pattern.compile("\\(b''\\) 閉鎖キー入り SKIP (\\d+)");
    private static final Pattern INVENTORY_B2_KEEP = Pattern.compile("keep-running (\\d+)");

    private static final AntPathMatcher PATHS = new AntPathMatcher("/");

    // =====================================================================
    // 実ファイルに対する判定 (a)〜(f)
    // =====================================================================

    @Test
    @DisplayName("(a) 範囲外の全 @Scheduled が「SKIP かつ閉鎖キー入り」か「ALWAYS かつ keep-running 一覧」")
    void a_範囲外の全Scheduledが閉鎖キー入りSKIPかkeep一覧のALWAYS() {
        Result result = analyze(scan().entries(), readScopeIn(), readKeepRunning(), forbiddenToStop());

        assertThat(result.unclosedScheduled())
                .as("閉鎖キー \"%s\" 入りの SKIP_WHEN_DISABLED でも、keep-running 一覧に載った ALWAYS でもない"
                        + "範囲外 @Scheduled（%d 件）", CLOSURE_KEY, result.unclosedScheduled().size())
                .isEmpty();
    }

    @Test
    @DisplayName("(b) keep-running 一覧が「範囲外 ALWAYS の @Scheduled」と完全一致し、区分 K1 が FORBIDDEN_TO_STOP と一致")
    void b_keep一覧が範囲外ALWAYSと完全一致する() {
        Result result = analyze(scan().entries(), readScopeIn(), readKeepRunning(), forbiddenToStop());

        assertThat(result.keepViolations())
                .as("keep-running 一覧の不整合（書式・実在・範囲外 ALWAYS との完全一致・区分）")
                .isEmpty();
    }

    @Test
    @DisplayName("(c) 範囲内の @BackgroundFeaturePolicy（バッチ・リスナー）は閉鎖キーを使わない")
    void c_範囲内のPolicyは閉鎖キーを使わない() {
        // (c) は keep-running 一覧に依らない（一覧の不在で赤くならないよう空の一覧で判定する）
        Result result = analyze(scan().entries(), readScopeIn(), parseKeepRunning(""), forbiddenToStop());

        assertThat(result.inScopeUsingClosure())
                .as("範囲内なのに gateKeys に閉鎖キー \"%s\" を持つ入口", CLOSURE_KEY)
                .isEmpty();
    }

    @Test
    @DisplayName("(d) 走査件数の下限: 範囲外 @Scheduled を 90 件以上・範囲内も走査している")
    void d_走査件数が下限以上() {
        Scan scan = scan();
        // (d) は keep-running 一覧に依らない（一覧の不在で赤くならないよう空の一覧で判定する）
        Result result = analyze(scan.entries(), readScopeIn(), parseKeepRunning(""), forbiddenToStop());

        assertThat(scan.sourceCount()).as("走査した .java の総数").isGreaterThan(5_000);
        assertThat(result.outOfScopeScheduled())
                .as("範囲外 @Scheduled の走査件数（退行で 0 件→違反 0 で緑、を防ぐ下限）")
                .hasSizeGreaterThanOrEqualTo(MIN_OUT_OF_SCOPE_SCHEDULED);
        assertThat(result.inScopeEntries())
                .as("範囲内の @Scheduled／@BackgroundFeaturePolicy も走査できていること")
                .isNotEmpty();
        assertThat(scan.stompRefs().stream().filter(StompRef::outOfScope).count())
                .as("範囲外の STOMP 宛先（corkboard・match・emergency・signage・village の少なくとも 5 系統）")
                .isGreaterThanOrEqualTo(5);
    }

    @Test
    @DisplayName("(e) inventory.md 全体合計表の (b) 行（件数・(b'') 閉鎖キー入り SKIP・keep-running）が実測と一致する")
    void e_inventoryのb行が実測と一致する() throws IOException {
        Result result = analyze(scan().entries(), readScopeIn(), readKeepRunning(), forbiddenToStop());
        String inventory = Files.readString(resolve(INVENTORY), StandardCharsets.UTF_8);
        Matcher row = INVENTORY_B_ROW.matcher(inventory);

        assertThat(row.find()).as("inventory.md の全体合計表に (b) の行がある").isTrue();
        assertThat(Integer.parseInt(row.group(1)))
                .as("inventory.md の (b) 範囲外 @Scheduled 件数と実測。ずれたら extract_inventory.py で再生成する")
                .isEqualTo(result.outOfScopeScheduled().size());

        String remark = row.group(2);
        Matcher skip = INVENTORY_B2_SKIP.matcher(remark);
        Matcher keep = INVENTORY_B2_KEEP.matcher(remark);
        assertThat(skip.find())
                .as("(b) 行の備考に「(b'') 閉鎖キー入り SKIP N」がある（実際の備考: %s）", remark.strip())
                .isTrue();
        assertThat(keep.find())
                .as("(b) 行の備考に「keep-running M」がある（実際の備考: %s）", remark.strip())
                .isTrue();
        assertThat(Integer.parseInt(skip.group(1))).as("(b'') 閉鎖キー入り SKIP の件数と実測")
                .isEqualTo(result.closedSkipCount());
        assertThat(Integer.parseInt(keep.group(1))).as("keep-running の件数と実測（範囲外 ALWAYS）")
                .isEqualTo(result.outOfScopeAlwaysCount());
    }

    @Test
    @DisplayName("(f) 範囲外の STOMP 宛先がすべて閉鎖宛先表に当たり、範囲内は当たらず、表に死んだ行が無い")
    void f_範囲外のSTOMP宛先がすべて閉鎖宛先表に当たる() {
        StompResult result = analyzeStomp(scan().stompRefs(), ExtendedScopeStompClosureInterceptor.CLOSED_DESTINATIONS);

        assertThat(result.uncoveredOutOfScope())
                .as("閉鎖宛先表（ExtendedScopeStompClosureInterceptor.CLOSED_DESTINATIONS）に当たらない範囲外の宛先")
                .isEmpty();
        assertThat(result.closedInScope())
                .as("範囲内なのに閉鎖宛先表に当たる宛先（表が広すぎる）")
                .isEmpty();
        assertThat(result.unresolvedOutOfScope())
                .as("範囲外で宛先を解決できない接頭辞だけのリテラル（連結の組み立てが読めない）")
                .isEmpty();
        assertThat(result.userDestinationOutOfScope())
                .as("範囲外の /queue・/user 宛先・convertAndSendToUser（閉鎖宛先表では覆えない）")
                .isEmpty();
        assertThat(result.stalePatterns())
                .as("範囲外の宛先に1つも当たらない閉鎖宛先表の行")
                .isEmpty();
    }

    // =====================================================================
    // 実ファイルを1か所だけ壊した合成入力で赤になること（AC12）
    // =====================================================================

    @Test
    @DisplayName("(AC12) 実ファイルの SKIP から閉鎖キーを1件外すと (a) が赤")
    void 閉鎖キーを1件外すとaが赤() {
        List<PolicyEntry> entries = scan().entries();
        ScopeIn scope = readScopeIn();
        KeepList keep = readKeepRunning();
        PolicyEntry victim = entries.stream()
                .filter(e -> e.scheduled() && !isInScope(e.fqcn(), scope) && "SKIP_WHEN_DISABLED".equals(e.mode())
                        && e.gateKeys().contains(CLOSURE_KEY))
                .findFirst()
                .orElse(null);
        assertThat(victim).as("対照の前提: 閉鎖キー入りの範囲外 SKIP が1件以上ある").isNotNull();

        List<PolicyEntry> mutated = new ArrayList<>(entries);
        mutated.set(mutated.indexOf(victim), new PolicyEntry(victim.fqcn(), victim.method(), true,
                victim.mode(), victim.gateKeys().stream().filter(k -> !CLOSURE_KEY.equals(k)).toList()));

        assertThat(analyze(mutated, scope, keep, forbiddenToStop()).unclosedScheduled())
                .as("閉鎖キーを外した %s を (a) が検出する", victim.key())
                .contains(victim.key());
    }

    @Test
    @DisplayName("(AC12) keep-running 一覧から1件消すと (a)(b) が赤")
    void keep一覧から1件消すと赤() {
        List<PolicyEntry> entries = scan().entries();
        ScopeIn scope = readScopeIn();
        KeepList keep = readKeepRunning();
        assertThat(keep.entries()).as("対照の前提: keep-running 一覧に要素がある").isNotEmpty();

        String victim = keep.entries().keySet().iterator().next();
        Map<String, String> fewer = new LinkedHashMap<>(keep.entries());
        fewer.remove(victim);
        Result after = analyze(entries, scope, new KeepList(fewer, keep.malformed()), forbiddenToStop());

        assertThat(after.unclosedScheduled()).as("keep から消した %s を (a) が検出する", victim).contains(victim);
        assertThat(after.keepViolations()).as("keep から消した %s を (b) も検出する", victim)
                .anySatisfy(v -> assertThat(v).contains(victim));
    }

    @Test
    @DisplayName("(AC12) 閉鎖宛先表から1行外すと (f) が赤")
    void 宛先表から1行外すとfが赤() {
        List<StompRef> refs = scan().stompRefs();
        List<String> table = ExtendedScopeStompClosureInterceptor.CLOSED_DESTINATIONS;
        assertThat(table).as("対照の前提: 閉鎖宛先表に行がある").isNotEmpty();
        assertThat(analyzeStomp(refs, table).uncoveredOutOfScope()).as("対照の前提: 外す前は全件当たる").isEmpty();

        for (String removed : table) {
            List<String> fewer = table.stream().filter(p -> !p.equals(removed)).toList();
            assertThat(analyzeStomp(refs, fewer).uncoveredOutOfScope())
                    .as("宛先表から %s を外すと (f) が当たらない宛先を検出する（各行が必要）", removed)
                    .isNotEmpty();
        }
    }

    // =====================================================================
    // 合成入力の陽性/陰性対照（判定ロジックそのものの試験。実ファイルの状態に依らず緑）
    // =====================================================================

    @Nested
    @DisplayName("合成入力の陽性/陰性対照")
    class SyntheticControls {

        private final ScopeIn scope = new ScopeIn(Set.of("team", "chat"), Set.of());
        private final List<String> forbidden = List.of("com.mannschaft.app.gdpr.**", "**.*PurgeBackfillBatchService");

        private PolicyEntry sched(String fqcn, String method, String mode, String... keys) {
            return new PolicyEntry(fqcn, method, true, mode, List.of(keys));
        }

        @Test
        @DisplayName("陽性: 閉鎖キー入り SKIP・keep 一覧の ALWAYS（K1/K2/F）・範囲内の機能別 SKIP は違反にならない")
        void 陽性() {
            List<PolicyEntry> entries = List.of(
                    sched("com.mannschaft.app.shift.A", "run", "SKIP_WHEN_DISABLED", "FEATURE_SHIFT_ENABLED", CLOSURE_KEY),
                    sched("com.mannschaft.app.gdpr.B", "purge", "ALWAYS"),
                    sched("com.mannschaft.app.chart.ChartPurgeBackfillBatchService", "backfill", "ALWAYS"),
                    sched("com.mannschaft.app.health.H", "poll", "ALWAYS"),
                    sched("com.mannschaft.app.village.V$Inner", "run", "ALWAYS"),
                    sched("com.mannschaft.app.team.T", "run", "SKIP_WHEN_DISABLED", "FEATURE_TEAM_X_ENABLED"),
                    new PolicyEntry("com.mannschaft.app.chat.L", "on", false, "DROP_WHEN_DISABLED",
                            List.of("FEATURE_CHAT_X_ENABLED")));
            KeepList keep = parseKeepRunning("""
                    # コメント
                    com.mannschaft.app.gdpr.B#purge K1
                    com.mannschaft.app.chart.ChartPurgeBackfillBatchService#backfill K1  # 論理削除の backfill
                    com.mannschaft.app.health.H#poll K2

                    com.mannschaft.app.village.V$Inner#run K2 # 備考
                    """);

            Result result = analyze(entries, scope, keep, forbidden);

            assertThat(keep.malformed()).isEmpty();
            assertThat(result.unclosedScheduled()).isEmpty();
            assertThat(result.keepViolations()).isEmpty();
            assertThat(result.inScopeUsingClosure()).isEmpty();
            assertThat(result.outOfScopeScheduled()).hasSize(5);
            assertThat(result.closedSkipCount()).isEqualTo(1);
            assertThat(result.outOfScopeAlwaysCount()).isEqualTo(4);
        }

        @Test
        @DisplayName("陰性(a): 閉鎖キー無し SKIP・宣言なし・keep 外の ALWAYS・DROP は違反")
        void 陰性a() {
            List<PolicyEntry> entries = List.of(
                    sched("com.mannschaft.app.shift.NoClosure", "run", "SKIP_WHEN_DISABLED", "FEATURE_SHIFT_ENABLED"),
                    sched("com.mannschaft.app.shift.NoPolicy", "run", null),
                    sched("com.mannschaft.app.village.NotKept", "run", "ALWAYS"),
                    sched("com.mannschaft.app.brandnewpkg.NewOne", "run", "SKIP_WHEN_DISABLED", "FEATURE_X_ENABLED"));

            Result result = analyze(entries, scope, parseKeepRunning(""), forbidden);

            assertThat(result.unclosedScheduled()).containsExactlyInAnyOrder(
                    "com.mannschaft.app.shift.NoClosure#run",
                    "com.mannschaft.app.shift.NoPolicy#run",
                    "com.mannschaft.app.village.NotKept#run",
                    "com.mannschaft.app.brandnewpkg.NewOne#run");
        }

        @Test
        @DisplayName("陰性(a)(b): 閉鎖キー無しの SKIP を keep 一覧に書いても (a) は通らず、(b) も「ALWAYS でない」と検出する")
        void 陰性a_SKIPをkeepに書く() {
            List<PolicyEntry> entries = List.of(
                    sched("com.mannschaft.app.shift.S", "run", "SKIP_WHEN_DISABLED", "FEATURE_SHIFT_ENABLED"));
            KeepList keep = parseKeepRunning("com.mannschaft.app.shift.S#run K2");

            Result result = analyze(entries, scope, keep, forbidden);

            assertThat(result.unclosedScheduled()).containsExactly("com.mannschaft.app.shift.S#run");
            assertThat(result.keepViolations()).anySatisfy(v -> assertThat(v).contains("com.mannschaft.app.shift.S#run"));
        }

        @Test
        @DisplayName("陰性(b): 実在しない要素・範囲内の要素・区分不正・K1 の取り違え・重複・書式崩れは違反")
        void 陰性b() {
            List<PolicyEntry> entries = List.of(
                    sched("com.mannschaft.app.gdpr.G", "purge", "ALWAYS"),
                    sched("com.mannschaft.app.village.V", "run", "ALWAYS"),
                    sched("com.mannschaft.app.team.InScope", "run", "ALWAYS"),
                    sched("com.mannschaft.app.health.H", "poll", "ALWAYS"));
            KeepList keep = parseKeepRunning("""
                    com.mannschaft.app.gdpr.G#purge K2
                    com.mannschaft.app.village.V#run K1
                    com.mannschaft.app.team.InScope#run K2
                    com.mannschaft.app.health.H#poll X9
                    com.mannschaft.app.ghost.Missing#run K2
                    com.mannschaft.app.health.H#poll K2
                    only-one-token
                    """);

            Result result = analyze(entries, scope, keep, forbidden);

            assertThat(keep.malformed()).as("区分なし・重複は書式違反として拾う").hasSize(2);
            assertThat(String.join("\n", result.keepViolations()))
                    .contains("com.mannschaft.app.gdpr.G#purge")      // FORBIDDEN_TO_STOP に当たるのに K2
                    .contains("com.mannschaft.app.village.V#run")     // 当たらないのに K1
                    .contains("com.mannschaft.app.team.InScope#run")  // 範囲内
                    .contains("X9")                                    // 区分不正
                    .contains("com.mannschaft.app.ghost.Missing#run") // 実在しない
                    .contains("only-one-token");                        // 書式崩れ
        }

        @Test
        @DisplayName("陰性(c): 範囲内の SKIP・DROP が閉鎖キーを使うと違反")
        void 陰性c() {
            List<PolicyEntry> entries = List.of(
                    sched("com.mannschaft.app.team.T", "run", "SKIP_WHEN_DISABLED", CLOSURE_KEY),
                    new PolicyEntry("com.mannschaft.app.chat.L", "on", false, "DROP_WHEN_DISABLED",
                            List.of("FEATURE_CHAT_X_ENABLED", CLOSURE_KEY)));

            Result result = analyze(entries, scope, parseKeepRunning(""), forbidden);

            assertThat(result.inScopeUsingClosure()).containsExactlyInAnyOrder(
                    "com.mannschaft.app.team.T#run", "com.mannschaft.app.chat.L#on");
        }

        @Test
        @DisplayName("抽出: @Schedules コンテナ・入れ子クラス・リスナー・gateKeys の定数式をリフレクションで取り違えない")
        void 抽出はリフレクションで正しい() {
            List<PolicyEntry> entries = extract(Fixture.class);

            assertThat(entries).extracting(PolicyEntry::key, PolicyEntry::scheduled, PolicyEntry::mode, PolicyEntry::gateKeys)
                    .containsExactlyInAnyOrder(
                            org.assertj.core.groups.Tuple.tuple(Fixture.class.getName() + "#twice", true,
                                    "SKIP_WHEN_DISABLED", List.of("FEATURE_SHIFT_ENABLED", CLOSURE_KEY)),
                            org.assertj.core.groups.Tuple.tuple(Fixture.class.getName() + "#undeclared", true,
                                    null, List.of()),
                            org.assertj.core.groups.Tuple.tuple(Fixture.Inner.class.getName() + "#always", true,
                                    "ALWAYS", List.of()),
                            org.assertj.core.groups.Tuple.tuple(Fixture.class.getName() + "#listener", false,
                                    "DROP_WHEN_DISABLED", List.of(CLOSURE_KEY)));
        }

        @Test
        @DisplayName("STOMP 陽性: 書式文字列・連結の頭・@MessageMapping が表に当たり、範囲内は当たらない")
        void stomp陽性() {
            List<StompRef> refs = new ArrayList<>();
            refs.addAll(extractStompRefs("corkboard/X.java", true, """
                    class X { static final String T = "/topic/corkboard/%d";
                      void s() { send("/topic/villages/" + id + "/lobby/presence"); }
                      @MessageMapping("/villages/{villageId}/lobby/presence/join") void j() {}
                      // "/topic/commented/out" はコメントなので対象外
                    }
                    """));
            refs.addAll(extractStompRefs("chat/Y.java", false, """
                    class Y { static final String PREFIX = "/topic/";
                      void s() { send("/topic/channels/" + id); }
                      @MessageMapping("/chat.send") void c() {} }
                    """));
            List<String> table = List.of("/topic/corkboard/*", "/topic/villages/*/lobby/presence",
                    "/app/villages/*/lobby/presence/*");

            StompResult result = analyzeStomp(refs, table);

            assertThat(refs).extracting(StompRef::probe).containsExactlyInAnyOrder(
                    "/topic/corkboard/1", "/topic/villages", "/app/villages/1/lobby/presence/join",
                    "/topic/channels", "/app/chat.send");
            assertThat(result.uncoveredOutOfScope()).isEmpty();
            assertThat(result.closedInScope()).isEmpty();
            assertThat(result.stalePatterns()).isEmpty();
        }

        @Test
        @DisplayName("STOMP 陰性: 表に無い範囲外の宛先・範囲内に当たる広すぎる行・死んだ行は違反")
        void stomp陰性() {
            List<StompRef> refs = new ArrayList<>();
            refs.addAll(extractStompRefs("match/M.java", true, """
                    class M { static final String D = "/topic/matches/%s/live"; }
                    """));
            refs.addAll(extractStompRefs("signage/S.java", true, """
                    class S { void s() { send("/topic/signage/" + id + "/emergency"); } }
                    """));
            refs.addAll(extractStompRefs("chat/C.java", false, """
                    class C { void s() { send("/topic/channels/" + id); } }
                    """));
            List<String> table = List.of("/topic/signage/**", "/topic/**", "/topic/never/used");

            StompResult narrow = analyzeStomp(refs, List.of("/topic/signage/**"));
            StompResult broad = analyzeStomp(refs, table);

            assertThat(narrow.uncoveredOutOfScope()).containsExactly("match/M.java: /topic/matches/1/live");
            assertThat(broad.closedInScope()).containsExactly("chat/C.java: /topic/channels");
            assertThat(broad.stalePatterns()).containsExactly("/topic/never/used");
        }

        @Test
        @DisplayName("STOMP 陰性: 範囲外の接頭辞だけのリテラルは違反、範囲内の接頭辞定数は数えない")
        void stomp接頭辞だけのリテラル() {
            List<StompRef> refs = new ArrayList<>();
            refs.addAll(extractStompRefs("foo/F.java", true, """
                    class F { void s() { send("/topic/" + "foo/" + id); } }
                    """));
            refs.addAll(extractStompRefs("chat/C.java", false, """
                    class C { static final String PREFIX = "/topic/"; }
                    """));

            StompResult result = analyzeStomp(refs, List.of("/topic/**"));

            assertThat(result.unresolvedOutOfScope()).containsExactly("foo/F.java: /topic/");
            assertThat(refs).filteredOn(r -> r.rel().startsWith("chat/")).isEmpty();
        }

        @Test
        @DisplayName("STOMP 陰性: 範囲外の /queue・/user 宛先と convertAndSendToUser は表に覆われず違反")
        void stompユーザー宛先() {
            List<StompRef> refs = new ArrayList<>();
            refs.addAll(extractStompRefs("foo/Q.java", true, """
                    class Q { void s() { send("/queue/foo"); } }
                    """));
            refs.addAll(extractStompRefs("foo/U.java", true, """
                    class U { void s() { template.convertAndSendToUser(name, dest, body); } }
                    """));
            refs.addAll(extractStompRefs("chat/N.java", false, """
                    class N { void s() { template.convertAndSendToUser(name, "/queue/notifications", body); } }
                    """));

            StompResult result = analyzeStomp(refs, List.of("/topic/**", "/queue/**"));

            assertThat(result.userDestinationOutOfScope())
                    .containsExactlyInAnyOrder("foo/Q.java: /queue/foo", "foo/U.java: convertAndSendToUser");
        }

        @Test
        @DisplayName("keep-running の書式: コメント・空行・備考を読み、FQCN#method と区分を取り出す")
        void keepの書式() {
            KeepList parsed = parseKeepRunning("""
                    # 先頭コメント
                      com.mannschaft.app.mail.outbox.EmailOutboxWorker#poll   K1   # 基盤
                    com.mannschaft.app.village.batch.X$Y#run K2
                    """);

            assertThat(parsed.malformed()).isEmpty();
            assertThat(parsed.entries()).containsExactly(
                    Map.entry("com.mannschaft.app.mail.outbox.EmailOutboxWorker#poll", "K1"),
                    Map.entry("com.mannschaft.app.village.batch.X$Y#run", "K2"));
        }
    }

    /** 抽出（リフレクション）の対照に使う合成クラス。本番には存在しない。 */
    @SuppressWarnings("unused")
    static class Fixture {
        private static final String SHIFT = "FEATURE_SHIFT_ENABLED";

        @BackgroundFeaturePolicy(mode = com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode.SKIP_WHEN_DISABLED,
                gateKeys = {SHIFT, "FEATURE_EXTENDED_SCOPE_ENABLED"}, reason = "対照")
        @Scheduled(cron = "0 0 1 * * *")
        @Scheduled(cron = "0 0 2 * * *")
        void twice() {
        }

        @Scheduled(fixedDelay = 1000)
        void undeclared() {
        }

        @BackgroundFeaturePolicy(mode = com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode.DROP_WHEN_DISABLED,
                gateKeys = "FEATURE_EXTENDED_SCOPE_ENABLED", reason = "対照")
        @EventListener
        void listener(Object event) {
        }

        void plain() {
        }

        static class Inner {
            @BackgroundFeaturePolicy(mode = com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode.ALWAYS,
                    reason = "対照")
            @Scheduled(fixedDelay = 1000)
            void always() {
            }
        }
    }

    // =====================================================================
    // 判定ロジック（実ファイル・合成入力で共通）
    // =====================================================================

    /**
     * 背景入口 1 件。
     *
     * @param scheduled {@code @Scheduled}（{@code @Schedules} 含む）なら true、リスナーなら false
     * @param mode      {@code @BackgroundFeaturePolicy#mode()} の名前。宣言が無ければ null
     */
    record PolicyEntry(String fqcn, String method, boolean scheduled, String mode, List<String> gateKeys) {
        String key() {
            return fqcn + "#" + method;
        }
    }

    record KeepList(Map<String, String> entries, List<String> malformed) {
    }

    record Result(Set<String> outOfScopeScheduled,
                  Set<String> inScopeEntries,
                  List<String> unclosedScheduled,
                  List<String> keepViolations,
                  List<String> inScopeUsingClosure,
                  int closedSkipCount,
                  int outOfScopeAlwaysCount) {
    }

    /**
     * STOMP 宛先の参照 1 件。
     *
     * @param probe     照合用に正規化した宛先（{@code %s}・{@code {var}} は {@code 1}）
     * @param truncated 文字列連結の頭（末尾 {@code /}）なら true。表のパターンの「先頭一致」で足りるとする
     */
    record StompRef(String rel, boolean outOfScope, String probe, boolean truncated, Kind kind) {
        /** 参照の種別。NORMAL は宛先表との照合対象、他は範囲外にあれば無条件で違反。 */
        enum Kind { NORMAL, UNRESOLVED_PREFIX, USER_DESTINATION }

        StompRef(String rel, boolean outOfScope, String probe, boolean truncated) {
            this(rel, outOfScope, probe, truncated, Kind.NORMAL);
        }

        String label() {
            return rel + ": " + probe;
        }
    }

    record StompResult(List<String> uncoveredOutOfScope, List<String> closedInScope, List<String> stalePatterns,
                       List<String> unresolvedOutOfScope, List<String> userDestinationOutOfScope) {
    }

    record Scan(List<PolicyEntry> entries, List<StompRef> stompRefs, int sourceCount) {
    }

    static Result analyze(List<PolicyEntry> entries, ScopeIn scope, KeepList keep, List<String> forbiddenToStop) {
        Set<String> outOfScope = new LinkedHashSet<>();
        Set<String> inScope = new LinkedHashSet<>();
        Set<String> outOfScopeAlways = new LinkedHashSet<>();
        List<String> unclosed = new ArrayList<>();
        List<String> inScopeUsing = new ArrayList<>();
        int closedSkip = 0;
        List<Pattern> forbidden = forbiddenToStop.stream().map(BackgroundEntryPolicyDeclarationGuardTest::toRegex).toList();

        for (PolicyEntry e : entries) {
            if (isInScope(e.fqcn(), scope)) {
                inScope.add(e.key());
                if (e.gateKeys().contains(CLOSURE_KEY)) {
                    inScopeUsing.add(e.key());
                }
                continue;
            }
            if (!e.scheduled()) {
                continue;
            }
            outOfScope.add(e.key());
            boolean closedSkipEntry = "SKIP_WHEN_DISABLED".equals(e.mode()) && e.gateKeys().contains(CLOSURE_KEY);
            boolean keptAlways = "ALWAYS".equals(e.mode()) && keep.entries().containsKey(e.key());
            if ("ALWAYS".equals(e.mode())) {
                outOfScopeAlways.add(e.key());
            }
            if (closedSkipEntry) {
                closedSkip++;
            }
            if (!closedSkipEntry && !keptAlways) {
                unclosed.add(e.key());
            }
        }

        List<String> keepViolations = new ArrayList<>();
        keep.malformed().forEach(m -> keepViolations.add("書式違反: " + m));
        for (Map.Entry<String, String> k : keep.entries().entrySet()) {
            String key = k.getKey();
            String category = k.getValue();
            if (!CATEGORIES.contains(category)) {
                keepViolations.add("区分不正（K1/K2 のいずれか。F は A2b で 0 件にした）: " + key + " " + category);
            }
            if (!outOfScopeAlways.contains(key)) {
                keepViolations.add("範囲外 ALWAYS の @Scheduled ではない（実在しない・範囲内・SKIP 等）: " + key);
                continue;
            }
            boolean forbiddenHit = matchesForbidden(key, forbidden);
            if (forbiddenHit && !"K1".equals(category)) {
                keepViolations.add("FORBIDDEN_TO_STOP に当たるのに K1 でない: " + key + " " + category);
            }
            if (!forbiddenHit && "K1".equals(category)) {
                keepViolations.add("FORBIDDEN_TO_STOP に当たらないのに K1: " + key);
            }
        }
        for (String always : outOfScopeAlways) {
            if (!keep.entries().containsKey(always)) {
                keepViolations.add("範囲外 ALWAYS の @Scheduled が keep-running 一覧に無い: " + always);
            }
        }
        return new Result(outOfScope, inScope, unclosed, keepViolations, inScopeUsing, closedSkip,
                outOfScopeAlways.size());
    }

    private static boolean matchesForbidden(String key, List<Pattern> forbidden) {
        String fqcn = key.substring(0, key.indexOf('#'));
        int dollar = fqcn.indexOf('$');
        String outer = dollar < 0 ? fqcn : fqcn.substring(0, dollar);
        return forbidden.stream().anyMatch(p -> p.matcher(fqcn).matches() || p.matcher(outer).matches());
    }

    static boolean isInScope(String fqcn, ScopeIn scope) {
        return scope.packages().contains(topLevelPackage(fqcn));
    }

    static String topLevelPackage(String fqcn) {
        if (!fqcn.startsWith(APP_PACKAGE)) {
            return "";
        }
        String rest = fqcn.substring(APP_PACKAGE.length());
        int dot = rest.indexOf('.');
        return dot < 0 ? "" : rest.substring(0, dot);
    }

    static KeepList parseKeepRunning(String text) {
        Map<String, String> entries = new LinkedHashMap<>();
        List<String> malformed = new ArrayList<>();
        for (String raw : text.split("\\R")) {
            String line = raw.strip();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            int remark = line.indexOf(" #");
            if (remark >= 0) {
                line = line.substring(0, remark).strip();
            }
            String[] tokens = line.split("\\s+");
            if (tokens.length != 2 || !tokens[0].contains("#")) {
                malformed.add(raw.strip());
                continue;
            }
            if (entries.putIfAbsent(tokens[0], tokens[1]) != null) {
                malformed.add("重複: " + raw.strip());
            }
        }
        return new KeepList(entries, malformed);
    }

    /** クラス（入れ子を含む）の {@code @Scheduled}・リスナー・{@code @BackgroundFeaturePolicy} 付きメソッドを取り出す。 */
    static List<PolicyEntry> extract(Class<?> type) {
        List<PolicyEntry> out = new ArrayList<>();
        Method[] methods;
        try {
            methods = type.getDeclaredMethods();
        } catch (LinkageError e) {
            throw new IllegalStateException("メソッドを読めない: " + type.getName(), e);
        }
        for (Method m : methods) {
            if (m.isSynthetic() || m.isBridge()) {
                continue;
            }
            boolean scheduled = m.getAnnotationsByType(Scheduled.class).length > 0;
            boolean listener = AnnotatedElementUtils.hasAnnotation(m, EventListener.class);
            BackgroundFeaturePolicy policy = m.getAnnotation(BackgroundFeaturePolicy.class);
            if (!scheduled && !listener && policy == null) {
                continue;
            }
            out.add(new PolicyEntry(type.getName(), m.getName(), scheduled,
                    policy == null ? null : policy.mode().name(),
                    policy == null ? List.of() : Arrays.asList(policy.gateKeys())));
        }
        for (Class<?> nested : type.getDeclaredClasses()) {
            out.addAll(extract(nested));
        }
        return out;
    }

    static List<StompRef> extractStompRefs(String rel, boolean outOfScope, String source) {
        String masked = maskCommentsOnly(source);
        List<StompRef> refs = new ArrayList<>();
        Matcher lit = STRING_LITERAL.matcher(masked);
        while (lit.find()) {
            String value = lit.group(1);
            // 接頭辞そのもの（"/topic/" 等。relay の振り分け定数など）は宛先を名指さないので数えない。
            // 数えると連結の頭（末尾 "/"）として matchStart され、/topic/** 配下の全パターンが「範囲内に当たる」と誤検出される。
            if (STOMP_PREFIXES.contains(value)) {
                // 範囲内の接頭辞定数は数えない。範囲外で接頭辞だけが出たら、宛先を解決できないので違反にする
                if (outOfScope) {
                    refs.add(new StompRef(rel, true, value, false, StompRef.Kind.UNRESOLVED_PREFIX));
                }
            } else if (STOMP_PREFIXES.stream().anyMatch(value::startsWith)) {
                if (outOfScope && (value.startsWith("/queue/") || value.startsWith("/user/"))) {
                    // /queue・/user 系は購読ごとのユーザー宛先で、閉鎖宛先表（/topic・/app）では覆えない
                    refs.add(new StompRef(rel, true, value, false, StompRef.Kind.USER_DESTINATION));
                } else {
                    refs.add(toRef(rel, outOfScope, value));
                }
            }
        }
        if (outOfScope && CONVERT_AND_SEND_TO_USER.matcher(masked).find()) {
            refs.add(new StompRef(rel, true, "convertAndSendToUser", false, StompRef.Kind.USER_DESTINATION));
        }
        Matcher mapping = MESSAGE_MAPPING.matcher(masked);
        while (mapping.find()) {
            Matcher inner = STRING_LITERAL.matcher(mapping.group(1));
            while (inner.find()) {
                String value = inner.group(1);
                refs.add(toRef(rel, outOfScope, "/app" + (value.startsWith("/") ? value : "/" + value)));
            }
        }
        return refs;
    }

    private static StompRef toRef(String rel, boolean outOfScope, String destination) {
        String normalized = destination.replaceAll("%[sd]", "1").replaceAll("\\{[^}]*}", "1");
        boolean truncated = normalized.endsWith("/");
        String probe = truncated ? normalized.substring(0, normalized.length() - 1) : normalized;
        return new StompRef(rel, outOfScope, probe, truncated);
    }

    static StompResult analyzeStomp(List<StompRef> refs, List<String> table) {
        List<String> uncovered = new ArrayList<>();
        List<String> closedInScope = new ArrayList<>();
        List<String> unresolved = new ArrayList<>();
        List<String> userDestinations = new ArrayList<>();
        Set<String> used = new LinkedHashSet<>();
        for (StompRef ref : refs) {
            if (ref.kind() == StompRef.Kind.UNRESOLVED_PREFIX) {
                unresolved.add(ref.label());
                continue;
            }
            if (ref.kind() == StompRef.Kind.USER_DESTINATION) {
                userDestinations.add(ref.label());
                continue;
            }
            List<String> hits = table.stream().filter(p -> hits(p, ref)).toList();
            if (ref.outOfScope()) {
                if (hits.isEmpty()) {
                    uncovered.add(ref.label());
                }
                used.addAll(hits);
            } else if (!hits.isEmpty()) {
                closedInScope.add(ref.label());
            }
        }
        List<String> stale = table.stream().filter(p -> !used.contains(p)).toList();
        return new StompResult(uncovered, closedInScope, stale, unresolved, userDestinations);
    }

    private static boolean hits(String pattern, StompRef ref) {
        return ref.truncated() ? PATHS.matchStart(pattern, ref.probe()) : PATHS.match(pattern, ref.probe());
    }

    // =====================================================================
    // 実ファイルの読み込み
    // =====================================================================

    private static Scan cachedScan;

    private static synchronized Scan scan() {
        if (cachedScan == null) {
            cachedScan = freshScan();
        }
        return cachedScan;
    }

    private static Scan freshScan() {
        Path root = resolve(APP_ROOT);
        ScopeIn scope = readScopeIn();
        List<PolicyEntry> entries = new ArrayList<>();
        List<StompRef> refs = new ArrayList<>();
        int[] count = {0};
        ClassLoader loader = EarlyReleaseBackgroundClosureGuardTest.class.getClassLoader();
        try (Stream<Path> paths = Files.walk(root)) {
            paths.filter(Files::isRegularFile)
                    .filter(p -> p.toString().endsWith(".java"))
                    .sorted()
                    .forEach(p -> {
                        count[0]++;
                        String rel = root.relativize(p).toString().replace('\\', '/');
                        String fqcn = APP_PACKAGE + rel.substring(0, rel.length() - ".java".length()).replace('/', '.');
                        if (rel.endsWith("package-info.java")) {
                            return;
                        }
                        String text;
                        try {
                            text = Files.readString(p, StandardCharsets.UTF_8);
                        } catch (IOException e) {
                            throw new UncheckedIOException(e);
                        }
                        if (text.contains("Scheduled") || text.contains("BackgroundFeaturePolicy")) {
                            try {
                                entries.addAll(extract(Class.forName(fqcn, false, loader)));
                            } catch (ClassNotFoundException e) {
                                throw new IllegalStateException("ソースに対応するクラスが無い: " + fqcn, e);
                            }
                        }
                        if (text.contains("\"/topic/") || text.contains("\"/app/") || text.contains("\"/queue/")
                                || text.contains("\"/user/") || text.contains("convertAndSendToUser")
                                || text.contains("MessageMapping")
                                || text.contains("SubscribeMapping")) {
                            boolean outOfScope = !scope.packages().contains(topLevelOf(rel));
                            refs.addAll(extractStompRefs(rel, outOfScope, text));
                        }
                    });
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return new Scan(List.copyOf(entries), List.copyOf(refs), count[0]);
    }

    private static String topLevelOf(String rel) {
        int slash = rel.indexOf('/');
        return slash < 0 ? "" : rel.substring(0, slash);
    }

    private static List<String> forbiddenToStop() {
        return BackgroundEntryPolicyDeclarationGuardTest.FORBIDDEN_TO_STOP;
    }

    private static ScopeIn readScopeIn() {
        Path path = resolve(SCOPE_IN);
        assertThat(path).as("範囲内パッケージ一覧の正本 %s が存在する", SCOPE_IN).exists();
        try {
            return EarlyReleaseClosureGuardTest.parseScopeIn(Files.readString(path, StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static KeepList readKeepRunning() {
        Path path = resolve(KEEP_RUNNING);
        assertThat(path)
                .as("範囲外で閉鎖中も動かし続ける @Scheduled の一覧 %s が存在する（書式はクラス Javadoc）", KEEP_RUNNING)
                .exists();
        try {
            return parseKeepRunning(Files.readString(path, StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** リポジトリルート基準のパスを、Gradle の作業ディレクトリ（backend/）からでもルートからでも解決する。 */
    private static Path resolve(Path fromRepoRoot) {
        for (Path base : List.of(Paths.get(".."), Paths.get("."))) {
            Path candidate = base.resolve(fromRepoRoot).normalize();
            if (Files.exists(candidate)) {
                return candidate;
            }
        }
        return Paths.get("..").resolve(fromRepoRoot).normalize();
    }
}
