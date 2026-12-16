package com.mannschaft.app.common.architecture;

import org.flywaydb.core.api.MigrationVersion;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * ベースライン migration（{@code db/migration-baseline/B*__baseline.sql}）と V の版の関係を守る軽い番人
 * （{@code backend/.claudecode.md} §18 / CMP-261201-2347）。Docker 不要。
 *
 * <h2>なぜ要るか</h2>
 * <ul>
 *   <li><b>B の版以下の新規 V は B 経由の DB で黙って飛ばされる</b>: 空 DB を B で作った環境（B 経由の DB）では、
 *       履歴上 B の版以下はすべて B に含まれている扱いになる。B の生成後に「B の版以下の番号」を持つ V が
 *       main へ入ると（例: B 生成より前に採番して長く開いていた PR）、旧 V 経由の DB には適用されるのに
 *       B 経由の DB では適用されず、環境間でスキーマが黙って分岐する。B 生成時に含めた V の一覧（マニフェスト
 *       {@code backend/scripts/migration-baseline/manifests/B{版}__baseline.v-files.txt}）に無い V で、
 *       版が B 以下のものを拒否する。直し方は、origin/main 全体の最大 major + 1 で採番し直すこと。</li>
 *   <li><b>B は積み増し（旧 B を消さない）</b>: B を再生成するとき旧 B を消すと、旧 B で作った DB の履歴に
 *       ある B がローカルに見つからず、Flyway の validate が落ちて起動できなくなる。B は複数あってよく、
 *       空 DB では Flyway が最新の B を選ぶ。B とマニフェストが 1 対 1 で揃っていることを検査し、
 *       旧 B だけを消す変更（マニフェストが孤立する）を拒否する。</li>
 *   <li><b>旧 V は消さない</b>: マニフェストに載った V（B に含めた V）がすべて {@code db/migration} に残っていること。</li>
 * </ul>
 *
 * <p>最新の B と旧 V 全適用の同値性（スキーマ・行の中身・VIEW 定義）は Docker を要する
 * {@code FlywayBaselineEquivalenceTest} が守る。</p>
 */
class FlywayBaselineVersionGuardTest {

    private static final Path MIGRATION_DIR = Paths.get("src", "main", "resources", "db", "migration");
    private static final Path BASELINE_DIR = Paths.get("src", "main", "resources", "db", "migration-baseline");
    private static final Path MANIFEST_DIR = Paths.get("scripts", "migration-baseline", "manifests");

    private static final Pattern BASELINE_NAME = Pattern.compile("^B(\\d+\\.\\d{14})__baseline\\.sql$");
    private static final Pattern VERSIONED_NAME = Pattern.compile("^V([0-9.]+)__.*\\.sql$");
    private static final String MANIFEST_SUFFIX = "__baseline.v-files.txt";

    @Test
    @DisplayName("B の版以下の番号を持つ V は、その B の生成時に含めた V（マニフェスト）だけである（後から入った版 ≤ B の V を拒否）")
    void B以下の版の新規Vを拒否する() throws IOException {
        List<String> violations = new ArrayList<>();
        for (String b : baselineFiles()) {
            MigrationVersion bVersion = MigrationVersion.fromVersion(versionOf(BASELINE_NAME, b));
            Set<String> manifest = readManifest(b);
            for (String v : versionedFiles()) {
                MigrationVersion vVersion = MigrationVersion.fromVersion(versionOf(VERSIONED_NAME, v));
                if (vVersion.compareTo(bVersion) <= 0 && !manifest.contains(v)) {
                    violations.add(v + "（" + b + " の版以下）");
                }
            }
        }
        if (!violations.isEmpty()) {
            fail("ベースライン B の版以下の番号を持つ新規 V があります。B で作った DB ではこの V が適用されず、"
                    + "旧 V で作った DB とスキーマが黙って分岐します（backend/.claudecode.md §18）。\n"
                    + "origin/main 全体の最大 major + 1 で採番し直してください"
                    + "（V{major}.{date -u '+%Y%m%d%H%M%S'}__{説明}.sql）。\n違反:\n  ✗ "
                    + String.join("\n  ✗ ", violations));
        }
    }

    @Test
    @DisplayName("サブディレクトリに置いた版 ≤ B の V も拾う（Flyway は db/migration を再帰的に読む）")
    void サブディレクトリのVも検査対象(@TempDir Path tmp) throws IOException {
        Path sub = Files.createDirectories(tmp.resolve("sub").resolve("deeper"));
        Files.writeString(sub.resolve("V1.20200101000000__nested.sql"), "SELECT 1;");
        Files.writeString(tmp.resolve("V2.20200101000000__top.sql"), "SELECT 1;");
        assertEquals(List.of("V1.20200101000000__nested.sql", "V2.20200101000000__top.sql"), versionedFilesIn(tmp));
    }

    @Test
    @DisplayName("B とマニフェストは 1 対 1（B は積み増し。旧 B を消すとその B で作った DB が起動できない）")
    void Bとマニフェストが1対1で揃っている() throws IOException {
        List<String> baselines = baselineFiles();
        assertTrue(!baselines.isEmpty(), "db/migration-baseline に B ファイルが 1 本も無い");

        Set<String> expectedManifests = new LinkedHashSet<>();
        for (String b : baselines) {
            expectedManifests.add(b.substring(0, b.length() - "__baseline.sql".length()) + MANIFEST_SUFFIX);
        }
        Set<String> actualManifests = new LinkedHashSet<>(listNames(MANIFEST_DIR));
        List<String> problems = new ArrayList<>();
        for (String m : expectedManifests) {
            if (!actualManifests.contains(m)) {
                problems.add("マニフェストが無い: " + MANIFEST_DIR.resolve(m));
            }
        }
        for (String m : actualManifests) {
            if (!expectedManifests.contains(m)) {
                problems.add("対応する B が無いマニフェスト（旧 B を消していないか。B は積み増し方式）: " + m);
            }
        }
        if (!problems.isEmpty()) {
            fail(String.join("\n", problems));
        }
    }

    @Test
    @DisplayName("B の版はマニフェスト中の V の最大版と一致し、マニフェストの V はすべて db/migration に残っている")
    void マニフェストの整合() throws IOException {
        Set<String> existing = new LinkedHashSet<>(versionedFiles());
        List<String> problems = new ArrayList<>();
        for (String b : baselineFiles()) {
            MigrationVersion bVersion = MigrationVersion.fromVersion(versionOf(BASELINE_NAME, b));
            MigrationVersion max = null;
            for (String v : readManifest(b)) {
                if (!existing.contains(v)) {
                    problems.add(b + " に含めた V が db/migration から消えている（旧 V は削除しない）: " + v);
                }
                MigrationVersion mv = MigrationVersion.fromVersion(versionOf(VERSIONED_NAME, v));
                if (max == null || mv.compareTo(max) > 0) {
                    max = mv;
                }
            }
            if (max == null || max.compareTo(bVersion) != 0) {
                problems.add(b + " の版がマニフェストの最大版 " + max + " と一致しない");
            }
        }
        if (!problems.isEmpty()) {
            fail(String.join("\n", problems));
        }
    }

    // ---- 部品 ----

    private static List<String> baselineFiles() throws IOException {
        List<String> out = new ArrayList<>();
        for (String name : listNames(BASELINE_DIR)) {
            assertTrue(BASELINE_NAME.matcher(name).matches(),
                    "db/migration-baseline には B{major}.{14桁}__baseline.sql だけを置く: " + name);
            out.add(name);
        }
        return out;
    }

    private static List<String> versionedFiles() throws IOException {
        return versionedFilesIn(MIGRATION_DIR);
    }

    private static List<String> versionedFilesIn(Path dir) throws IOException {
        return listNames(dir).stream().filter(n -> VERSIONED_NAME.matcher(n).matches()).toList();
    }

    private static Set<String> readManifest(String baselineFile) throws IOException {
        Path p = MANIFEST_DIR.resolve(
                baselineFile.substring(0, baselineFile.length() - "__baseline.sql".length()) + MANIFEST_SUFFIX);
        assertTrue(Files.isRegularFile(p), "マニフェストが無い: " + p.toAbsolutePath());
        Set<String> out = new LinkedHashSet<>();
        for (String line : Files.readAllLines(p, StandardCharsets.UTF_8)) {
            String s = line.strip();
            if (!s.isEmpty() && !s.startsWith("#")) {
                out.add(s);
            }
        }
        return out;
    }

    private static String versionOf(Pattern p, String name) {
        Matcher m = p.matcher(name);
        assertTrue(m.matches(), name + " は " + p + " に一致しない");
        return m.group(1);
    }

    private static List<String> listNames(Path dir) throws IOException {
        assertTrue(Files.isDirectory(dir), "ディレクトリが無い: " + dir.toAbsolutePath());
        try (Stream<Path> s = Files.walk(dir)) { // Flyway は再帰的に読むためサブディレクトリも対象
            return s.filter(Files::isRegularFile).map(p -> p.getFileName().toString()).sorted().toList();
        }
    }
}
