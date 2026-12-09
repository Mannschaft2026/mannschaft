package com.mannschaft.app.moduleevent.report;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/** 正規module名の一覧と、イベントに固定されたGit blobの追加専用契約を検証する。 */
final class ModuleRegistrationList {
    private static final String GATE =
            "backend/src/test/java/com/mannschaft/app/moduleevent/report/ModuleRegistrationList.java";

    private ModuleRegistrationList() {
    }

    static Set<String> read(Path list, Set<String> knownModules) throws IOException {
        return parse(Files.readString(list, StandardCharsets.UTF_8), knownModules);
    }

    static void requireWorkingTreeMatch(Path list, Set<String> knownModules, Set<String> fixedHead)
            throws IOException {
        if (!read(list, knownModules).equals(fixedHead)) {
            throw new IllegalStateException("作業木の登録一覧が固定HEADと一致しない。登録変更をcommitして再実行すること");
        }
    }

    private static Set<String> parse(String content, Set<String> knownModules) {
        Set<String> result = new LinkedHashSet<>();
        for (String line : content.lines().toList()) {
            if (line.isEmpty()) {
                continue;
            }
            if (!line.matches("[a-z][a-z0-9]*(?:[._-][a-z0-9]+)*") || !knownModules.contains(line)) {
                throw new IllegalArgumentException("不正または未知のmodule識別子: " + line);
            }
            if (!result.add(line)) {
                throw new IllegalArgumentException("重複module識別子: " + line);
            }
        }
        return Set.copyOf(result);
    }

    static String checkoutHead(Path repository) throws IOException {
        GitResult result = git(repository, "rev-parse", "HEAD");
        if (result.exit() != 0) {
            throw new IOException("checkout HEADの取得に失敗");
        }
        return result.output().trim();
    }

    static void requireCheckout(Path repository, String headSha) throws IOException {
        validateSha(headSha);
        if (!checkoutHead(repository).equalsIgnoreCase(headSha)) {
            throw new IllegalStateException("checkout HEADとGITHUB_SHAが一致しない");
        }
        if (!exists(repository, headSha, GATE)) {
            throw new IOException("HEADの登録gateが欠落している");
        }
    }

    static Set<String> requireAppendOnly(Path repository, Path relativeList, String eventName,
            Path eventPayload, String headSha, Set<String> knownModules) throws IOException {
        validateSha(headSha);
        String list = relativeList.toString().replace('\\', '/');
        Set<String> head = parse(blob(repository, headSha, list), knownModules);
        if (!Set.of("pull_request", "merge_group", "push").contains(eventName)) {
            if (!Set.of("schedule", "workflow_dispatch", "local").contains(eventName)) {
                throw new IllegalArgumentException("未対応イベント: " + eventName);
            }
            System.out.println("登録一覧の比較を省略（" + eventName + "）。HEAD構造とmodule gateは実施する。");
            return head;
        }
        JsonNode event = new ObjectMapper().readTree(Files.readString(eventPayload));
        String baseSha = switch (eventName) {
            case "pull_request" -> event.path("pull_request").path("base").path("sha").asText();
            case "merge_group" -> event.path("merge_group").path("base_sha").asText();
            default -> event.path("before").asText();
        };
        validateSha(baseSha);
        ensureCommit(repository, baseSha);
        if (!exists(repository, baseSha, list)) {
            if (exists(repository, baseSha, GATE)) {
                throw new IOException("導入済みgateの比較元一覧が欠落している");
            }
            if (!head.isEmpty()) {
                throw new IllegalStateException("初回導入の登録一覧は空でなければならない");
            }
            return head;
        }
        Set<String> base = parse(blob(repository, baseSha, list), knownModules);
        Set<String> removed = new LinkedHashSet<>(base);
        removed.removeAll(head);
        if (!removed.isEmpty()) {
            throw new IllegalStateException("登録moduleの削除は禁止: " + removed);
        }
        return head;
    }

    private static void validateSha(String sha) {
        if (sha == null || !sha.matches("(?i)[0-9a-f]{40}") || sha.matches("0{40}")) {
            throw new IllegalArgumentException("有効な固定commit SHAが必要");
        }
    }

    private static void ensureCommit(Path repository, String sha) throws IOException {
        if (git(repository, "cat-file", "-e", sha + "^{commit}").exit() == 0) {
            return;
        }
        if (!git(repository, "rev-parse", "--is-shallow-repository").output().trim().equals("true")) {
            throw new IOException("比較元commitオブジェクトが存在しない");
        }
        if (git(repository, "fetch", "--no-tags", "--depth=1", "--no-write-fetch-head", "origin", sha).exit() != 0
                || git(repository, "cat-file", "-e", sha + "^{commit}").exit() != 0) {
            throw new IOException("比較元commitオブジェクトの取得に失敗");
        }
    }

    private static boolean exists(Path repository, String sha, String path) throws IOException {
        // ls-tree失敗とblob不在を区別し、Git障害を初回導入に読み替えない。
        GitResult result = git(repository, "ls-tree", "--name-only", sha, "--", path);
        if (result.exit() != 0) {
            throw new IOException("固定commitのtree取得に失敗");
        }
        return !result.output().isBlank();
    }

    private static String blob(Path repository, String sha, String path) throws IOException {
        GitResult result = git(repository, "show", sha + ":" + path);
        if (result.exit() != 0) {
            throw new IOException("固定commitの登録一覧blob取得に失敗");
        }
        return result.output();
    }

    private static GitResult git(Path repository, String... arguments) throws IOException {
        List<String> command = new ArrayList<>(List.of("git"));
        command.addAll(List.of(arguments));
        Path output = Files.createTempFile("modulith-git-", ".txt");
        try {
            ProcessBuilder builder = new ProcessBuilder(command).directory(repository.toFile())
                    .redirectOutput(output.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD);
            builder.environment().put("GIT_TERMINAL_PROMPT", "0");
            Process process = builder.start();
            try {
                if (!process.waitFor(60, TimeUnit.SECONDS)) {
                    process.destroyForcibly();
                    throw new IOException("Git処理が制限時間を超過した");
                }
                return new GitResult(process.exitValue(), Files.readString(output));
            } catch (InterruptedException exception) {
                process.destroyForcibly();
                Thread.currentThread().interrupt();
                throw new IOException("Git処理が中断された", exception);
            }
        } finally {
            Files.deleteIfExists(output);
        }
    }

    private record GitResult(int exit, String output) {
    }
}
