package com.mannschaft.app.auth.service;

import java.util.Base64;
import java.util.Objects;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** users.email の旧照合順序に従う等価検索キーを生成する。 */
@Component
public class UserEmailLookup {
    public enum Slot {
        A("email_lookup"), B("email_lookup_next");

        private final String column;

        Slot(String column) {
            this.column = column;
        }

        Slot other() {
            return this == A ? B : A;
        }

        String column() {
            return column;
        }
    }

    public record SlotValues(String a, String b) {
        String at(Slot slot) {
            return slot == Slot.A ? a : b;
        }

        @Override public String toString() { return "SlotValues[redacted]"; }
    }

    /** 照合値自体を文字列化して出力しない。 */
    public record SearchKeys(String current, String next) {
        public SlotValues forSlots(Slot activeSlot, boolean bothSlots) {
            String pending = bothSlots ? next : null;
            return activeSlot == Slot.A ? new SlotValues(current, pending) : new SlotValues(pending, current);
        }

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

    /** 呼出し側が検証した active slot に従って保存値を割り当てる。 */
    public SlotValues writeValues(String email, Slot currentSlot, boolean bothSlots) {
        Objects.requireNonNull(currentSlot);
        String input = weightedInput(email);
        if (input == null) return new SlotValues(null, null);
        String current = keys.current(input);
        String next = bothSlots ? keys.next(input) : null;
        return new SearchKeys(current, next).forSlots(currentSlot, bothSlots);
    }

    /** 呼出し側は状態行を同じ TX でロックしたうえで、両スロットを使う。 */
    public SlotValues dualValues(String email, Slot currentSlot) {
        return writeValues(email, currentSlot, true);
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
