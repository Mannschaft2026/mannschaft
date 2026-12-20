package com.mannschaft.app.auth.service;

import com.mannschaft.app.common.token.BearerSecretValkeyKey;
import com.mannschaft.app.common.token.SecretTokenVault;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

/** サーバーが確定した取引に束縛された、単回限りの短命な承認。 */
public class PaymentApprovalStore {
    private static final String PREFIX = "mannschaft:payment-approval:";
    private static final DefaultRedisScript<Long> TRANSITION = new DefaultRedisScript<>("""
            if redis.call('GET', KEYS[1]) ~= ARGV[1] then return 0 end
            redis.call('SET', KEYS[1], ARGV[2], 'KEEPTTL')
            return 1
            """, Long.class);
    private static final DefaultRedisScript<Long> CONSUME_OR_REUSE = new DefaultRedisScript<>("""
            local current = redis.call('GET', KEYS[1])
            if current == ARGV[2] then return 1 end
            if current ~= ARGV[1] then return 0 end
            redis.call('SET', KEYS[1], ARGV[2], 'KEEPTTL')
            return 1
            """, Long.class);
    private static final DefaultRedisScript<Long> CONSUMED_EXPIRY = new DefaultRedisScript<>("""
            if redis.call('GET', KEYS[1]) ~= ARGV[1] then return 0 end
            return redis.call('PEXPIRETIME', KEYS[1])
            """, Long.class);
    private final StringRedisTemplate redis;
    private final Duration lifetime;
    private final SecretTokenVault vault = new SecretTokenVault();

    public sealed interface ApprovalBinding permits Binding, ActionBinding, ZeroAmountBinding {
        String user();
        String session();
    }

    public record Binding(String user, String session, String operation, String scope, String purchaseKey,
                          long amount, String currency, String contents, String paymentMethod) implements ApprovalBinding {
        public Binding {
            for (String value : List.of(user, session, operation, scope, purchaseKey, currency, contents, paymentMethod)) {
                if (value.isBlank()) throw new IllegalArgumentException("取引の束縛情報が空です");
            }
            if (amount <= 0) throw new IllegalArgumentException("金額は正でなければなりません");
        }
    }

    /** 金額が未確定の操作。架空の金額・通貨を持たない。 */
    public record ActionBinding(String user, String session, String operation, String scope,
                                String actionKey, String contents) implements ApprovalBinding {
        public ActionBinding { validate(user, session, operation, scope, actionKey, contents); }
    }

    /** 実際の請求額が0の取引。通貨は必須。 */
    public record ZeroAmountBinding(String user, String session, String operation, String scope,
                                    String purchaseKey, String currency, String contents,
                                    String paymentMethod) implements ApprovalBinding {
        public ZeroAmountBinding { validate(user, session, operation, scope, purchaseKey, currency, contents, paymentMethod); }
    }

    private static void validate(String... fields) {
        for (String field : fields) {
            if (field == null || field.isBlank()) throw new IllegalArgumentException("取引の束縛情報が空です");
        }
    }

    public PaymentApprovalStore(StringRedisTemplate redis, Duration lifetime) {
        this.redis = Objects.requireNonNull(redis);
        this.lifetime = Objects.requireNonNull(lifetime);
        if (lifetime.isNegative() || lifetime.isZero() || lifetime.toMillis() == 0) {
            throw new IllegalArgumentException("期限は1ミリ秒以上でなければなりません");
        }
    }

    public boolean create(String id, ApprovalBinding binding) {
        return Boolean.TRUE.equals(redis.opsForValue().setIfAbsent(key(id), value("P", binding), lifetime));
    }

    /** 検証開始前の確認。状態は直後に変わり得るため、完了時は必ず verify する。 */
    public boolean isPending(String id, ApprovalBinding binding) {
        return value("P", binding).equals(redis.opsForValue().get(key(id)));
    }

    public boolean verify(String id, ApprovalBinding binding) { return transition(id, binding, "P", "V"); }
    public boolean consume(String id, ApprovalBinding binding) { return transition(id, binding, "V", "C"); }
    public boolean isConsumed(String id, ApprovalBinding binding) {
        return value("C", binding).equals(redis.opsForValue().get(key(id)));
    }

    /** 同一の消費済み承認から期限を読み取る。状態も既存TTLも変えない。 */
    Optional<Instant> consumedExpiresAt(String id, ApprovalBinding binding) {
        Long expiresAt = redis.execute(CONSUMED_EXPIRY, List.of(key(id)), value("C", binding));
        return expiresAt != null && expiresAt > 0 ? Optional.of(Instant.ofEpochMilli(expiresAt)) : Optional.empty();
    }

    /** 同一操作だけ既存の消費結果を再利用する。承認を検証待ちへ戻さず期限も延ばさない。 */
    boolean consumeForRetry(String id, Binding binding) {
        return Long.valueOf(1).equals(redis.execute(CONSUME_OR_REUSE, List.of(key(id)),
                value("V", binding), value("C", binding)));
    }

    private boolean transition(String id, ApprovalBinding binding, String from, String to) {
        return Long.valueOf(1).equals(redis.execute(TRANSITION, List.of(key(id)), value(from, binding), value(to, binding)));
    }

    private String key(String id) {
        if (id == null || id.isBlank()) throw new IllegalArgumentException("承認IDが空です");
        return BearerSecretValkeyKey.of(PREFIX, vault.hash(id));
    }

    private String value(String state, ApprovalBinding binding) {
        Objects.requireNonNull(binding);
        var encoder = Base64.getUrlEncoder().withoutPadding();
        // 既存の正額購入はハッシュ形式を維持し、別型には明示的な種別を含める。
        List<String> fields = switch (binding) {
            case Binding b -> List.of(b.user(), b.session(), b.operation(), b.scope(), b.purchaseKey(),
                    Long.toString(b.amount()), b.currency(), b.contents(), b.paymentMethod());
            case ActionBinding b -> List.of("ACTION", b.user(), b.session(), b.operation(), b.scope(), b.actionKey(), b.contents());
            case ZeroAmountBinding b -> List.of("ZERO", b.user(), b.session(), b.operation(), b.scope(), b.purchaseKey(),
                    b.currency(), b.contents(), b.paymentMethod());
        };
        String encoded = fields.stream().map(s -> encoder.encodeToString(s.getBytes(StandardCharsets.UTF_8)))
                .collect(java.util.stream.Collectors.joining("."));
        String namespace = binding instanceof Binding ? "" : binding instanceof ActionBinding ? "A:" : "Z:";
        return state + ":" + namespace + vault.hash(encoded);
    }
}
