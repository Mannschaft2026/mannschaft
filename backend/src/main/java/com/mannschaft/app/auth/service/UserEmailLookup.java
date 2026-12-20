package com.mannschaft.app.auth.service;

import java.util.Base64;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** users.email の旧照合順序に従う等価検索キーを生成する。 */
@Component
public class UserEmailLookup {
    private final JdbcTemplate jdbc;
    private final UserEmailKeySet keys;

    public UserEmailLookup(JdbcTemplate jdbc, UserEmailKeySet keys) {
        this.jdbc = jdbc;
        this.keys = keys;
    }

    public String key(String email) {
        if (email == null) {
            return null;
        }
        byte[] weight = jdbc.queryForObject(
                "SELECT WEIGHT_STRING(CONVERT(? USING utf8mb4) COLLATE utf8mb4_0900_ai_ci)",
                byte[].class, email);
        if (weight == null) {
            throw new IllegalStateException("メール照合重みの取得に失敗しました");
        }
        return keys.current("users.email:v1:" + Base64.getEncoder().encodeToString(weight));
    }
}
