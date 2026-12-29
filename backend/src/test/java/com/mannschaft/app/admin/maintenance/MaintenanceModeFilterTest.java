package com.mannschaft.app.admin.maintenance;

import com.fasterxml.jackson.databind.json.JsonMapper;
import com.mannschaft.app.admin.SystemOperationMode;
import com.mannschaft.app.admin.entity.MaintenanceModeStateEntity;
import com.mannschaft.app.admin.filter.MaintenanceModeFilter;
import com.mannschaft.app.admin.repository.AdminMaintenanceScheduleRepository;
import com.mannschaft.app.admin.repository.MaintenanceModeStateRepository;
import com.mannschaft.app.admin.service.MaintenanceModeStateHolder;
import com.mannschaft.app.common.i18n.EarlyErrorResponseWriter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * CMP-261224-2207 試練: 実サーバーでは起こしにくい条件での遮断（AC-2・20）。
 *
 * <p>TRACE や未知のメソッドは Spring Security の StrictHttpFirewall が先に 400 にするため、Filter を直接動かす。
 * 起動直後の障害は、共有 context では作れないため、DB と Valkey だけを差し替えた {@link MaintenanceModeStateHolder} で作る。</p>
 */
@DisplayName("稼働モード: フィルター単体（許可外のメソッド・一度も読めていないとき）")
class MaintenanceModeFilterTest {

    private final MaintenanceModeStateRepository states = mock(MaintenanceModeStateRepository.class);
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    @SuppressWarnings("unchecked")
    private final ValueOperations<String, String> valkey = mock(ValueOperations.class);
    private MaintenanceModeStateHolder holder;
    private MaintenanceModeFilter filter;

    @BeforeEach
    void setUp() {
        given(redis.opsForValue()).willReturn(valkey);
        holder = new MaintenanceModeStateHolder(states, mock(AdminMaintenanceScheduleRepository.class), redis,
                JsonMapper.builder().findAndAddModules().build(), Clock.systemUTC());
        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        beans.addBean("holder", holder);
        filter = new MaintenanceModeFilter(beans.getBeanProvider(MaintenanceModeStateHolder.class),
                beans.getBeanProvider(EarlyErrorResponseWriter.class));
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"TRACE", "PROPFIND", "CONNECT", "get"})
    @DisplayName("AC-2: 閲覧のみの間、GET・HEAD・OPTIONS 以外のメソッドはすべて 503")
    void AC2_許可外のメソッドは止まる(String method) throws Exception {
        givenDb(SystemOperationMode.READ_ONLY);

        assertBlocked(method, "/api/v1/todos/my", MaintenanceModeFixture.READ_ONLY_CODE);
        assertPassed("GET", "/api/v1/todos/my");
        assertPassed("HEAD", "/api/v1/todos/my");
        assertPassed("OPTIONS", "/api/v1/todos/my");
    }

    @Test
    @DisplayName("AC-20: 起動後に一度も状態を読めていないときは全面停止として扱う")
    void AC20_一度も読めていなければ全面停止() throws Exception {
        givenNothingReadable();

        assertBlocked("GET", "/api/v1/todos/my", MaintenanceModeFixture.MAINTENANCE_CODE);
        assertBlocked("POST", "/api/v1/todos", MaintenanceModeFixture.MAINTENANCE_CODE);
    }

    @ParameterizedTest(name = "{0} {1}")
    @CsvSource({"POST, /api/v1/auth/login", "POST, /api/v1/auth/2fa/validate",
            "POST, /api/v1/auth/webauthn/login/complete", "PUT, /api/v1/system-admin/maintenance-mode",
            "GET, /actuator/health", "OPTIONS, /api/v1/todos", "GET, /api/v1/public/maintenance-status"})
    @DisplayName("AC-20: 一度も状態を読めていなくても、復旧に使う経路は通る")
    void AC20_読めない間も復旧経路は通る(String method, String path) throws Exception {
        givenNothingReadable();
        assertBlocked("GET", "/api/v1/todos/my", MaintenanceModeFixture.MAINTENANCE_CODE);

        assertPassed(method, path);
    }

    @Test
    @DisplayName("AC-20: 読めなかった結果は長く持たず、短い間隔で読み直す。間隔の中では読みに行かない")
    void AC20_読めなければ短い間隔で読み直す() throws Exception {
        givenNothingReadable();
        for (int i = 0; i < 5; i++) {
            assertBlocked("GET", "/api/v1/todos/my", MaintenanceModeFixture.MAINTENANCE_CODE);
        }
        verify(states, times(1)).findSingleton();

        reset(states);
        givenDb(SystemOperationMode.NORMAL);
        await().atMost(Duration.ofSeconds(3)).untilAsserted(() -> assertPassed("GET", "/api/v1/todos/my"));
    }

    @Test
    @Timeout(20)
    @DisplayName("AC-20: 読み直しに時間がかかっている間、ほかの要求は待たずに直前の状態で進む")
    void AC20_読み直しは1スレッドだけが待つ() throws Exception {
        givenDb(SystemOperationMode.NORMAL);
        assertPassed("GET", "/api/v1/todos/my");
        CountDownLatch reading = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        given(valkey.get(anyString())).willAnswer(call -> {
            reading.countDown();
            release.await(15, TimeUnit.SECONDS);
            throw new QueryTimeoutException("Valkey が応答しない");
        });
        holder.expire();
        CompletableFuture<SystemOperationMode> slow = CompletableFuture.supplyAsync(() -> holder.current().mode());
        try {
            assertThat(reading.await(5, TimeUnit.SECONDS)).as("1スレッドが読みに行っている").isTrue();

            CompletableFuture<SystemOperationMode> other =
                    CompletableFuture.supplyAsync(() -> holder.current().mode());

            assertThat(other.get(2, TimeUnit.SECONDS)).isEqualTo(SystemOperationMode.NORMAL);
            assertThat(slow).as("読みに行ったスレッドはまだ待っている").isNotDone();
        } finally {
            release.countDown();
        }
        assertThat(slow.get(5, TimeUnit.SECONDS)).isEqualTo(SystemOperationMode.NORMAL);
    }

    @Test
    @Timeout(40)
    @DisplayName("AC-13: 要求が途切れて値が古くなった後の同時要求は、読み直しを待ち、切替前のモードで通らない")
    void AC13_古くなった値では通さない() throws Exception {
        givenDb(SystemOperationMode.NORMAL);
        assertPassed("GET", "/api/v1/todos/my");
        leaveIdle();
        CountDownLatch reading = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        MaintenanceModeStateEntity switched = mock(MaintenanceModeStateEntity.class);
        given(switched.getMode()).willReturn(SystemOperationMode.MAINTENANCE);
        given(states.findSingleton()).willAnswer(call -> {
            reading.countDown();
            release.await(15, TimeUnit.SECONDS);
            return Optional.of(switched);
        });
        try (ExecutorService pool = Executors.newFixedThreadPool(9)) {
            Future<SystemOperationMode> reader = pool.submit(() -> holder.current().mode());
            assertThat(reading.await(5, TimeUnit.SECONDS)).as("1スレッドが読みに行っている").isTrue();
            List<Future<SystemOperationMode>> others = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                others.add(pool.submit(() -> holder.current().mode()));
            }
            // 読み直しが数百ミリ秒かかっても、その間の要求は古い値で先に進まない。
            TimeUnit.MILLISECONDS.sleep(300);
            release.countDown();

            assertThat(reader.get(5, TimeUnit.SECONDS)).isEqualTo(SystemOperationMode.MAINTENANCE);
            for (Future<SystemOperationMode> other : others) {
                assertThat(other.get(5, TimeUnit.SECONDS)).isEqualTo(SystemOperationMode.MAINTENANCE);
            }
            assertThat(holder.current().mode()).isEqualTo(SystemOperationMode.MAINTENANCE);
        } finally {
            release.countDown();
        }
        verify(states, times(2)).findSingleton();
    }

    @Test
    @Timeout(40)
    @DisplayName("AC-20: 値が古くなった後に読めない障害が続いても、待つのは読み直しの開始から最大1秒で、その後の要求は待たない")
    void AC20_障害が続く間は要求が並ばない() throws Exception {
        givenDb(SystemOperationMode.NORMAL);
        assertPassed("GET", "/api/v1/todos/my");
        leaveIdle();
        CountDownLatch reading = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        given(valkey.get(anyString())).willAnswer(call -> {
            reading.countDown();
            release.await(15, TimeUnit.SECONDS);
            throw new QueryTimeoutException("Valkey が応答しない");
        });
        given(states.findSingleton()).willThrow(new DataAccessResourceFailureException("DB 停止中"));
        CompletableFuture<SystemOperationMode> slow = CompletableFuture.supplyAsync(() -> holder.current().mode());
        try {
            assertThat(reading.await(5, TimeUnit.SECONDS)).as("1スレッドが読みに行っている").isTrue();

            assertThat(CompletableFuture.supplyAsync(() -> holder.current().mode()).get(3, TimeUnit.SECONDS))
                    .as("待っても読めなければ、直前の状態で進む").isEqualTo(SystemOperationMode.NORMAL);
            TimeUnit.MILLISECONDS.sleep(1_100);
            long startedAt = System.nanoTime();
            for (int i = 0; i < 20; i++) {
                assertThat(holder.current().mode()).isEqualTo(SystemOperationMode.NORMAL);
            }
            assertThat(Duration.ofNanos(System.nanoTime() - startedAt)).as("後から来た20要求の合計")
                    .isLessThan(Duration.ofMillis(500));
            assertThat(slow).as("読みに行ったスレッドはまだ待っている").isNotDone();
        } finally {
            release.countDown();
        }
        assertThat(slow.get(5, TimeUnit.SECONDS)).isEqualTo(SystemOperationMode.NORMAL);
    }

    /** 要求が途切れていた状態にする（値の期限から、さらに同じ長さだけ過ぎるまで待つ）。 */
    private static void leaveIdle() throws InterruptedException {
        TimeUnit.MILLISECONDS.sleep(MaintenanceModeStateHolder.MEMORY_TTL.multipliedBy(2).toMillis() + 300);
    }

    @Test
    @DisplayName("AC-13: DB から読んだ側は、写しが無いときだけ Valkey へ書く（切替が置いた新しい写しを古い値で上書きしない）")
    void AC13_読んだ側は写しを上書きしない() {
        givenDb(SystemOperationMode.READ_ONLY);

        assertThat(holder.current().mode()).isEqualTo(SystemOperationMode.READ_ONLY);

        verify(valkey).setIfAbsent(eq(MaintenanceModeStateHolder.VALKEY_KEY), anyString(),
                eq(MaintenanceModeStateHolder.VALKEY_TTL));
        verify(valkey, never()).set(anyString(), anyString(), any(Duration.class));
    }

    private void givenDb(SystemOperationMode mode) {
        MaintenanceModeStateEntity state = mock(MaintenanceModeStateEntity.class);
        given(state.getMode()).willReturn(mode);
        given(states.findSingleton()).willReturn(Optional.of(state));
    }

    private void givenNothingReadable() {
        given(valkey.get(anyString())).willThrow(new QueryTimeoutException("Valkey 停止中"));
        given(states.findSingleton()).willThrow(new DataAccessResourceFailureException("DB 停止中"));
    }

    private void assertBlocked(String method, String path, String code) throws Exception {
        MockFilterChain chain = new MockFilterChain();
        MockHttpServletResponse response = perform(method, path, chain);
        assertThat(response.getStatus()).as("%s %s", method, path).isEqualTo(503);
        assertThat(response.getContentAsString()).contains("\"" + code + "\"");
        assertThat(chain.getRequest()).as("後段へ渡さない").isNull();
    }

    private void assertPassed(String method, String path) throws Exception {
        MockFilterChain chain = new MockFilterChain();
        MockHttpServletResponse response = perform(method, path, chain);
        assertThat(chain.getRequest()).as("%s %s は後段へ渡る（%s）", method, path, response.getStatus()).isNotNull();
    }

    private MockHttpServletResponse perform(String method, String path, MockFilterChain chain) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest(method, path);
        request.setServletPath(path);
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, chain);
        return response;
    }
}
