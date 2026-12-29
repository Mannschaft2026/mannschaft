package com.mannschaft.app.admin.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.admin.SystemOperationMode;
import com.mannschaft.app.admin.repository.AdminMaintenanceScheduleRepository;
import com.mannschaft.app.admin.repository.MaintenanceModeStateRepository;
import com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;

/**
 * このサーバーが見ている稼働モード（F10.1）。
 *
 * <p>最大 {@link #MEMORY_TTL}（設定 {@code mannschaft.maintenance.memory-ttl} の既定値）メモリに持ち、Valkey → DB の順に読む。どちらも読めなければ、最後に分かっていた状態を
 * 続ける。起動後に一度も読めていなければ全面停止とみなす。DB に状態の行が無いとき（Flyway を使わない構成）は
 * 通常稼働とみなす。</p>
 *
 * <p>読み直すのは同時に1スレッドだけで、ほかの要求は待たずに直前の状態で進む（障害時に全要求が DB・Valkey の
 * 待ち時間に並ばないため）。ただし、要求が途切れていて値が期限を {@link #STALE_AFTER} 以上過ぎていたときは、切替前の
 * モードで通さないよう、読み直しの開始から {@link #STALE_WAIT} までは終わるのを待つ。</p>
 *
 * <p>Valkey の写しは、切替側が {@link #publish} でコミット後に上書きし、DB から読んだ側は写しが無いときだけ書く。
 * 読んだ側が切替前の値を後から書き戻し、新しい写しを消すことを防ぐ。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class MaintenanceModeStateHolder implements SmartInitializingSingleton {

    /** 各サーバーへ伝える写しの Valkey キー。 */
    public static final String VALKEY_KEY = "mannschaft:maintenance:mode";

    /** Valkey の写しの有効期限。 */
    public static final Duration VALKEY_TTL = Duration.ofSeconds(30);

    /** {@link #MEMORY_TTL} の文字列表記（設定の既定値と定数を1か所で定める）。 */
    private static final String DEFAULT_MEMORY_TTL = "PT5S";

    /** 各サーバーがメモリに持つ最大時間（本番の値。設定を書かなければこの値）。 */
    public static final Duration MEMORY_TTL = Duration.parse(DEFAULT_MEMORY_TTL);

    /** Valkey も DB も読めなかったときに、次に読み直すまでの間隔。 */
    static final Duration RETRY_INTERVAL = Duration.ofSeconds(1);

    /** 値の期限をこれだけ過ぎてから読み直すときは、ほかの要求にも読み直しを待たせる。 */
    static final Duration STALE_AFTER = MEMORY_TTL;

    /** 読み直しの開始から、ほかの要求が待つ最大時間。障害で読めないときに要求を並ばせない上限でもある。 */
    static final Duration STALE_WAIT = Duration.ofSeconds(1);

    private final MaintenanceModeStateRepository stateRepository;
    private final AdminMaintenanceScheduleRepository scheduleRepository;
    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;
    private final Clock clock;

    /**
     * メモリに持つ時間。本番では設定せず {@link #MEMORY_TTL} のまま使う。テストの共通設定だけが長くする
     * （期限切れの読み直しが要求に重なると、要求の SQL の本数が実行した時刻で変わるため）。
     */
    @Value("${mannschaft.maintenance.memory-ttl:" + DEFAULT_MEMORY_TTL + "}")
    private Duration memoryTtl = MEMORY_TTL;

    /** メモリの期限を測る単調時計（{@link System#nanoTime()}。壁時計の補正に左右されないため）。テストが時間を進める。 */
    private LongSupplier ticker = System::nanoTime;

    /** 進行中の読み直し。無ければ null。 */
    private final AtomicReference<Refresh> refreshing = new AtomicReference<>();
    private final AtomicReference<Held> held =
            new AtomicReference<>(new Held(MaintenanceModeSnapshot.UNKNOWN, System.nanoTime()));

    /** 要求を受け付け始める前に一度読む。起動直後の同時要求が、未読のため全面停止と扱われるのを防ぐ。 */
    @Override
    public void afterSingletonsInstantiated() {
        current();
    }

    /** 現在の稼働モードを返す。メモリが新しければ Valkey も DB も読まない。 */
    public MaintenanceModeSnapshot current() {
        Held before = held.get();
        if (before.isFresh(ticker.getAsLong())) {
            return before.snapshot();
        }
        Refresh mine = new Refresh(before.isOverdueBy(STALE_AFTER, ticker.getAsLong()), System.nanoTime(),
                new CountDownLatch(1));
        Refresh running = refreshing.compareAndExchange(null, mine);
        if (running != null) {
            running.awaitIfStale();
            return held.get().snapshot();
        }
        try {
            before = held.get();
            if (before.isFresh(ticker.getAsLong())) {
                return before.snapshot();
            }
            Held last = before;
            Held after = read().map(snapshot -> holding(snapshot, memoryTtl))
                    .orElseGet(() -> holding(last.snapshot(), RETRY_INTERVAL));
            // 読んでいる間に publish・expire があれば、そちらが新しいので上書きしない。
            return held.compareAndSet(before, after) ? after.snapshot() : held.get().snapshot();
        } finally {
            refreshing.set(null);
            mine.done().countDown();
        }
    }

    /** 次の {@link #current()} でメモリを使わずに読み直す。最後に分かっていた状態は、両方読めないときのために残す。 */
    public void expire() {
        held.updateAndGet(now -> new Held(now.snapshot(), ticker.getAsLong()));
    }

    /** 終了予定までの残り秒数（1以上）。終了予定が無いか、過ぎていれば空。 */
    public OptionalLong secondsUntilEnd(MaintenanceModeSnapshot snapshot) {
        if (snapshot.endsAt() == null) {
            return OptionalLong.empty();
        }
        Duration remaining = Duration.between(clock.instant(), snapshot.endsAt());
        return remaining.isPositive() ? OptionalLong.of(Math.max(1, remaining.toSeconds())) : OptionalLong.empty();
    }

    /**
     * 切り替えた状態をこのサーバーに反映し、Valkey の写しを上書きする。切替のコミット後に呼ぶ。
     *
     * <p>Valkey に書けなくても切替は成立しているため、記録だけ残す。古い写しは {@link #VALKEY_TTL} で消え、
     * 各サーバーは DB から新しい状態を読む。</p>
     */
    void publish(MaintenanceModeSnapshot snapshot) {
        held.set(holding(snapshot, memoryTtl));
        try {
            redisTemplate.opsForValue().set(VALKEY_KEY, objectMapper.writeValueAsString(snapshot), VALKEY_TTL);
        } catch (RuntimeException | JsonProcessingException e) {
            log.warn("稼働モードの写しを Valkey に書けない（他のサーバーへは写しの期限切れ後に伝わる）: mode={}",
                    snapshot.mode(), e);
        }
    }

    private Held holding(MaintenanceModeSnapshot snapshot, Duration ttl) {
        return new Held(snapshot, ticker.getAsLong() + ttl.toNanos());
    }

    /** モードと由来の予定から、終了予定を含む状態を組み立てる。 */
    MaintenanceModeSnapshot snapshotOf(SystemOperationMode mode, Long scheduleId) {
        if (mode == SystemOperationMode.NORMAL) {
            return MaintenanceModeSnapshot.NORMAL;
        }
        Instant endsAt = scheduleId == null ? null : scheduleRepository.findById(scheduleId)
                .map(schedule -> schedule.getEndsAt().atZone(UserZoneLocalDateTimeParser.SERVER_ZONE).toInstant())
                .orElse(null);
        return new MaintenanceModeSnapshot(mode, scheduleId, endsAt);
    }

    /** Valkey → DB の順に読む。両方読めなければ空。 */
    private Optional<MaintenanceModeSnapshot> read() {
        boolean copyMissing = false;
        try {
            String copy = redisTemplate.opsForValue().get(VALKEY_KEY);
            if (copy != null) {
                MaintenanceModeSnapshot snapshot = objectMapper.readValue(copy, MaintenanceModeSnapshot.class);
                if (snapshot != null && snapshot.mode() != null) {
                    return Optional.of(snapshot);
                }
                log.warn("Valkey の稼働モードの写しにモードが無いため、DB を読む");
            } else {
                copyMissing = true;
            }
        } catch (RuntimeException | JsonProcessingException e) {
            log.warn("Valkey から稼働モードを読めないため、DB を読む", e);
        }
        return readDatabase(copyMissing);
    }

    private Optional<MaintenanceModeSnapshot> readDatabase(boolean copyMissing) {
        MaintenanceModeSnapshot snapshot;
        try {
            snapshot = stateRepository.findSingleton()
                    .map(state -> snapshotOf(state.getMode(), state.getScheduleId()))
                    .orElse(MaintenanceModeSnapshot.NORMAL);
        } catch (RuntimeException e) {
            log.warn("DB からも稼働モードを読めないため、直前の状態を続ける: mode={}", held.get().snapshot().mode(), e);
            return Optional.empty();
        }
        if (copyMissing) {
            try {
                redisTemplate.opsForValue().setIfAbsent(VALKEY_KEY, objectMapper.writeValueAsString(snapshot), VALKEY_TTL);
            } catch (RuntimeException | JsonProcessingException e) {
                log.warn("稼働モードの写しを Valkey に置けない: mode={}", snapshot.mode(), e);
            }
        }
        return Optional.of(snapshot);
    }

    /** メモリに持つ状態と、その期限（{@link #ticker} の値）。 */
    private record Held(MaintenanceModeSnapshot snapshot, long expiresAt) {

        boolean isFresh(long now) {
            return expiresAt - now > 0;
        }

        boolean isOverdueBy(Duration duration, long now) {
            return now - expiresAt >= duration.toNanos();
        }
    }

    /** 1回の読み直し。{@code stale} は、始めた時点で値が古すぎたこと（読み直しが長引いても後から true にならない）。 */
    private record Refresh(boolean stale, long startedAt, CountDownLatch done) {

        void awaitIfStale() {
            if (!stale) {
                return;
            }
            try {
                if (!done.await(startedAt + STALE_WAIT.toNanos() - System.nanoTime(), TimeUnit.NANOSECONDS)) {
                    log.debug("稼働モードの読み直しが{}秒で終わらないため、直前の状態で進む", STALE_WAIT.toSeconds());
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
