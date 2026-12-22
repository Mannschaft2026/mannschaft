package com.mannschaft.app.common.authzpatrol;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 認可の機械巡回試験が読む分類台帳（{@code docs/security/authz_scope_in_classification.tsv}）の 1 行（戦役 CMP-261216-0851）。
 *
 * <p>列の意味は {@code docs/security/authz_scope_in_classification.md}。台帳は人が全行を読み切ったものではないので、
 * 巡回の食い違いは「製品の欠陥」か「台帳の誤り」かを断定せず「要確認」として扱う。</p>
 */
public record PatrolRow(String method, String path, String handler, String classification, String scopeSource,
                        String decisionMethod, String rationale) {

    public static final String CLASSIFICATION = "docs/security/authz_scope_in_classification.tsv";
    public static final String SCREEN_APIS = "docs/features/early_release/scope-in-screen-apis.tsv";

    private static final Pattern VAR = Pattern.compile("\\{([^}/]+)}");

    public String key() {
        return method + "\t" + path;
    }

    /** 運営専用（SYSTEM_ADMIN）の行。スコープの管理者でも拒否されるのが正しい。 */
    public boolean sysAdminOnly() {
        return "ADMIN".equals(classification) && rationale.startsWith("SYSTEM_ADMIN:");
    }

    public boolean isRead() {
        return "GET".equals(method);
    }

    public boolean scopeFromPath() {
        return Arrays.asList(scopeSource.split("\\+")).contains("PATH");
    }

    public boolean scopeFromQuery() {
        return Arrays.asList(scopeSource.split("\\+")).contains("QUERY");
    }

    /** {@code handler} 列の {@code FQCN#メソッド名}（1 行が複数に割れる場合は {@code ;} 区切り）。 */
    public Set<String> handlers() {
        Set<String> result = new LinkedHashSet<>();
        for (String h : handler.split(";")) {
            if (!h.isBlank() && !"UNRESOLVED".equals(h.trim())) {
                result.add(h.trim());
            }
        }
        return result;
    }

    /** パスの変数名（{@code {a:regex}} の regex は落とす）。 */
    public List<String> pathVariables() {
        List<String> names = new ArrayList<>();
        Matcher m = VAR.matcher(path);
        while (m.find()) {
            names.add(m.group(1).split(":", 2)[0]);
        }
        return names;
    }

    // ---------------------------------------------------------------------
    // 読み込み
    // ---------------------------------------------------------------------

    public static List<PatrolRow> loadClassification() throws IOException {
        List<PatrolRow> rows = new ArrayList<>();
        for (String line : Files.readAllLines(resolveFromRepoRoot(CLASSIFICATION), StandardCharsets.UTF_8)) {
            if (line.isBlank() || line.startsWith("#")) {
                continue;
            }
            String[] c = line.split("\t", -1);
            if (c.length != 7) {
                throw new IllegalStateException("分類台帳の列数が 7 でない: " + line);
            }
            rows.add(new PatrolRow(c[0], c[1], c[2], c[3], c[4], c[5], c[6]));
        }
        return rows;
    }

    /** 元 TSV（範囲内画面が叩く API）の scope=in の {@code method\tpath} 集合。 */
    public static Set<String> loadScopeInKeys() throws IOException {
        Set<String> keys = new LinkedHashSet<>();
        for (String line : Files.readAllLines(resolveFromRepoRoot(SCREEN_APIS), StandardCharsets.UTF_8)) {
            if (line.isBlank() || line.startsWith("#")) {
                continue;
            }
            String[] c = line.split("\t", -1);
            if ("in".equals(c[2])) {
                keys.add(c[0] + "\t" + c[1]);
            }
        }
        return keys;
    }

    /** リポジトリのルート相対パスを、cwd（backend/ か ルート）から探して解決する。 */
    public static Path resolveFromRepoRoot(String fromRepoRoot) {
        Path base = Paths.get("").toAbsolutePath();
        for (int i = 0; i < 4 && base != null; i++, base = base.getParent()) {
            Path candidate = base.resolve(fromRepoRoot).normalize();
            if (Files.exists(candidate)) {
                return candidate;
            }
        }
        return Paths.get("..").resolve(fromRepoRoot).normalize();
    }
}
