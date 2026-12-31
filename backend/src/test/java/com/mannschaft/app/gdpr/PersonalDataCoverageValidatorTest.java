package com.mannschaft.app.gdpr;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.mannschaft.app.gdpr.PersonalDataCoverageValidator.CategoryScan;
import com.mannschaft.app.gdpr.service.PersonalDataCollector;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.test.util.ReflectionTestUtils;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.lang.management.ThreadMXBean;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.BDDMockito.given;

@ExtendWith(MockitoExtension.class)
@DisplayName("PersonalDataCoverageValidator 単体テスト")
class PersonalDataCoverageValidatorTest {

    // abstract にしておくと実際のクラスパス走査の候補にならず、他の起動テストの照合結果を汚さない
    @PersonalData(category = "alpha")
    private abstract static class AlphaData {
    }

    @PersonalData(category = "beta")
    private abstract static class BetaData {
    }

    private static final List<String> FIXTURES = List.of(AlphaData.class.getName(), BetaData.class.getName());
    private static final String[] KNOWN_CATEGORIES = {"account", "audit_logs", "chat_messages", "charts"};
    private static final String UNLOADABLE = "com.mannschaft.app.gdpr.NoSuchPersonalData";

    @Mock
    private PersonalDataCollector personalDataCollector;

    @Mock
    private ApplicationArguments applicationArguments;

    private final Logger logger = (Logger) LoggerFactory.getLogger(PersonalDataCoverageValidator.class);
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    private final AtomicInteger scanCount = new AtomicInteger();
    private Level originalLevel;

    @BeforeEach
    void startCapture() {
        originalLevel = logger.getLevel();
        logger.setLevel(Level.DEBUG);
        logs.start();
        logger.addAppender(logs);
    }

    @AfterEach
    void stopCapture() {
        logger.detachAppender(logs);
        logger.setLevel(originalLevel);
    }

    /** テストごとに独立した走査を作り、静的な保持を共有しない。 */
    private CategoryScan countingScan(Supplier<Collection<String>> classNames) {
        return new CategoryScan(() -> {
            scanCount.incrementAndGet();
            return classNames.get();
        });
    }

    private PersonalDataCoverageValidator validator(CategoryScan scan) {
        return new PersonalDataCoverageValidator(personalDataCollector, scan);
    }

    private List<String> messages(Level level) {
        return List.copyOf(logs.list).stream()
                .filter(event -> event.getLevel() == level)
                .map(ILoggingEvent::getFormattedMessage)
                .toList();
    }

    @Nested
    @DisplayName("run")
    class Run {

        @Test
        @DisplayName("正常系: 実際のクラスパス走査で既知のカテゴリが見つかる")
        void 正常_実走査_既知のカテゴリが見つかる() {
            CategoryScan realScan = new CategoryScan(PersonalDataCoverageValidator::findCandidateClassNames);

            assertThat(realScan.categories()).contains(KNOWN_CATEGORIES);
        }

        @Test
        @DisplayName("正常系: 登録が空なら実走査で見つかったカテゴリをERRORログに出す（例外はスローしない）")
        void 正常_登録なし_実走査のカテゴリがERROR() {
            given(personalDataCollector.getCategoryKeys()).willReturn(Set.of());
            CategoryScan realScan = new CategoryScan(PersonalDataCoverageValidator::findCandidateClassNames);

            assertThatCode(() -> validator(realScan).run(applicationArguments))
                    .doesNotThrowAnyException();

            assertThat(messages(Level.ERROR)).singleElement().asString().contains(KNOWN_CATEGORIES);
        }
    }

    @Nested
    @DisplayName("走査結果の使い回し")
    class ScanReuse {

        @Test
        @DisplayName("AC-1: 2回の起動で走査は1回だけ")
        void 二回実行しても走査は一回() {
            given(personalDataCollector.getCategoryKeys()).willReturn(Set.of("alpha", "beta"));
            CategoryScan scan = countingScan(() -> FIXTURES);

            validator(scan).run(applicationArguments);
            validator(scan).run(applicationArguments);

            assertThat(scanCount).hasValue(1);
            assertThat(messages(Level.INFO)).hasSize(2).allMatch(message -> message.contains("2件"));
        }

        @Test
        @DisplayName("AC-1: 同時に実行しても走査は1回で、完全な結果だけが共有される")
        void 同時実行でも走査は一回で完全な結果() throws Exception {
            given(personalDataCollector.getCategoryKeys()).willReturn(Set.of("alpha", "beta"));
            CountDownLatch scanning = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            CategoryScan scan = countingScan(() -> {
                scanning.countDown();
                await(release);
                return FIXTURES;
            });
            List<Throwable> failures = new CopyOnWriteArrayList<>();
            Thread first = new Thread(() -> validator(scan).run(applicationArguments));
            Thread second = new Thread(() -> validator(scan).run(applicationArguments));
            first.setUncaughtExceptionHandler((thread, e) -> failures.add(e));
            second.setUncaughtExceptionHandler((thread, e) -> failures.add(e));

            first.start();
            try {
                await(scanning);
                second.start();
                // 2本目が走査中の1本目とのロック待ちに入ったのを確かめてから、走査を先へ進める
                awaitBlockedBy(second, first);
            } finally {
                release.countDown();
            }
            first.join(10_000);
            second.join(10_000);

            assertThat(first.isAlive()).isFalse();
            assertThat(second.isAlive()).isFalse();
            assertThat(failures).isEmpty();
            assertThat(scanCount).hasValue(1);
            assertThat(messages(Level.ERROR)).isEmpty();
            assertThat(messages(Level.INFO)).hasSize(2).allMatch(message -> message.contains("2件"));
        }

        @Test
        @DisplayName("AC-1: 本番用コンストラクタで作った Validator は同じ走査を共有する")
        void 本番用コンストラクタは走査を共有() {
            Object first = ReflectionTestUtils.getField(
                    new PersonalDataCoverageValidator(personalDataCollector), "categoryScan");
            Object second = ReflectionTestUtils.getField(
                    new PersonalDataCoverageValidator(personalDataCollector), "categoryScan");

            assertThat(first).isNotNull().isSameAs(second);
        }

        @Test
        @DisplayName("AC-1b: クラスを読めなかった回の結果は保持せず、次回に走査し直す")
        void 読めないクラスがあった回は保持しない() {
            given(personalDataCollector.getCategoryKeys()).willReturn(Set.of("alpha", "beta"));
            List<String> withUnloadable = List.of(AlphaData.class.getName(), UNLOADABLE);
            CategoryScan scan = countingScan(() -> scanCount.get() == 1 ? withUnloadable : FIXTURES);

            validator(scan).run(applicationArguments);
            validator(scan).run(applicationArguments);
            validator(scan).run(applicationArguments);

            assertThat(scanCount).hasValue(2);
            assertThat(messages(Level.WARN)).singleElement().asString().contains(UNLOADABLE);
            assertThat(messages(Level.INFO)).hasSize(3);
            assertThat(messages(Level.INFO).get(0)).contains("1件");
            assertThat(messages(Level.INFO).get(2)).contains("2件");
        }

        @Test
        @DisplayName("AC-1b: 走査の例外はそのまま伝わり、次回に走査し直す")
        void 走査の例外は伝わり保持しない() {
            given(personalDataCollector.getCategoryKeys()).willReturn(Set.of("alpha", "beta"));
            IllegalStateException failure = new IllegalStateException("走査失敗");
            CategoryScan scan = countingScan(() -> {
                if (scanCount.get() == 1) {
                    throw failure;
                }
                return FIXTURES;
            });

            assertThatThrownBy(() -> validator(scan).run(applicationArguments)).isSameAs(failure);
            validator(scan).run(applicationArguments);

            assertThat(scanCount).hasValue(2);
            assertThat(messages(Level.INFO)).singleElement().asString().contains("2件");
        }
    }

    @Nested
    @DisplayName("登録内容との照合")
    class Matching {

        @Test
        @DisplayName("AC-2: 照合は毎回その起動の登録内容で行う")
        void 二回目だけ漏れありなら二回目だけERROR() {
            given(personalDataCollector.getCategoryKeys())
                    .willReturn(Set.of("alpha", "beta"), Set.of("alpha"));
            CategoryScan scan = countingScan(() -> FIXTURES);

            validator(scan).run(applicationArguments);
            assertThat(messages(Level.ERROR)).isEmpty();
            validator(scan).run(applicationArguments);

            assertThat(messages(Level.ERROR)).singleElement().asString().contains("[beta]");
        }

        @Test
        @DisplayName("AC-2b: 対象カテゴリ0件なら正常終了する")
        void 対象ゼロ件は正常終了() {
            given(personalDataCollector.getCategoryKeys()).willReturn(Set.of());

            validator(countingScan(List::of)).run(applicationArguments);

            assertThat(messages(Level.ERROR)).isEmpty();
            assertThat(messages(Level.INFO)).singleElement().asString().contains("0件");
        }

        @Test
        @DisplayName("AC-2b: 登録0件で対象があれば全件を漏れとして出す")
        void 登録ゼロ件は全件が漏れ() {
            given(personalDataCollector.getCategoryKeys()).willReturn(Set.of());

            validator(countingScan(() -> FIXTURES)).run(applicationArguments);

            assertThat(messages(Level.ERROR)).singleElement().asString().contains("alpha", "beta");
        }
    }

    @Test
    @DisplayName("コンストラクタが2つあっても Spring が Bean を生成できる")
    void Springが生成できる() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            // singleton として直接登録し、mock への永続化コンテキスト注入を避ける
            context.getBeanFactory().registerSingleton("personalDataCollector", personalDataCollector);
            context.register(PersonalDataCoverageValidator.class);
            context.refresh();

            assertThat(context.getBean(PersonalDataCoverageValidator.class)).isNotNull();
        }
    }

    private static void awaitBlockedBy(Thread waiting, Thread owner) throws InterruptedException {
        ThreadMXBean threads = ManagementFactory.getThreadMXBean();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            ThreadInfo info = threads.getThreadInfo(waiting.threadId());
            if (info != null && info.getThreadState() == Thread.State.BLOCKED
                    && info.getLockOwnerId() == owner.threadId()) {
                return;
            }
            Thread.sleep(10);
        }
        throw new AssertionError("2本目がロック待ち（BLOCKED）に入らなかった: " + waiting.getState());
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("待ち合わせが時間切れ");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
