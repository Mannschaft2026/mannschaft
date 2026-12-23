package com.mannschaft.app.common.authzpatrol;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * 委譲（DELEGATED）区分の契約表（戦役 CMP-261216-0851 第2段・主体隊、AC-16）。
 *
 * <p>正本は契約隊の {@code docs/security/authz_matrix_patrol_stage2_contracts.md} §1.2〜§1.4（PR #5970）。行ごとに
 * 判定 API の種類（A＝{@code checkPermission}、B＝{@code hasAdminOrPermissionInScope}）・権限名・権限なし DEPUTY_ADMIN の期待・
 * 権限以外の許可経路を、試験資源 {@value #RESOURCE} に持つ。分類台帳の DELEGATED 行と 1 対 1（{@code PatrolContractTablesTest} が守る）。</p>
 */
final class PatrolDelegations {

    static final String RESOURCE = "/authz_patrol/delegated_contracts.tsv";

    /** 権限なし DEPUTY_ADMIN（権限グループなし）の期待。 */
    enum PlainDeputy {
        /** 拒否が期待される（③。2xx なら {@code DEPUTY_WITHOUT_PERMISSION_2XX}）。 */
        DENY,
        /** ロールだけで許可（契約表 §1.2。{@code isAdminOrAbove} などで権限名を見ない）。③から外し、許可を確かめる。 */
        ROLE,
        /** 本番 seed の DEPUTY_ADMIN {@code is_default=1}（B 型の {@code MANAGE_CONTENT}・{@code SEND_NOTIFICATION}）で許可。③から外す。 */
        DEFAULT
    }

    /** 権限以外の許可経路。 */
    enum AltPath {
        NONE,
        /** 作成者本人（資源の作成者を主体にしないと確かめられない。資源隊の実在資源が要る）。 */
        AUTHOR
    }

    record Delegation(String method, String path, String type, List<String> permissions, PlainDeputy plainDeputy,
                      AltPath altPath) {
        String key() {
            return method + "\t" + path;
        }
    }

    private static PatrolDelegations standard;

    private final Map<String, Delegation> byKey;

    private PatrolDelegations(Map<String, Delegation> byKey) {
        this.byKey = byKey;
    }

    static PatrolDelegations of(Collection<Delegation> entries) {
        Map<String, Delegation> m = new LinkedHashMap<>();
        for (Delegation d : entries) {
            if (m.put(d.key(), d) != null) {
                throw new IllegalStateException("委譲の契約表の重複行: " + d.key());
            }
        }
        return new PatrolDelegations(m);
    }

    /** 試験資源の契約表（一度だけ読む）。 */
    static synchronized PatrolDelegations standard() {
        if (standard == null) {
            standard = load();
        }
        return standard;
    }

    private static PatrolDelegations load() {
        try (InputStream in = PatrolDelegations.class.getResourceAsStream(RESOURCE)) {
            if (in == null) {
                throw new IllegalStateException("委譲の契約表が無い: " + RESOURCE);
            }
            List<Delegation> entries = new java.util.ArrayList<>();
            BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
            String line;
            while ((line = r.readLine()) != null) {
                if (line.isBlank() || line.startsWith("#")) {
                    continue;
                }
                String[] c = line.split("\t", -1);
                if (c.length != 7) {
                    throw new IllegalStateException("委譲の契約表の列数が 7 でない: " + line);
                }
                entries.add(new Delegation(c[0], c[1], c[2], Arrays.asList(c[3].split(";")), PlainDeputy.valueOf(c[4]),
                        AltPath.valueOf(c[5])));
            }
            return of(entries);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** 行の契約（無ければ null）。 */
    Delegation of(PatrolRow row) {
        return byKey.get(row.key());
    }

    Collection<Delegation> all() {
        return byKey.values();
    }

    /** 委譲権限つき DEPUTY_ADMIN に付ける権限名（全行の権限名の和）。 */
    Set<String> allPermissions() {
        Set<String> s = new TreeSet<>();
        byKey.values().forEach(d -> s.addAll(d.permissions()));
        return s;
    }

    /** 権限なし DEPUTY_ADMIN が拒否されるべき行か（契約表に無い行は拒否を期待する＝厳しい側）。 */
    boolean plainDeputyDenied(PatrolRow row) {
        Delegation d = of(row);
        return d == null || d.plainDeputy() == PlainDeputy.DENY;
    }
}
