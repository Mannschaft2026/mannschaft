package com.mannschaft.app.moduleevent.report;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.catchThrowable;

/** 実Gitの固定SHAで、登録一覧の構造とappend-only契約を固定する。 */
class ModuleRegistrationListTest {
    private static final Path LIST = Path.of("backend/src/test/resources/modulith/required-modules.txt");
    private static final Path GATE = Path.of(
            "backend/src/test/java/com/mannschaft/app/moduleevent/report/ModuleRegistrationList.java");
    private static final Set<String> KNOWN = Set.of("alpha", "beta", "clean");
    @TempDir Path temporary;

    @Test
    void 有効なmodule識別子を読み込む() throws IOException {
        Path list = temporary.resolve("valid.txt");
        Files.writeString(list, "alpha\nbeta\n");

        assertThat(ModuleRegistrationList.read(list, KNOWN)).containsExactlyInAnyOrder("alpha", "beta");
    }

    @Test
    void 初期空一覧は成功する() throws IOException {
        Path list = temporary.resolve("empty.txt");
        Files.writeString(list, "");

        assertThat(ModuleRegistrationList.read(list, KNOWN)).isEmpty();
    }

    @Test
    void 未知のmodule識別子を拒否する() throws IOException {
        Path list = temporary.resolve("unknown.txt");
        Files.writeString(list, "alph_typo\n");

        assertThat(catchThrowable(() -> ModuleRegistrationList.read(list, KNOWN)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("alph_typo");
    }

    @Test
    void 重複行を集合化で隠さず拒否する() throws IOException {
        Path list = temporary.resolve("duplicate.txt");
        Files.writeString(list, "alpha\nalpha\n");

        assertThat(catchThrowable(() -> ModuleRegistrationList.read(list, KNOWN)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("alpha");
    }

    @Test
    void 一覧ファイル欠落は初期空一覧として扱わない() {
        assertThat(catchThrowable(() -> ModuleRegistrationList.read(temporary.resolve("missing.txt"), KNOWN)))
                .isInstanceOf(IOException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"alpha\nbeta\n", ""})
    void 作業木だけでの登録追加と削除は固定Headとの差分として拒否する(String workingContent) throws Exception {
        Path repository = repository("working-drift");
        String head = commitList(repository, "alpha\n");
        Set<String> required = ModuleRegistrationList.requireAppendOnly(repository, LIST, "local", null, head, KNOWN);
        Files.writeString(repository.resolve(LIST), workingContent);

        assertThat(catchThrowable(() -> ModuleRegistrationList.requireWorkingTreeMatch(
                repository.resolve(LIST), KNOWN, required)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("固定HEAD");
        assertThat(required).containsExactly("alpha");
    }

    @Test
    void 作業木と固定Headの登録集合が一致すれば成功する() throws Exception {
        Path repository = repository("matching-working-list");
        String head = commitList(repository, "alpha\nbeta\n");
        Set<String> required = ModuleRegistrationList.requireAppendOnly(repository, LIST, "local", null, head, KNOWN);

        assertThatCode(() -> ModuleRegistrationList.requireWorkingTreeMatch(
                repository.resolve(LIST), KNOWN, required)).doesNotThrowAnyException();
    }

    @ParameterizedTest
    @ValueSource(strings = {"pull_request", "merge_group", "push"})
    void イベントの比較元に既存登録があれば削除を拒否する(String event) throws Exception {
        Path repository = repository("deletion");
        String base = commitList(repository, "alpha\nbeta\n");
        String head = commitList(repository, "beta\n");
        Path payload = payload(event, base, head);

        assertThat(catchThrowable(() -> require(repository, event, payload, head)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("alpha");
    }

    @ParameterizedTest
    @ValueSource(strings = {"pull_request", "merge_group", "push"})
    void 既存登録の空置換を拒否する(String event) throws Exception {
        Path repository = repository("empty-replacement");
        String base = commitList(repository, "alpha\n");
        String head = commitList(repository, "");

        assertThat(catchThrowable(() -> require(repository, event, payload(event, base, head), head)))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void 一覧ファイルごとの削除も拒否する() throws Exception {
        Path repository = repository("file-deletion");
        String base = commitList(repository, "alpha\n");
        Files.delete(repository.resolve(LIST));
        String head = commit(repository);

        assertThat(catchThrowable(() -> require(repository, "pull_request", payload("pull_request", base, head), head)))
                .isInstanceOf(IOException.class);
    }

    @Test
    void 一覧とゲートが未導入の比較元から初期空一覧の導入は成功する() throws Exception {
        Path repository = repository("first-registration");
        Files.writeString(repository.resolve("seed.txt"), "初回\n");
        String base = commit(repository);
        introduceGate(repository);
        String head = commitList(repository, "");

        assertThatCode(() -> require(repository, "pull_request", payload("pull_request", base, head), head))
                .doesNotThrowAnyException();
    }

    @Test
    void 一覧とゲートが未導入でも初回の非空一覧を拒否する() throws Exception {
        Path repository = repository("nonempty-bootstrap");
        Files.writeString(repository.resolve("seed.txt"), "初回\n");
        String base = commit(repository);
        introduceGate(repository);
        String head = commitList(repository, "alpha\n");

        assertThat(catchThrowable(() -> require(repository, "pull_request", payload("pull_request", base, head), head)))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void ゲート導入済み比較元の一覧欠落は初回扱いにせず拒否する() throws Exception {
        Path repository = repository("missing-list-after-gate");
        introduceGate(repository);
        String base = commit(repository);
        String head = commitList(repository, "");

        assertThat(catchThrowable(() -> require(repository, "pull_request", payload("pull_request", base, head), head)))
                .isInstanceOf(IOException.class);
    }

    @Test
    void 追加だけなら成功する() throws Exception {
        Path repository = repository("addition");
        String base = commitList(repository, "alpha\n");
        String head = commitList(repository, "alpha\nbeta\n");

        assertThatCode(() -> require(repository, "merge_group", payload("merge_group", base, head), head))
                .doesNotThrowAnyException();
    }

    @Test
    void 作業木と可動branchでなく指定headShaの削除を検出する() throws Exception {
        Path repository = repository("fixed-head");
        String base = commitList(repository, "alpha\nbeta\n");
        String head = commitList(repository, "beta\n");
        commitList(repository, "alpha\nbeta\nclean\n");

        assertThat(catchThrowable(() -> require(repository, "push", payload("push", base, head), head)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("alpha");
    }

    @Test
    void 浅いcheckoutはoriginから比較元の実オブジェクトを取得する() throws Exception {
        Path origin = repository("origin");
        String base = commitList(origin, "alpha\n");
        String head = commitList(origin, "alpha\nbeta\n");
        Path shallow = temporary.resolve("shallow");
        git(temporary, "clone", "--depth=1", origin.toUri().toString(), shallow.toString());
        assertThat(git(shallow, "rev-parse", "--is-shallow-repository")).isEqualTo("true");
        assertThat(gitExit(shallow, "cat-file", "-e", base + "^{commit}")).isNotZero();

        require(shallow, "pull_request", payload("pull_request", base, head), head);

        assertThat(gitExit(shallow, "cat-file", "-e", base + "^{commit}")).isZero();
        assertThat(git(shallow, "show", base + ":" + LIST)).isEqualTo("alpha");
    }

    @Test
    void 比較元オブジェクトを取得できない時は初期空一覧にしない() throws Exception {
        Path repository = repository("missing-object");
        String head = commitList(repository, "alpha\n");
        String missing = "1111111111111111111111111111111111111111";

        assertThat(catchThrowable(() -> require(repository, "push", payload("push", missing, head), head)))
                .isInstanceOf(IOException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"schedule", "workflow_dispatch"})
    void 定期と手動は比較元なしでも構造gateを実施する(String event) throws Exception {
        Path repository = repository("structure");
        String head = commitList(repository, "unknown\n");
        Path payload = temporary.resolve("event.json");
        Files.writeString(payload, "{}");

        assertThat(catchThrowable(() -> require(repository, event, payload, head)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("unknown");
    }

    @ParameterizedTest
    @ValueSource(strings = {"schedule", "workflow_dispatch"})
    void 定期と手動は有効一覧なら比較元を要求しない(String event) throws Exception {
        Path repository = repository("no-comparison");
        String head = commitList(repository, "alpha\n");
        Path payload = temporary.resolve("event.json");
        Files.writeString(payload, "{}");

        assertThatCode(() -> require(repository, event, payload, head)).doesNotThrowAnyException();
    }

    private void require(Path repository, String event, Path payload, String head) throws IOException {
        ModuleRegistrationList.requireAppendOnly(repository, LIST, event, payload, head, KNOWN);
    }

    private Path repository(String name) throws Exception {
        Path repository = Files.createDirectory(temporary.resolve(name));
        git(repository, "init", "-b", "main");
        git(repository, "config", "user.name", "登録一覧試練");
        git(repository, "config", "user.email", "modulith-test@example.invalid");
        return repository;
    }

    private void introduceGate(Path repository) throws IOException {
        Files.createDirectories(repository.resolve(GATE).getParent());
        Files.writeString(repository.resolve(GATE), """
                package com.mannschaft.app.moduleevent.report;
                final class ModuleRegistrationList { }
                """);
    }

    private String commitList(Path repository, String content) throws Exception {
        Files.createDirectories(repository.resolve(LIST).getParent());
        Files.writeString(repository.resolve(LIST), content);
        return commit(repository);
    }

    private String commit(Path repository) throws Exception {
        git(repository, "add", "-A");
        git(repository, "commit", "--no-gpg-sign", "-m", "試練の固定入力");
        return git(repository, "rev-parse", "HEAD");
    }

    private Path payload(String event, String base, String head) throws IOException {
        // 誤って別イベントのbaseを採る実装を落とすため、非対象フィールドは実在しないSHAにする。
        String decoy = "2222222222222222222222222222222222222222";
        String prBase = event.equals("pull_request") ? base : decoy;
        String groupBase = event.equals("merge_group") ? base : decoy;
        String before = event.equals("push") ? base : decoy;
        Path payload = temporary.resolve("event.json");
        Files.writeString(payload, """
                {"pull_request":{"base":{"sha":"%s"},"head":{"sha":"%s"}},
                 "merge_group":{"base_sha":"%s","head_sha":"%s"},
                 "ref":"refs/heads/main","before":"%s","after":"%s"}
                """.formatted(prBase, head, groupBase, head, before, head));
        return payload;
    }

    private String git(Path directory, String... args) throws Exception {
        Process process = gitProcess(directory, args);
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
        assertThat(process.waitFor()).as("git %s: %s", List.of(args), output).isZero();
        return output;
    }

    private int gitExit(Path directory, String... args) throws Exception {
        Process process = gitProcess(directory, args);
        process.getInputStream().readAllBytes();
        return process.waitFor();
    }

    private Process gitProcess(Path directory, String... args) throws IOException {
        List<String> command = new ArrayList<>(List.of("git", "-c", "core.hooksPath=/dev/null"));
        command.addAll(List.of(args));
        return new ProcessBuilder(command).directory(directory.toFile()).redirectErrorStream(true).start();
    }
}
