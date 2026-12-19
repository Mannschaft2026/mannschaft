package com.mannschaft.app.common.authzpatrol;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 子資源の存在秘匿の要否表（戦役 CMP-261216-0851 第2段・主体隊、AC-12・AC-13）。
 *
 * <p>正本は契約隊の {@code docs/security/authz_matrix_patrol_stage2_contracts.md} §3（PR #5970）。資源 ID 変数を持つ 451 行の
 * 「資源変数・資源種別・要否（別テナント管理者と非所属で同じ）」を、試験資源 {@value #RESOURCE} に持つ。
 * 「要」の行だけを {@code CHILD_EXISTENCE_HIDING}・{@code CHILD_CROSS_TENANT} の対象にし、「不要」「未確認」は除外して件数を報告に出す。</p>
 */
final class PatrolChildContracts {

    static final String RESOURCE = "/authz_patrol/child_existence_contracts.tsv";

    /** 要否（両主体で同じ）。 */
    enum Required {
        /** 正本が子資源の秘匿を明記、または非公開スコープの資源で別テナント管理者・非所属に正当な閲覧経路が無い。 */
        REQUIRED("要"),
        /** 公開資源・誰でも引ける・列挙値・秘密のトークンそのもの・運営専用（資源を引く前に一律 403）。 */
        NOT_REQUIRED("不要"),
        /** 正本にも製品コードにも根拠が無い（裁定待ち。対象外にして件数だけ出す）。 */
        UNKNOWN("未確認");

        final String label;

        Required(String label) {
            this.label = label;
        }

        static Required of(String label) {
            for (Required r : values()) {
                if (r.label.equals(label)) {
                    return r;
                }
            }
            throw new IllegalStateException("子資源の要否が未知: " + label);
        }
    }

    record Child(String method, String path, String classification, String var, String kind, Required required) {
        String key() {
            return method + "\t" + path;
        }
    }

    private static PatrolChildContracts standard;

    private final Map<String, Child> byKey;

    private PatrolChildContracts(Map<String, Child> byKey) {
        this.byKey = byKey;
    }

    static PatrolChildContracts of(Collection<Child> entries) {
        Map<String, Child> m = new LinkedHashMap<>();
        for (Child c : entries) {
            if (m.put(c.key(), c) != null) {
                throw new IllegalStateException("子資源の要否表の重複行: " + c.key());
            }
        }
        return new PatrolChildContracts(m);
    }

    static synchronized PatrolChildContracts standard() {
        if (standard == null) {
            standard = load();
        }
        return standard;
    }

    private static PatrolChildContracts load() {
        try (InputStream in = PatrolChildContracts.class.getResourceAsStream(RESOURCE)) {
            if (in == null) {
                throw new IllegalStateException("子資源の要否表が無い: " + RESOURCE);
            }
            List<Child> entries = new ArrayList<>();
            BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
            String line;
            while ((line = r.readLine()) != null) {
                if (line.isBlank() || line.startsWith("#")) {
                    continue;
                }
                String[] c = line.split("\t", -1);
                if (c.length != 7) {
                    throw new IllegalStateException("子資源の要否表の列数が 7 でない: " + line);
                }
                entries.add(new Child(c[0], c[1], c[2], c[3], c[4], Required.of(c[5])));
            }
            return of(entries);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * 資源 ID 変数の抜き方（正本 §3.2）: パス変数のうちスコープ変数を除いたもの。{@code /teams/{id}}・{@code /organizations/{id}} の
     * {@code id} もスコープ変数に数える。クエリ・本文で資源を指す行は対象外。
     */
    static final Set<String> SCOPE_VARS = Set.of("teamId", "organizationId", "orgId", "slug", "scopeType", "scopeId", "teamSlug",
            "orgSlug", "orgPublicId", "teamPublicId");

    /** パスの資源 ID 変数（スコープ変数を除いたパス変数。出現順）。 */
    static List<String> resourceVars(String path) {
        List<String> vars = new ArrayList<>();
        String prev = "";
        for (String seg : path.split("/", -1)) {
            if (seg.startsWith("{") && seg.endsWith("}")) {
                String name = seg.substring(1, seg.length() - 1).split(":", 2)[0];
                boolean scopeId = "id".equals(name) && ("teams".equals(prev) || "organizations".equals(prev));
                if (!SCOPE_VARS.contains(name) && !scopeId) {
                    vars.add(name);
                }
            }
            prev = seg;
        }
        return vars;
    }

    /**
     * 分類台帳の行のうち、資源 ID 変数を持つのに要否表に無い行（契約表の登録漏れ。{@code メソッド\tパス}）。
     * 分類台帳だけ増えて要否表が追従しないと、その行は子資源の検査の対象にも除外理由にも載らずに消えるので、番人で赤にする（指摘4）。
     */
    List<String> unregistered(Collection<PatrolRow> classification) {
        List<String> out = new ArrayList<>();
        for (PatrolRow row : classification) {
            if (!resourceVars(row.path()).isEmpty() && !byKey.containsKey(row.key())) {
                out.add(row.key());
            }
        }
        return out;
    }

    /** 行の要否（表に無ければ null。資源 ID 変数を持つのに null なら契約表の登録漏れ＝{@link #unregistered}）。 */
    Child of(PatrolRow row) {
        return byKey.get(row.key());
    }

    Collection<Child> all() {
        return byKey.values();
    }
}
