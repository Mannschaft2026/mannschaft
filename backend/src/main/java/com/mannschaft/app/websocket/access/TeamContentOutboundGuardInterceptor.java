package com.mannschaft.app.websocket.access;

import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageChannel;
import org.springframework.messaging.simp.SimpMessageHeaderAccessor;
import org.springframework.messaging.simp.SimpMessageType;
import org.springframework.messaging.support.ChannelInterceptor;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.function.LongSupplier;

/**
 * チームに帰属しうる宛先への MESSAGE フレームを、送る直前に受信資格で確かめる送出ガード
 * （CMP-261124-0159 PR-WS・F00 §20.5.5・AC-0159-37/95/96/100）。
 *
 * <p>{@code WebSocketConfig#configureClientOutboundChannel} に登録する。購読認可は SUBSCRIBE の時点だけなので、
 * 非公開化・除名・退会・ロール変更・ACL 変更の後も成立済みの購読へ本文が届き続ける。本ガードは配送先
 * （セッション × 購読 ID）ごとに、購読した利用者（匿名を含む）が今その宛先を受信してよいかを確かめ、
 * よくなければフレームを落とし、その購読を外す。</p>
 *
 * <ul>
 *   <li>台帳（{@link StompSubscriptionLedger}）に無い購読への配送は落とす（再認可で外した購読・記録前の購読）。</li>
 *   <li>判定は「セッション × 宛先」のメモに置き、毎フレームで DB を引かない。メモは失効キーの世代と有効期限（60 秒）で
 *       失効する。フレームごとに世代を 1 回読み（relay 有効時は Valkey の {@code MGET} 1 回）、メモの世代と違えば
 *       DB で再判定する（1 セッション × 宛先あたり 1 回）。</li>
 *   <li>世代を読めない（Valkey 不通）・判定が例外のときは送らない（fail-closed）。</li>
 * </ul>
 */
@Slf4j
@Component
public class TeamContentOutboundGuardInterceptor implements ChannelInterceptor {

    /** メモの有効期限（失効の取りこぼしがあっても長く残さない上限）。 */
    public static final Duration MEMO_TTL = Duration.ofSeconds(60);

    /** 落としたフレームの観測メトリクス名（reason タグ: unbound / denied / generation-unavailable）。 */
    static final String DROPPED_METRIC = "mannschaft.websocket.team_content_guard.dropped";

    private final StompSubscriptionLedger ledger;
    private final StompAccessGenerationStore generationStore;
    private final StompAccessRevoker revoker;
    private final ObjectProvider<MeterRegistry> meterRegistry;
    private final LongSupplier nanoClock;
    private final long ttlNanos;

    @Autowired
    public TeamContentOutboundGuardInterceptor(StompSubscriptionLedger ledger,
                                               StompAccessGenerationStore generationStore,
                                               StompAccessRevoker revoker,
                                               ObjectProvider<MeterRegistry> meterRegistry) {
        this(ledger, generationStore, revoker, meterRegistry, System::nanoTime, MEMO_TTL);
    }

    TeamContentOutboundGuardInterceptor(StompSubscriptionLedger ledger, StompAccessGenerationStore generationStore,
                                        StompAccessRevoker revoker, ObjectProvider<MeterRegistry> meterRegistry,
                                        LongSupplier nanoClock, Duration ttl) {
        this.ledger = ledger;
        this.generationStore = generationStore;
        this.revoker = revoker;
        this.meterRegistry = meterRegistry;
        this.nanoClock = nanoClock;
        this.ttlNanos = ttl.toNanos();
    }

    @Override
    public Message<?> preSend(Message<?> message, MessageChannel channel) {
        SimpMessageHeaderAccessor accessor = SimpMessageHeaderAccessor.wrap(message);
        if (accessor.getMessageType() != SimpMessageType.MESSAGE) {
            return message;
        }
        String destination = accessor.getDestination();
        if (ledger.authorizerFor(destination).isEmpty()) {
            // チームに帰属しない宛先（本人宛て通知・村ロビー・サイネージ等。各自の経路で守る）
            return message;
        }
        Optional<StompSubscriptionLedger.Binding> binding =
                ledger.binding(accessor.getSessionId(), accessor.getSubscriptionId(), destination);
        if (binding.isEmpty()) {
            // 外した直後の購読へは、画面を閉じる終了通知だけを届ける（本文は届けない）
            Optional<StompSubscriptionLedger.Binding> revoked =
                    ledger.revokedBinding(accessor.getSessionId(), accessor.getSubscriptionId(), destination);
            if (revoked.isPresent() && terminalNotice(revoked.get(), message)) {
                return message;
            }
            return drop("unbound");
        }
        if (permits(binding.get())) {
            return message;
        }
        return terminalNotice(binding.get(), message) ? message : null;
    }

    /** 受信資格の無い購読者へも届けてよい終了通知か（判定器に委ねる。判定できなければ届けない）。 */
    private static boolean terminalNotice(StompSubscriptionLedger.Binding binding, Message<?> message) {
        if (!(message.getPayload() instanceof byte[] payload)) {
            return false;
        }
        try {
            return binding.authorizer().permitsTerminalNotice(binding.userId(), binding.destination(), payload);
        } catch (RuntimeException failure) {
            return false;
        }
    }

    /** 再判定の結果。 */
    private enum Outcome { ALLOWED, DENIED, UNDECIDED }

    /** 購読 1 件について、今送ってよいか（メモ命中時は DB を引かない）。 */
    boolean permits(StompSubscriptionLedger.Binding binding) {
        List<String> generations;
        try {
            generations = generationStore.current(binding.keys());
        } catch (RuntimeException failure) {
            log.warn("WebSocket 送出ガード: 世代番号を読めないため送らない（fail-closed）: {}",
                    failure.getClass().getSimpleName());
            // 不通の間に失効を取りこぼしうる。復旧直後に旧許可を再利用しないよう、このノードのメモを全て捨てる
            ledger.evictAllMemos();
            drop("generation-unavailable");
            return false;
        }
        if (anyPending(generations)) {
            // 失効処理中（発行元のコミット・ロールバックが未確定）。許可メモがあっても送らない（fail-closed）
            drop("revocation-in-progress");
            return false;
        }
        Optional<StompSubscriptionLedger.Memo> hit = validMemo(binding, generations);
        if (hit.isPresent()) {
            if (!hit.get().allowed()) {
                drop("denied");
            }
            return hit.get().allowed();
        }
        Outcome outcome;
        // 同じ購読の並行フレームで再判定を重ねない（世代不一致時の再判定は 1 セッション × 宛先あたり 1 回）
        synchronized (binding) {
            hit = validMemo(binding, generations);
            outcome = hit.isPresent()
                    ? (hit.get().allowed() ? Outcome.ALLOWED : Outcome.DENIED)
                    : reevaluate(binding, generations);
        }
        switch (outcome) {
            case ALLOWED -> {
                return true;
            }
            case DENIED -> {
                // 不許可が確定したときだけ購読を外す
                revoker.revokeBinding(binding);
                drop("denied");
                return false;
            }
            default -> {
                // 判定できなかった（一時的な DB 障害・失効処理中）。送らない（漏らさない）が購読は外さず、次のフレームで再判定する
                drop("undecided");
                return false;
            }
        }
    }

    /**
     * DB で再判定し、結果をメモする。失効キーは<b>現在の帰属から引き直し</b>（試合の対戦相手の変更など）、
     * 引き直したキーの世代（判定の前に読む）に対してだけ判定を保存する。
     */
    private Outcome reevaluate(StompSubscriptionLedger.Binding binding, List<String> generations) {
        List<String> keys;
        List<String> keyGenerations;
        try {
            keys = binding.authorizer().invalidationKeys(binding.destination()).stream().sorted().toList();
            keyGenerations = keys.equals(binding.keys()) ? generations : generationStore.current(keys);
        } catch (RuntimeException failure) {
            log.warn("WebSocket 送出ガード: 失効キーを引き直せないため送らない（fail-closed）: {}",
                    failure.getClass().getSimpleName());
            return Outcome.UNDECIDED;
        }
        if (anyPending(keyGenerations)) {
            return Outcome.UNDECIDED;
        }
        boolean allowed;
        try {
            allowed = binding.authorizer().permits(binding.userId(), binding.destination());
        } catch (RuntimeException failure) {
            log.warn("WebSocket 送出ガード: 受信資格を判定できないため送らない（fail-closed・購読は外さない）: {}",
                    failure.getClass().getSimpleName());
            return Outcome.UNDECIDED;
        }
        if (allowed && !keys.equals(binding.keys())) {
            // 帰属の変更に合わせた失効キーの置き換えは許可したときだけ（拒否したときは元の購読を外すため置き換えない）
            ledger.replaceKeys(binding, keys);
        }
        ledger.putMemo(binding.sessionId(), binding.destination(),
                new StompSubscriptionLedger.Memo(allowed, keyGenerations, nanoClock.getAsLong() + ttlNanos));
        return allowed ? Outcome.ALLOWED : Outcome.DENIED;
    }

    private static boolean anyPending(List<String> generations) {
        for (String generation : generations) {
            if (StompAccessGenerationStore.isPending(generation)) {
                return true;
            }
        }
        return false;
    }

    private Optional<StompSubscriptionLedger.Memo> validMemo(StompSubscriptionLedger.Binding binding,
                                                             List<String> generations) {
        return ledger.memo(binding.sessionId(), binding.destination())
                .filter(memo -> memo.generations().equals(generations))
                .filter(memo -> nanoClock.getAsLong() - memo.expiresAtNanos() < 0);
    }

    private Message<?> drop(String reason) {
        MeterRegistry registry = meterRegistry.getIfAvailable();
        if (registry != null) {
            registry.counter(DROPPED_METRIC, "reason", reason).increment();
        }
        return null;
    }
}
