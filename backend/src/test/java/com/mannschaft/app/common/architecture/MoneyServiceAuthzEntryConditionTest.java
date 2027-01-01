package com.mannschaft.app.common.architecture;

import com.mannschaft.app.common.architecture.MoneyServiceAuthzEntryArchTest.MoneyKind;
import com.mannschaft.app.common.architecture.MoneyServiceAuthzEntryArchTest.Rules;
import com.mannschaft.app.common.architecture.fixtures.moneyauthz.MoneyDelegatingVerifier;
import com.mannschaft.app.common.architecture.fixtures.moneyauthz.MoneyFixtureAccessGuard;
import com.mannschaft.app.common.architecture.fixtures.moneyauthz.MoneyFixtureLedgerAccessPolicy;
import com.mannschaft.app.common.architecture.fixtures.moneyauthz.MoneyFixtureLedgerAuthorizer;
import com.mannschaft.app.common.architecture.fixtures.moneyauthz.MoneyWave4ContrastController;
import com.mannschaft.moneyauthzfixture.client.QuoteBoxedClient;
import com.mannschaft.moneyauthzfixture.client.QuotePrimitiveClient;
import com.mannschaft.moneyauthzfixture.client.RateBookClient;
import com.mannschaft.moneyauthzfixture.client.SettlerClient;
import com.mannschaft.moneyauthzfixture.pay.EntryTargetService;
import com.mannschaft.moneyauthzfixture.pay.FeePolicy;
import com.mannschaft.moneyauthzfixture.pay.FeePolicyService;
import com.mannschaft.moneyauthzfixture.pay.FormatService;
import com.mannschaft.moneyauthzfixture.pay.Handler;
import com.mannschaft.moneyauthzfixture.pay.InheritedSettlerService;
import com.mannschaft.moneyauthzfixture.pay.LaunchEntryService;
import com.mannschaft.moneyauthzfixture.pay.LongSettlerSupport;
import com.mannschaft.moneyauthzfixture.pay.LongHandlerService;
import com.mannschaft.moneyauthzfixture.pay.OrphanCandidateService;
import com.mannschaft.moneyauthzfixture.pay.QuoteService;
import com.mannschaft.moneyauthzfixture.pay.RateBook;
import com.mannschaft.moneyauthzfixture.pay.RateBookService;
import com.mannschaft.moneyauthzfixture.pay.Settler;
import com.tngtech.archunit.ArchConfiguration;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.JavaMethod;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.EvaluationResult;
import com.tngtech.archunit.library.freeze.FreezingArchRule;
import com.tngtech.archunit.library.freeze.TextFileBasedViolationStore;
import com.tngtech.archunit.library.freeze.ViolationStore;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 金銭系 Service の認可経由の番人（{@link MoneyServiceAuthzEntryArchTest}・CMP-261012-2337）の自己試験
 * （陣立て書 第3.1版 AC-1・AC-2 の fixture 版と AC-6 (a)〜(h)。(i) は {@code ArchUnitFreezeStoreIntegritySelfTest}）。
 *
 * <p><b>番人が緑であることは、番人が守っていることの証明にならない。</b>本クラスは検体のパッケージ
 * （{@code com.mannschaft.moneyauthzfixture} と {@code ..architecture.fixtures.moneyauthz}）だけを取り込み、本番と同じ判定処理に
 * fixture の表（{@link #BASE}）を渡して、陽性対照（壊れた形を検出する）と陰性対照（正しい形を誤検出しない）を対で置く。
 * 期待は凍結キーの完全な文字列で書く（キーの形式は AC-5 で固定されているため）。</p>
 *
 * <p>試練の時点では番人本体が雛形（{@link UnsupportedOperationException}）なので、本クラスの試験は未実装を理由に赤になる。</p>
 */
@DisplayName("金銭系 Service の認可経由の番人（CMP-261012-2337）の自己試験")
@Tag(ArchUnitTestTag.ARCHUNIT)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MoneyServiceAuthzEntryConditionTest {

    private static final String ROOT = "com.mannschaft.moneyauthzfixture";
    private static final String PAY = ROOT + ".pay";
    private static final String SHOP = ROOT + ".shop";
    private static final String CATALOG = ROOT + ".catalog";
    private static final String WEB = ROOT + ".web";
    private static final String CLIENT = ROOT + ".client";
    private static final String APP_FIXTURES = "com.mannschaft.app.common.architecture.fixtures.moneyauthz";

    private static final String LONG = "java.lang.Long";
    private static final String TARGET = PAY + ".EntryTargetService";
    private static final String ENTRY = WEB + ".EntryJudgementController";
    private static final String SHARED = WEB + ".SharedHelperController";
    private static final String BOUNDARY = WEB + ".AttributionBoundaryController";
    private static final String CONTRAST = APP_FIXTURES + ".MoneyWave4ContrastController";

    private static final String SHOP_LEDGER = SHOP + ".ShopLedgerEntity";
    private static final String SHOP_NOTE = SHOP + ".ShopNoteEntity";
    private static final String SHOP_UNSTORED = SHOP + ".ShopUnstoredEntity";
    private static final String SHOP_ARCHIVE = SHOP + ".ShopArchiveEntity";
    private static final String CATALOG_ITEM = CATALOG + ".CatalogItemEntity";

    /** fixture の表。登録簿・除外表・M-A がすべて健全で、{@code registryProblems}・{@code coverageProblems} が空になる。 */
    static final Rules BASE = new Rules(
        "com.mannschaft",
        Set.of(PAY),
        Set.of(SHOP_LEDGER),
        Map.of(
            SHOP_UNSTORED, "検体: Repository の無い Entity（登録簿に載せると AC-1 で赤）",
            SHOP_ARCHIVE, "検体: Service が Repository を持たない Entity（これだけを登録簿に載せると M-B が 0 件）",
            CATALOG_ITEM, "検体: 表示用の価格で、金銭の移動が無い"));

    private JavaClasses fixtures;
    private List<String> cachedViolations;

    @BeforeAll
    void importFixtures() {
        // 検体のパッケージだけを取り込む（本番の取り込み ProductionClasses とは独立）。
        fixtures = new ClassFileImporter().importPackages(ROOT, APP_FIXTURES);
    }

    /** fixture 全体の違反の行（試験ごとに赤の理由が見えるよう、@BeforeAll ではなく初回の参照で求める）。 */
    private List<String> violations() {
        if (cachedViolations == null) {
            cachedViolations = MoneyServiceAuthzEntryArchTest.violations(fixtures, BASE);
        }
        return cachedViolations;
    }

    // ─────────────────────────────────────────────────────────────
    // AC-6 (a) γ の陽性（2149 型）と、自己認可の陰性
    // ─────────────────────────────────────────────────────────────

    @Nested
    @DisplayName("AC-6(a) γ: 本番に呼び出し元が無い、認可なしの金銭メソッド")
    class Orphan {

        @Test
        @DisplayName("2149 型（認可なし・呼び出し元ゼロ・ID だけを受け取る）を違反にする")
        void 型2149を検出する() {
            assertThat(violations()).contains(orphan(PAY + ".OrphanCandidateService", "deleteRate", LONG));
        }

        @Test
        @DisplayName("同じクラスの中からだけ呼ばれるものも違反にする")
        void 同じクラスの中だけの呼び出しは救済しない() {
            assertThat(violations()).contains(orphan(PAY + ".OrphanCandidateService", "sameClassOnly", LONG));
        }

        @Test
        @DisplayName("M-B（登録簿の Entity の Repository を持つ Service）の認可なしメソッドも違反にする")
        void MBも対象にする() {
            assertThat(violations()).contains(orphan(SHOP + ".ShopLedgerService", "adjust", LONG));
            assertThat(linesAbout(SHOP + ".ShopLedgerService.adjustAuthorized(")).isEmpty();
        }

        @Test
        @DisplayName("@PreAuthorize・@AuthorizedInService（メソッド・クラス）・ラムダの中の認可・新しい集合の認可クラスは違反にしない")
        void 自己認可を持つものは違反にしない() {
            for (String method : List.of("preAuthorized", "authorizedInService", "authorizedInsideLambda",
                    "authorizedByAccessPolicy", "authorizedByAuthorizer")) {
                assertThat(linesAbout(PAY + ".OrphanCandidateService." + method + "(")).as(method).isEmpty();
            }
            assertThat(linesAbout(PAY + ".ClassLevelPreAuthorizedService.")).isEmpty();
            assertThat(linesAbout(PAY + ".ClassLevelAuthorizedInServiceService.")).isEmpty();
        }

        @Test
        @DisplayName("境界: 自己認可の BFS は深さ 2 で届けば合格、深さ 3 でしか届かなければ認可なし")
        void 自己認可の深さの境界() {
            assertThat(linesAbout(PAY + ".OrphanCandidateService.selfAuthorizedAtDepthTwo(")).isEmpty();
            assertThat(violations()).contains(
                orphan(PAY + ".OrphanCandidateService", "selfAuthorizedOnlyAtDepthThree", LONG));
        }

        @Test
        @DisplayName("金銭系でない @Service（M-A の外・Repository なし／名前の先頭だけ同じパッケージ）は違反にしない")
        void 金銭系でないServiceは対象外() {
            assertThat(linesAbout(SHOP + ".ShopPlainService.")).isEmpty();
            assertThat(linesAbout(ROOT + ".payroll.")).isEmpty();
        }
    }

    // ─────────────────────────────────────────────────────────────
    // AC-6 (b) β1 の陽性: 別のクラス経由の認可は局所の認可にならない
    // ─────────────────────────────────────────────────────────────

    @Test
    @DisplayName("AC-6(b) 別の部品経由で認可に届いた後に認可なしの金銭メソッドを直接呼ぶ EP は β1 違反（Wave4 では合格のまま）")
    void 別クラス経由の認可は局所の認可にならない() {
        assertThat(violations()).contains(
            entry(CONTRAST, "viaDelegatedAuthorization", List.of(LONG), TARGET, "charge", List.of(LONG)));
        assertThat(AuthzControllerGuardArchTest.hasAuthorizationSignal(
            contrastMethod("viaDelegatedAuthorization")))
            .as("同じ検体が Wave4 の判定では合格になる（Wave4 が見ない穴を β1 が見る）").isTrue();
    }

    // ─────────────────────────────────────────────────────────────
    // AC-6 (c) 陰性・起動注釈
    // ─────────────────────────────────────────────────────────────

    @Nested
    @DisplayName("AC-6(c) 違反にしない形と、付随注釈だけのもの")
    class Negatives {

        @Test
        @DisplayName("起動注釈（@Scheduled・@BatchEndpoint・@TransactionalEventListener・@EventListener・@KafkaListener・@RabbitListener・@PostConstruct・@PreDestroy）は付随注釈の有無によらず違反にしない")
        void 起動注釈は違反にしない() {
            for (String method : List.of("scheduledSweep(", "scheduledWithLock(", "batchSweep(", "batchWithLock(",
                    "onCommitted(", "onEvent(", "onKafkaMessage(", "onRabbitMessage(", "warmUp(", "shutDown(")) {
                assertThat(linesAbout(PAY + ".LaunchEntryService." + method)).as(method).isEmpty();
            }
        }

        @Test
        @DisplayName("起動注釈は 8 種類の FQN を固定の優先順で持つ（Kafka・RabbitMQ の FQN の削除・誤記を検知する）")
        void 起動注釈の8種類のFQNと固定順() {
            assertThat(MoneyServiceAuthzEntryArchTest.LAUNCH_ANNOTATIONS).containsExactly(
                "org.springframework.scheduling.annotation.Scheduled",
                "com.mannschaft.app.admin.batch.BatchEndpoint",
                "org.springframework.transaction.event.TransactionalEventListener",
                "org.springframework.context.event.EventListener",
                "org.springframework.kafka.annotation.KafkaListener",
                "org.springframework.amqp.rabbit.annotation.RabbitListener",
                "jakarta.annotation.PostConstruct",
                "jakarta.annotation.PreDestroy");
        }

        @Test
        @DisplayName("@KafkaListener・@RabbitListener（試験のソースの同名 FQN の代役）を起動入口として扱う")
        void KafkaとRabbitは起動入口() {
            JavaClasses launch = new ClassFileImporter().importClasses(LaunchEntryService.class);
            List<String> lines = MoneyServiceAuthzEntryArchTest.violations(launch, BASE);
            assertThat(lines).noneMatch(line -> line.contains(".onKafkaMessage(") || line.contains(".onRabbitMessage("));
            assertThat(lines).as("同じ取り込みで付随注釈だけのものは違反になる（空振りでない）")
                .contains(orphan(PAY + ".LaunchEntryService", "lockOnly"));
        }

        @Test
        @DisplayName("付随注釈（@SchedulerLock・@Async・@PodLocalScheduled・@BatchEndpointExempt）だけでは起動の根拠にならず違反にする")
        void 付随注釈だけは違反にする() {
            String launch = PAY + ".LaunchEntryService";
            assertThat(violations()).contains(
                orphan(launch, "lockOnly"), orphan(launch, "asyncOnly"),
                orphan(launch, "podLocalOnly"), orphan(launch, "batchExemptOnly"));
        }

        @Test
        @DisplayName("interface の宣言に呼び出し元がある実装は救済する（呼び出し元を外すと違反になる）")
        void interfaceの宣言の呼び出しで救済する() {
            assertThat(linesAbout(PAY + ".FeePolicyService.")).isEmpty();
            JavaClasses withoutClient = new ClassFileImporter().importClasses(FeePolicyService.class, FeePolicy.class);
            assertThat(MoneyServiceAuthzEntryArchTest.violations(withoutClient, BASE))
                .contains(orphan(PAY + ".FeePolicyService", "compute", LONG));
        }

        @Test
        @DisplayName("メソッド参照だけで使われるものは救済する（参照する部品を外すと違反になる）")
        void メソッド参照で救済する() {
            assertThat(linesAbout(PAY + ".FormatService.")).isEmpty();
            JavaClasses withoutReference = new ClassFileImporter().importClasses(FormatService.class);
            assertThat(MoneyServiceAuthzEntryArchTest.violations(withoutReference, BASE))
                .contains(orphan(PAY + ".FormatService", "format", LONG));
        }

        @Test
        @DisplayName("認可する Facade 経由の EP は違反にしない。Controller と Facade から呼ばれる金銭メソッドは γ にもならない")
        void Facade経由は違反にしない() {
            assertThat(linesAbout(ENTRY + ".viaFacade(")).isEmpty();
            assertThat(linesAbout(TARGET + ".")).as("呼び出し元を持つ金銭メソッドは γ にならない").isEmpty();
        }

        @Test
        @DisplayName("EP の局所の認可（本体・ラムダの中・@PreAuthorize（メソッド・クラス）・マーカー 4 種）があれば β1 にしない")
        void 局所の認可があれば違反にしない() {
            for (String ep : List.of("guardedInBody(", "preAuthorized(", "markedAuthorizedInService(",
                    "markedAuthorizedByPathConfig(", "markedIntentionallyPublic(", "markedSelfScoped(",
                    "guardedInsideLambda(", "callsSelfAuthorizedTarget(")) {
                assertThat(linesAbout(ENTRY + "." + ep)).as(ep).isEmpty();
            }
            assertThat(linesAbout(WEB + ".ClassLevelPreAuthorizedController.")).isEmpty();
        }

        @Test
        @DisplayName("局所の認可が無い EP は β1 違反にする（ラムダの中からの呼び出しは名前の部分の EP に帰属させる）")
        void 局所の認可が無ければ違反にする() {
            assertThat(violations()).contains(
                entry(ENTRY, "plain", List.of(LONG), TARGET, "charge", List.of(LONG)),
                entry(ENTRY, "callsInsideLambda", List.of(LONG), TARGET, "charge", List.of(LONG)));
            assertThat(violations()).noneMatch(line -> line.contains("lambda$"));
        }
    }

    // ─────────────────────────────────────────────────────────────
    // AC-6 (d) 境界値と EP への帰属
    // ─────────────────────────────────────────────────────────────

    @Nested
    @DisplayName("AC-6(d) 境界値と EP への帰属")
    class Attribution {

        @Test
        @DisplayName("同じクラスの helper は深さ 3 で認可に届けば合格、深さ 4 でしか届かなければ違反")
        void helperの深さの境界() {
            assertThat(linesAbout(ENTRY + ".helperAuthorizedAtDepthThree(")).isEmpty();
            assertThat(violations()).contains(
                entry(ENTRY, "helperAuthorizedOnlyAtDepthFour", List.of(LONG), TARGET, "charge", List.of(LONG)));
        }

        @Test
        @DisplayName("複数の EP が共有する helper は EP ごとに 1 組と数え、認可の無い EP だけを違反にする（キーは EP の署名）")
        void 共有helperはEPごとに判定する() {
            assertThat(violations()).contains(entry(SHARED, "openLoad", List.of(LONG), TARGET, "fee", List.of(LONG)));
            assertThat(linesAbout(SHARED + ".authorizedLoad(")).isEmpty();
            assertThat(linesAbout(SHARED + ".load(")).as("helper の名前をキーに出さない").isEmpty();
        }

        @Test
        @DisplayName("helper へのメソッド参照（this::helper）も逆に辿って EP に帰属させる")
        void メソッド参照のhelperもEPに帰属させる() {
            assertThat(violations()).contains(
                entry(SHARED, "openConvert", List.of("java.util.List"), TARGET, "fee", List.of(LONG)));
            assertThat(linesAbout(SHARED + ".authorizedConvert(")).isEmpty();
            assertThat(linesAbout(SHARED + ".convert(")).isEmpty();
        }

        @Test
        @DisplayName("境界1: Controller 自身の public でない Mapping メソッド（上流に EP が無い）は帰属できない → 違反")
        void publicでないMappingは帰属不能の違反() {
            assertThat(unattributedEntryLines("hiddenMapping")).hasSize(1);
            assertThat(MoneyServiceAuthzEntryArchTest.unattributedEntryCalls(fixtures, BASE))
                .anyMatch(call -> call.contains("hiddenMapping"));
        }

        @Test
        @DisplayName("境界2: Controller の中の、Controller 注釈の無い入れ子クラスの Mapping メソッドは帰属できない → 違反")
        void 入れ子クラスのMappingは帰属不能の違反() {
            assertThat(unattributedEntryLines("nestedMapping")).hasSize(1);
            assertThat(MoneyServiceAuthzEntryArchTest.unattributedEntryCalls(fixtures, BASE))
                .anyMatch(call -> call.contains("nestedMapping"));
        }

        @Test
        @DisplayName("境界3: 独立した非 Controller クラスの Mapping メソッドは β1 の対象外（違反にも帰属不能にもならない）")
        void 独立した非ControllerのMappingは対象外() {
            assertThat(violations()).noneMatch(line -> line.contains("StandaloneMappingHolder"));
            assertThat(MoneyServiceAuthzEntryArchTest.unattributedEntryCalls(fixtures, BASE))
                .noneMatch(call -> call.contains("StandaloneMappingHolder"));
        }

        @Test
        @DisplayName("境界4: Mapping でない helper は逆に辿った正規の EP に帰属し、その EP の局所の認可で判定する")
        void helperは正規のEPに帰属する() {
            assertThat(violations()).contains(
                entry(BOUNDARY, "openHelperEntry", List.of(LONG), TARGET, "charge", List.of(LONG)));
            assertThat(linesAbout(BOUNDARY + ".guardedHelperEntry(")).isEmpty();
            assertThat(linesAbout(BOUNDARY + ".viaHelper(")).isEmpty();
        }

        @Test
        @DisplayName("fixture 全体で帰属できない呼び出しは境界1・境界2の 2 件だけ（正規の EP に届くものを帰属不能にしない）")
        void 帰属できない呼び出しは2件だけ() {
            List<String> unattributed = MoneyServiceAuthzEntryArchTest.unattributedEntryCalls(fixtures, BASE);
            assertThat(unattributed).hasSize(2);
            assertThat(unattributed).noneMatch(call -> call.contains("viaHelper") || call.contains("load(")
                || call.contains("convert(") || call.contains("HelperEntry"));
        }

        private List<String> unattributedEntryLines(String origin) {
            String targetPart = " [MONEY-ENTRY] directly calls unauthorized money service method "
                + TARGET + ".charge(" + LONG + ") without local authorization";
            return violations().stream()
                .filter(line -> line.startsWith(BOUNDARY))
                .filter(line -> line.contains(origin + "("))
                .filter(line -> line.endsWith(targetPart))
                .toList();
        }
    }

    // ─────────────────────────────────────────────────────────────
    // AC-6 (e) 署名の精度
    // ─────────────────────────────────────────────────────────────

    @Nested
    @DisplayName("AC-6(e) 署名の精度（オーバーロード・継承・default／static・bridge）")
    class Signatures {

        @Test
        @DisplayName("interface の default メソッドは対象に含め、interface の static メソッドは対象から外す")
        void defaultは含めstaticは外す() {
            assertThat(violations()).contains(orphan(PAY + ".FeePolicy", "feeHint", LONG));
            assertThat(violations()).noneMatch(line -> line.contains("baseFee("));
        }

        @Test
        @DisplayName("interface の宣言にも呼び出しが無い実装は違反にする（interface の実装を一律に除外しない）")
        void 呼ばれないinterfaceの実装は違反() {
            assertThat(violations()).contains(orphan(PAY + ".RetrievalPortService", "retrieve", "java.lang.String"));
        }

        @Test
        @DisplayName("上書きせずに継承した public メソッドも対象にする（キーは宣言クラス）")
        void 継承したメソッドも対象() {
            assertThat(violations()).contains(orphan(PAY + ".LedgerSupport", "purge", LONG));
        }

        @Test
        @DisplayName("総称 override は bridge が覆う上位型の宣言を経由した呼び出しで救済し、bridge 自体は対象にしない")
        void bridgeを経由した呼び出しで救済する() {
            assertThat(linesAbout(PAY + ".LongHandlerService.")).isEmpty();
            assertThat(violations()).noneMatch(line -> line.contains("handle(java.lang.Object)"));
            JavaClasses withoutCaller = new ClassFileImporter().importClasses(LongHandlerService.class, Handler.class);
            List<String> lines = MoneyServiceAuthzEntryArchTest.violations(withoutCaller, BASE);
            assertThat(lines).contains(orphan(PAY + ".LongHandlerService", "handle", LONG));
            assertThat(lines).noneMatch(line -> line.contains("handle(java.lang.Object)"));
        }

        @Test
        @DisplayName("実装先 interface の static と同名・同引数のインスタンスメソッドは、static への呼び出しで救済しない（検分 高-1）")
        void interfaceのstaticと同じ署名のインスタンスメソッド() {
            assertThat(violations()).contains(orphan(PAY + ".RateBookService", "rate", LONG));
            assertThat(violations()).noneMatch(line -> line.startsWith(PAY + ".RateBook.rate("));
            JavaClasses withClient = new ClassFileImporter()
                .importClasses(RateBookService.class, RateBook.class, RateBookClient.class);
            assertThat(MoneyServiceAuthzEntryArchTest.violations(withClient, BASE))
                .as("static だけを呼ぶ部品があっても γ のまま")
                .contains(orphan(PAY + ".RateBookService", "rate", LONG));
        }

        @Test
        @DisplayName("親クラスが具体化した総称 override を継承する金銭 Service は、親の bridge が覆う上位型の宣言経由の呼び出しで救済する（検分 高-2）")
        void 継承した総称overrideのbridgeで救済する() {
            String support = PAY + ".LongSettlerSupport";
            assertThat(violations()).noneMatch(line -> line.startsWith(support + ".settle(")
                && line.contains(MoneyServiceAuthzEntryArchTest.ORPHAN_TAG));
            assertThat(violations()).noneMatch(line -> line.contains("settle(java.lang.Object)"));
            JavaClasses withClient = new ClassFileImporter().importClasses(
                InheritedSettlerService.class, LongSettlerSupport.class, Settler.class, SettlerClient.class);
            assertThat(MoneyServiceAuthzEntryArchTest.violations(withClient, BASE))
                .as("上位型経由の本番の呼び出しがあれば γ にしない").isEmpty();
            JavaClasses withoutCaller = new ClassFileImporter().importClasses(
                InheritedSettlerService.class, LongSettlerSupport.class, Settler.class);
            assertThat(MoneyServiceAuthzEntryArchTest.violations(withoutCaller, BASE))
                .as("呼び出し元を外すと γ になる（対照）")
                .containsExactly(orphan(support, "settle", LONG));
        }

        @Test
        @DisplayName("親クラスの bridge が覆う上位型の宣言を Controller が局所の認可なしに呼ぶと β1 違反にする（検分 高-2）")
        void 継承した総称overrideのbridgeをβ1の照合に反映する() {
            assertThat(violations()).contains(entry(WEB + ".SettlerEntryController", "settleViaInterface",
                List.of(LONG), PAY + ".LongSettlerSupport", "settle", List.of(LONG)));
        }

        @Test
        @DisplayName("配列の引数型は JavaClass#getName() の表記でキーにする（[J・[Ljava.lang.String;・[[I。検分 中-1・AC-5）")
        void 配列の引数型はgetNameの表記() {
            assertThat(violations()).contains(orphan(PAY + ".ArrayParameterService", "split",
                "[J", "[Ljava.lang.String;", "[[I"));
        }

        @Test
        @DisplayName("名前と引数の個数が同じで型だけが違うオーバーロード（Long と long）は別のメソッドとして判定する")
        void オーバーロードを引数型で区別する() {
            assertThat(linesAbout(PAY + ".QuoteService.")).as("両方に呼び出し元がある").isEmpty();
            assertThat(quoteLines(QuoteBoxedClient.class)).containsExactly(orphan(PAY + ".QuoteService", "quote", "long"));
            assertThat(quoteLines(QuotePrimitiveClient.class)).containsExactly(orphan(PAY + ".QuoteService", "quote", LONG));
            assertThat(quoteLines()).containsExactly(
                orphan(PAY + ".QuoteService", "quote", LONG), orphan(PAY + ".QuoteService", "quote", "long"));
        }

        private List<String> quoteLines(Class<?>... callers) {
            List<Class<?>> classes = new ArrayList<>(List.of(QuoteService.class));
            classes.addAll(List.of(callers));
            return MoneyServiceAuthzEntryArchTest.violations(
                    new ClassFileImporter().importClasses(classes), BASE).stream()
                .filter(line -> line.startsWith(PAY + ".QuoteService."))
                .toList();
        }
    }

    // ─────────────────────────────────────────────────────────────
    // 凍結キーとルールの形
    // ─────────────────────────────────────────────────────────────

    @Nested
    @DisplayName("AC-5 凍結キーとルールの形")
    class Keys {

        @Test
        @DisplayName("ルール説明は固定の文言で、違反の行は violations と一致する")
        void ルールの説明と違反の行() {
            ArchRule rule = MoneyServiceAuthzEntryArchTest.rule(BASE);
            assertThat(rule.getDescription()).isEqualTo(
                "money service methods must not be callable without authorization (CMP-261012-2337)");
            assertThat(MoneyServiceAuthzEntryArchTest.RULE_DESCRIPTION).isEqualTo(rule.getDescription());
            EvaluationResult result = rule.evaluate(fixtures);
            assertThat(result.getFailureReport().getDetails()).containsExactlyInAnyOrderElementsOf(violations());
        }

        @Test
        @DisplayName("違反の行は 1 違反 1 行・自然順・重複なしで、2 形式のどちらかに一致し、行番号を含まない")
        void キーの形式() {
            assertThat(violations()).isNotEmpty();
            assertThat(violations()).isSorted();
            assertThat(new HashSet<>(violations())).hasSameSizeAs(violations());
            assertThat(violations()).allMatch(line -> line.matches(ORPHAN_ROW) || line.matches(ENTRY_ROW), "2 形式のどちらか");
            assertThat(violations()).noneMatch(line -> line.matches(".*\\.java:[0-9]+.*"));
        }
    }

    // ─────────────────────────────────────────────────────────────
    // AC-6 (f) 凍結の効き目（所有する一時ストア）
    // ─────────────────────────────────────────────────────────────

    @Nested
    @DisplayName("AC-6(f) 凍結の効き目（一時ストア）")
    class Freezing {

        @TempDir
        Path storeDir;

        @Test
        @DisplayName("ストアに無い新しい違反は赤で、ストアへ追加されない")
        void 新しい違反は赤() {
            assertThat(ArchConfiguration.get().getProperty("freeze.refreeze")).isEqualTo("false");
            ArchRule rule = MoneyServiceAuthzEntryArchTest.rule(BASE);
            ViolationStore store = ownedStore(storeDir);
            FreezingArchRule frozen = FreezingArchRule.freeze(rule).persistIn(store);

            assertThat(frozen.evaluate(quoteClasses(QuoteBoxedClient.class)).hasViolation()).isFalse();
            assertThat(store.getViolations(rule)).containsExactly(orphan(PAY + ".QuoteService", "quote", "long"));

            JavaClasses withNewViolation = quoteClasses();
            assertThat(frozen.evaluate(withNewViolation).hasViolation()).isTrue();
            assertThatThrownBy(() -> frozen.check(withNewViolation)).isInstanceOf(AssertionError.class);
            assertThat(store.getViolations(rule)).doesNotContain(orphan(PAY + ".QuoteService", "quote", LONG));
        }

        @Test
        @DisplayName("既知の違反が解消されるとストアが縮小する")
        void 解消でストアが縮小する() {
            ArchRule rule = MoneyServiceAuthzEntryArchTest.rule(BASE);
            ViolationStore store = ownedStore(storeDir);
            FreezingArchRule frozen = FreezingArchRule.freeze(rule).persistIn(store);

            assertThat(frozen.evaluate(quoteClasses(QuoteBoxedClient.class)).hasViolation()).isFalse();
            assertThat(store.getViolations(rule)).hasSize(1);
            assertThat(frozen.evaluate(quoteClasses(QuoteBoxedClient.class, QuotePrimitiveClient.class))
                .hasViolation()).isFalse();
            assertThat(store.getViolations(rule)).isEmpty();
        }

        @Test
        @DisplayName("既知の違反を別のオーバーロード（long → java.lang.Long）に置き換えると、新しい違反として赤になる")
        void 別のオーバーロードへの置換は新しい違反() {
            ArchRule rule = MoneyServiceAuthzEntryArchTest.rule(BASE);
            ViolationStore store = ownedStore(storeDir);
            FreezingArchRule frozen = FreezingArchRule.freeze(rule).persistIn(store);

            assertThat(frozen.evaluate(quoteClasses(QuoteBoxedClient.class)).hasViolation()).isFalse();
            EvaluationResult replaced = frozen.evaluate(quoteClasses(QuotePrimitiveClient.class));
            assertThat(replaced.hasViolation()).isTrue();
            assertThat(replaced.getFailureReport().getDetails())
                .anyMatch(line -> line.contains(orphan(PAY + ".QuoteService", "quote", LONG)));
            assertThat(store.getViolations(rule))
                .doesNotContain(orphan(PAY + ".QuoteService", "quote", LONG))
                .doesNotContain(orphan(PAY + ".QuoteService", "quote", "long"));
        }

        private JavaClasses quoteClasses(Class<?>... callers) {
            List<Class<?>> classes = new ArrayList<>(List.of(QuoteService.class));
            classes.addAll(List.of(callers));
            return new ClassFileImporter().importClasses(classes);
        }
    }

    // ─────────────────────────────────────────────────────────────
    // AC-1・AC-2（fixture 版）・AC-6 (g)
    // ─────────────────────────────────────────────────────────────

    @Nested
    @DisplayName("AC-1・AC-2・AC-6(g) 定義・登録簿・網羅性（fixture）")
    class Registry {

        @Test
        @DisplayName("健全な表では登録簿・網羅性の不備が無い（陰性対照）")
        void 健全な表は通る() {
            assertThat(MoneyServiceAuthzEntryArchTest.registryProblems(fixtures, BASE)).isEmpty();
            assertThat(MoneyServiceAuthzEntryArchTest.coverageProblems(fixtures, BASE)).isEmpty();
        }

        @Test
        @DisplayName("M-A はパッケージの下の @Service 具象クラス、M-B は登録簿の Repository を持つ @Service")
        void 金銭系Serviceの定義() {
            Map<String, MoneyKind> services = MoneyServiceAuthzEntryArchTest.moneyServices(fixtures, BASE);
            assertThat(services).containsEntry(PAY + ".OrphanCandidateService", MoneyKind.M_A)
                .containsEntry(PAY + ".EntryTargetService", MoneyKind.M_A)
                .containsEntry(PAY + ".InheritingLedgerService", MoneyKind.M_A)
                .containsEntry(SHOP + ".ShopLedgerService", MoneyKind.M_B);
            assertThat(services).doesNotContainKeys(
                SHOP + ".ShopPlainService", ROOT + ".payroll.PayrollService", PAY + ".LedgerSupport",
                PAY + ".FeePolicy", PAY + ".Handler", ENTRY, CLIENT + ".EntryChargeFacade");
        }

        @Test
        @DisplayName("AC-2 の母集団は M-A の外にある、金額の型で金額らしい名前の列を持つ @Entity")
        void 母集団() {
            assertThat(MoneyServiceAuthzEntryArchTest.moneyEntityPopulation(fixtures, BASE))
                .containsExactlyInAnyOrder(SHOP_LEDGER, SHOP_UNSTORED, SHOP_ARCHIVE, CATALOG_ITEM);
        }

        @Test
        @DisplayName("AC-1: 登録簿が空なら赤")
        void 登録簿が空なら赤() {
            assertThat(registryProblems(rules(Set.of(), BASE.excludedEntities()))).isNotEmpty();
        }

        @Test
        @DisplayName("AC-1: 登録したエンティティが存在しなければ赤")
        void 存在しないエンティティは赤() {
            String missing = SHOP + ".MissingLedgerEntity";
            assertThat(registryProblems(rules(Set.of(SHOP_LEDGER, missing), BASE.excludedEntities())))
                .anyMatch(problem -> problem.contains(missing));
        }

        @Test
        @DisplayName("AC-1: 登録したエンティティが金額の型の列を持たなければ赤")
        void 金額の型が無いエンティティは赤() {
            assertThat(registryProblems(rules(Set.of(SHOP_LEDGER, SHOP_NOTE), BASE.excludedEntities())))
                .anyMatch(problem -> problem.contains(SHOP_NOTE));
        }

        @Test
        @DisplayName("AC-1: 登録したエンティティを型引数に持つ Repository が 0 件なら赤")
        void Repositoryが無いエンティティは赤() {
            Map<String, String> exclusions = new HashMap<>(BASE.excludedEntities());
            exclusions.remove(SHOP_UNSTORED);
            assertThat(registryProblems(rules(Set.of(SHOP_LEDGER, SHOP_UNSTORED), exclusions)))
                .anyMatch(problem -> problem.contains(SHOP_UNSTORED));
        }

        @Test
        @DisplayName("AC-1: M-B が 0 件なら赤（同じエンティティでも M-B が 1 件以上あれば通る）")
        void MBが0件なら赤() {
            Map<String, String> exclusions = new HashMap<>(BASE.excludedEntities());
            exclusions.remove(SHOP_ARCHIVE);
            exclusions.put(SHOP_LEDGER, "検体: この試験だけ登録簿から外す");
            Rules archiveOnly = rules(Set.of(SHOP_ARCHIVE), exclusions);
            assertThat(MoneyServiceAuthzEntryArchTest.moneyServices(fixtures, archiveOnly))
                .doesNotContainValue(MoneyKind.M_B);
            assertThat(registryProblems(archiveOnly)).isNotEmpty();

            Map<String, String> withLedger = new HashMap<>(BASE.excludedEntities());
            withLedger.remove(SHOP_ARCHIVE);
            assertThat(registryProblems(rules(Set.of(SHOP_LEDGER, SHOP_ARCHIVE), withLedger))).isEmpty();
        }

        @Test
        @DisplayName("AC-1: M-A のパッケージのどれかで該当するクラスが 0 件なら赤")
        void MAのパッケージが空なら赤() {
            String vacant = ROOT + ".vacant";
            Rules rules = new Rules(BASE.appRootPackage(), Set.of(PAY, vacant), BASE.moneyEntities(),
                BASE.excludedEntities());
            assertThat(MoneyServiceAuthzEntryArchTest.registryProblems(fixtures, rules))
                .anyMatch(problem -> problem.contains(vacant));
        }

        @Test
        @DisplayName("AC-2: 母集団のエンティティが登録簿にも除外表にも無ければ赤")
        void 未分類は赤() {
            Map<String, String> exclusions = new HashMap<>(BASE.excludedEntities());
            exclusions.remove(CATALOG_ITEM);
            assertThat(coverageProblems(rules(BASE.moneyEntities(), exclusions)))
                .anyMatch(problem -> problem.contains(CATALOG_ITEM));
        }

        @Test
        @DisplayName("AC-2: 除外の理由が空白なら赤")
        void 理由が空白なら赤() {
            Map<String, String> exclusions = new HashMap<>(BASE.excludedEntities());
            exclusions.put(CATALOG_ITEM, "  ");
            assertThat(coverageProblems(rules(BASE.moneyEntities(), exclusions)))
                .anyMatch(problem -> problem.contains(CATALOG_ITEM));
        }

        @Test
        @DisplayName("AC-2: もう母集団に無い除外（不在・金額の列が無い・M-A の中）は古い除外として赤")
        void 古い除外は赤() {
            for (String stale : List.of(SHOP + ".MissingEntity", SHOP_NOTE, PAY + ".PayLedgerEntity")) {
                Map<String, String> exclusions = new HashMap<>(BASE.excludedEntities());
                exclusions.put(stale, "検体: 古い除外");
                assertThat(coverageProblems(rules(BASE.moneyEntities(), exclusions))).as(stale)
                    .anyMatch(problem -> problem.contains(stale));
            }
        }

        private Rules rules(Set<String> registry, Map<String, String> exclusions) {
            return new Rules(BASE.appRootPackage(), BASE.coreMoneyPackages(), registry, exclusions);
        }

        private List<String> registryProblems(Rules rules) {
            return MoneyServiceAuthzEntryArchTest.registryProblems(fixtures, rules);
        }

        private List<String> coverageProblems(Rules rules) {
            return MoneyServiceAuthzEntryArchTest.coverageProblems(fixtures, rules);
        }
    }

    // ─────────────────────────────────────────────────────────────
    // AC-6 (h) 認可クラスの集合と、既存の番人の判定の不変
    // ─────────────────────────────────────────────────────────────

    @Nested
    @DisplayName("AC-6(h) 認可クラスの集合（新しい番人だけ *AccessPolicy・*Authorizer を加え、Wave4・W6b は変えない）")
    class AuthorizationClasses {

        @Test
        @DisplayName("*AccessPolicy・*Authorizer を直接呼ぶ EP は Wave4 では不合格のまま、新しい番人では局所の認可として扱う")
        void 新しい語尾はWave4では不合格のまま() {
            for (String ep : List.of("viaAccessPolicy", "viaAuthorizer")) {
                assertThat(AuthzControllerGuardArchTest.hasAuthorizationSignal(contrastMethod(ep)))
                    .as("Wave4 の判定は変わらない: " + ep).isFalse();
                assertThat(linesAbout(CONTRAST + "." + ep + "(")).as("新しい番人では合格: " + ep).isEmpty();
            }
        }

        @Test
        @DisplayName("新しい番人の集合は Wave4 の語尾と *AccessPolicy・*Authorizer を含み、認可でない部品を含まない")
        void 新しい番人の集合() {
            assertThat(isAuthorization(MoneyFixtureAccessGuard.class)).isTrue();
            assertThat(isAuthorization(MoneyFixtureLedgerAccessPolicy.class)).isTrue();
            assertThat(isAuthorization(MoneyFixtureLedgerAuthorizer.class)).isTrue();
            assertThat(isAuthorization(MoneyDelegatingVerifier.class)).isFalse();
            assertThat(isAuthorization(EntryTargetService.class)).isFalse();
            assertThat(isAuthorization(OrphanCandidateService.class)).isFalse();
        }

        @Test
        @DisplayName("W6b の authzClasses() は今の 8 つの FQN のままで、そのすべてと Wave4 の正準 2 クラスが新しい番人の集合に含まれる")
        void W6bの集合は不変で新しい集合に含まれる() throws ClassNotFoundException {
            Set<String> w6b = AuthzTxFacadeRegistryArchTest.RULES.authzClasses();
            assertThat(w6b).containsExactlyInAnyOrder(
                "com.mannschaft.app.common.AccessControlService",
                "com.mannschaft.app.common.ScopeConcealingAccessGate",
                "com.mannschaft.app.chat.service.ChatChannelAccessGuard",
                "com.mannschaft.app.shift.service.ShiftManageAccessGate",
                "com.mannschaft.app.reservation.service.ReservationManageAccessGate",
                // CMP-261217-1436: 募集管理の門（AuthzTxFacadeRegistryArchTest の認可クラスに登録）
                "com.mannschaft.app.recruitment.service.RecruitmentManageAccessGate",
                "com.mannschaft.app.shiftbudget.service.ShiftBudgetScopeAccessPolicy",
                "com.mannschaft.app.shiftbudget.service.ShiftBudgetSummaryAccessPolicy");
            Set<String> required = new HashSet<>(w6b);
            required.add("com.mannschaft.app.common.visibility.ContentVisibilityChecker");
            List<Class<?>> classes = new ArrayList<>();
            for (String fqn : required) {
                classes.add(Class.forName(fqn));
            }
            JavaClasses imported = new ClassFileImporter().importClasses(classes);
            Set<String> notIncluded = required.stream()
                .filter(fqn -> !MoneyServiceAuthzEntryArchTest.isAuthorizationClass(imported.get(fqn)))
                .collect(Collectors.toSet());
            assertThat(notIncluded).isEmpty();
        }

        private boolean isAuthorization(Class<?> type) {
            return MoneyServiceAuthzEntryArchTest.isAuthorizationClass(fixtures.get(type));
        }
    }

    // ─────────────────────────────────────────────────────────────
    // 補助
    // ─────────────────────────────────────────────────────────────

    /** 引数型の参照型の FQN（入れ子は {@code $}）。 */
    private static final String QUALIFIED = "(?:[a-z][\\p{javaJavaIdentifierPart}$]*\\.)+"
        + "[\\p{javaJavaIdentifierStart}$][\\p{javaJavaIdentifierPart}$]*";
    /** 引数型: 参照型の FQN・プリミティブ型・配列（{@code JavaClass#getName()} の表記。例 {@code [J}・{@code [Ljava.lang.String;}）。 */
    private static final String PARAMETER = "(?:" + QUALIFIED + "|boolean|byte|char|short|int|long|float|double"
        + "|\\[{1,255}(?:[ZBCSIJFD]|L" + QUALIFIED + ";))";
    /** γ の凍結キーの形式（AC-5）。 */
    static final String SIGNATURE = "[\\p{javaJavaIdentifierPart}.$]+\\.[\\p{javaJavaIdentifierPart}$]+"
        + "\\((?:" + PARAMETER + "(?:, " + PARAMETER + ")*)?\\)";
    static final String ORPHAN_ROW = SIGNATURE
        + " \\[MONEY-ORPHAN] is a money service method without authorization and without production callers";
    static final String ENTRY_ROW = SIGNATURE + " \\[MONEY-ENTRY] directly calls unauthorized money service method "
        + SIGNATURE + " without local authorization";

    static String orphan(String declaringClass, String method, String... parameterTypes) {
        return declaringClass + "." + method + "(" + String.join(", ", parameterTypes) + ") [MONEY-ORPHAN] "
            + "is a money service method without authorization and without production callers";
    }

    static String entry(String controller, String endpoint, List<String> endpointParameters,
            String service, String method, List<String> methodParameters) {
        return controller + "." + endpoint + "(" + String.join(", ", endpointParameters) + ") [MONEY-ENTRY] "
            + "directly calls unauthorized money service method "
            + service + "." + method + "(" + String.join(", ", methodParameters) + ") without local authorization";
    }

    /** 指定の接頭辞（{@code クラス.メソッド(} など）で始まる違反の行。 */
    private List<String> linesAbout(String prefix) {
        return violations().stream().filter(line -> line.startsWith(prefix)).toList();
    }

    private JavaMethod contrastMethod(String name) {
        return fixtures.get(MoneyWave4ContrastController.class).getMethod(name, Long.class);
    }

    /** {@link MoneyServiceAuthzEntryArchTest#rule} を所有する一時ディレクトリだけで凍結する（{@code ArchUnitFreezeMechanismSelfTest} と同じ型）。 */
    private static ViolationStore ownedStore(Path storeDir) {
        TextFileBasedViolationStore delegate = new TextFileBasedViolationStore(description -> "money-fixture");
        return new ViolationStore() {
            @Override
            public void initialize(Properties ignoredGlobalProperties) {
                Properties ownedProperties = new Properties();
                ownedProperties.setProperty("default.path", storeDir.toString());
                ownedProperties.setProperty("default.allowStoreCreation", "true");
                ownedProperties.setProperty("default.allowStoreUpdate", "true");
                delegate.initialize(ownedProperties);
            }

            @Override
            public boolean contains(ArchRule rule) {
                return delegate.contains(rule);
            }

            @Override
            public void save(ArchRule rule, List<String> violations) {
                delegate.save(rule, violations);
            }

            @Override
            public List<String> getViolations(ArchRule rule) {
                return delegate.getViolations(rule);
            }
        };
    }
}
