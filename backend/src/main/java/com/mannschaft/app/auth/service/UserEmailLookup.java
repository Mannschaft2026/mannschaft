package com.mannschaft.app.auth.service;

import java.util.Base64;
import java.util.Objects;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** users.email の旧照合順序に従う等価検索キーを生成する。 */
@Component
public class UserEmailLookup {
    public enum Slot { A, B }

    public record SlotValues(String a, String b) {
        @Override public String toString() { return "SlotValues[redacted]"; }
    }

    /** 照合値自体を文字列化して出力しない。 */
    public record SearchKeys(String a, String b) {
        @Override public String toString() { return "SearchKeys[redacted]"; }
    }

    private final JdbcTemplate jdbc;
    private final UserEmailKeySet keys;

    public UserEmailLookup(JdbcTemplate jdbc, UserEmailKeySet keys) {
        this.jdbc = jdbc;
        this.keys = keys;
    }

    public String key(String email) {
        String input = weightedInput(email);
        return input == null ? null : keys.current(input);
    }

    public SearchKeys searchKeys(String email) {
        String input = weightedInput(email);
        if (input == null) return new SearchKeys(null, null);
        return new SearchKeys(keys.current(input), keys.nextId() == null ? null : keys.next(input));
    }

    /** 準備中の二重書込み用。呼出しには別途状態・epoch の保護が必要。 */
    public SlotValues dualValues(String email, Slot currentSlot) {
        Objects.requireNonNull(currentSlot);
        String input = weightedInput(email);
        if (input == null) return new SlotValues(null, null);
        String current = keys.current(input);
        String next = keys.next(input);
        return currentSlot == Slot.A ? new SlotValues(current, next) : new SlotValues(next, current);
    }

    private String weightedInput(String email) {
        if (email == null) return null;
        byte[] weight = jdbc.queryForObject(
                "SELECT WEIGHT_STRING(CONVERT(? USING utf8mb4) COLLATE utf8mb4_0900_ai_ci)",
                byte[].class, email);
        if (weight == null) {
            throw new IllegalStateException("メール照合重みの取得に失敗しました");
        }
        return "users.email:v1:" + Base64.getEncoder().encodeToString(weight);
    }
}
