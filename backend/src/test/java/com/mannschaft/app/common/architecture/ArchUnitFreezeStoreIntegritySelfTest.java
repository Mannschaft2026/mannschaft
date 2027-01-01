package com.mannschaft.app.common.architecture;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.stream.Collectors;

import static com.mannschaft.app.common.architecture.ArchUnitFreezeStoreIntegrityTest.verifyStoreCounts;
import static com.mannschaft.app.common.architecture.ArchUnitFreezeStoreIntegrityTest.verifyStoreMapping;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** 正本を書き換えず、凍結番人自身の検出漏れと境界を実ファイルで検証する。 */
@Tag(ArchUnitTestTag.ARCHUNIT)
class ArchUnitFreezeStoreIntegritySelfTest {
    private static final String SERVICE_API = "service API must not expose entities in signature (D-1 API boundary)";
    /** 第 8 ストア（CMP-261012-2337 金銭系 Service の認可経由の番人）のルール説明。 */
    private static final String MONEY = "money service methods must not be callable without authorization (CMP-261012-2337)";
    private static final List<ArchUnitFreezeStoreIntegrityTest.FrozenStoreExpectation> EIGHT = List.of(
        expectation("public controller endpoints must have an authorization signal (Wave4)", "authz", 0),
        expectation("no cross-domain entity dependency (D-1)", "entity", 1),
        expectation("transactional should not span other-domain repositories (D-3)", "tx", 1),
        expectation("transactional entry should not transitively reach other-domain repositories (D-3T)", "transitive", 1),
        expectation("entities should extend UuidV7Entity (D-2b)", "uuid", 1),
        expectation("no cross-domain repository dependency (D-5)", "repository", 1),
        expectation(SERVICE_API, "service-api", 1),
        expectation(MONEY, "money-authz", 1));

    @TempDir
    Path storeDir;

    @Test
    void 正本の期待登録はServiceAPIと金銭系を含む八ルールである() {
        Set<String> actual = ArchUnitFreezeStoreIntegrityTest.EXPECTATIONS.stream()
            .map(ArchUnitFreezeStoreIntegrityTest.FrozenStoreExpectation::ruleDescription)
            .collect(Collectors.toSet());
        Set<String> required = EIGHT.stream()
            .map(ArchUnitFreezeStoreIntegrityTest.FrozenStoreExpectation::ruleDescription)
            .collect(Collectors.toSet());
        assertEquals(required, actual);
    }

    @Test
    void 八登録と空Authzおよび日本語の正常ストアは通る() throws IOException {
        writeFixture(EIGHT);
        assertDoesNotThrow(() -> verifyStoreMapping(storeDir, EIGHT));
        assertDoesNotThrow(() -> verifyStoreCounts(storeDir, EIGHT));
    }

    @Test
    void ServiceAPI登録がstoredRulesから欠落したら拒否する() throws IOException {
        writeFixture(EIGHT);
        writeRules(without(SERVICE_API));
        assertThrows(AssertionError.class, () -> verifyStoreMapping(storeDir, EIGHT));
    }

    @Test
    void 金銭系の登録がstoredRulesから欠落したら拒否する() throws IOException {
        writeFixture(EIGHT);
        writeRules(without(MONEY));
        assertThrows(AssertionError.class, () -> verifyStoreMapping(storeDir, EIGHT));
    }

    @Test
    void 期待側の登録が欠落してもstoredRulesに残るルールを拒否する() throws IOException {
        writeFixture(EIGHT);
        assertThrows(AssertionError.class, () -> verifyStoreMapping(storeDir, EIGHT.subList(0, 7)));
    }

    @Test
    void 未知の九番目ルールを拒否する() throws IOException {
        writeFixture(EIGHT);
        List<ArchUnitFreezeStoreIntegrityTest.FrozenStoreExpectation> extra = new ArrayList<>(EIGHT);
        extra.add(expectation("未承認のルール", "unknown", 0));
        writeRules(extra);
        assertThrows(AssertionError.class, () -> verifyStoreMapping(storeDir, EIGHT));
    }

    @Test
    void UUIDの取り違えを拒否する() throws IOException {
        writeFixture(EIGHT);
        List<ArchUnitFreezeStoreIntegrityTest.FrozenStoreExpectation> wrong = new ArrayList<>(EIGHT);
        wrong.set(6, expectation(SERVICE_API, "wrong-uuid", 1));
        writeRules(wrong);
        assertThrows(AssertionError.class, () -> verifyStoreMapping(storeDir, EIGHT));
    }

    @Test
    void 別ルールに同じUUIDを期待しても拒否する() throws IOException {
        List<ArchUnitFreezeStoreIntegrityTest.FrozenStoreExpectation> duplicate = List.of(
            expectation("ルール一", "same-uuid", 1), expectation("ルール二", "same-uuid", 1));
        writeFixture(duplicate);
        assertThrows(AssertionError.class, () -> verifyStoreMapping(storeDir, duplicate));
    }

    @Test
    void storedRulesの欠損を拒否する() throws IOException {
        writeFixture(EIGHT);
        Files.delete(storeDir.resolve("stored.rules"));
        assertThrows(AssertionError.class, () -> verifyStoreMapping(storeDir, EIGHT));
    }

    @Test
    void ServiceAPI実ストアの欠損を拒否する() throws IOException {
        writeFixture(EIGHT);
        Files.delete(storeDir.resolve("service-api"));
        assertThrows(AssertionError.class, () -> verifyStoreCounts(storeDir, EIGHT));
    }

    @Test
    void 凍結行が一行増えたら拒否する() throws IOException {
        writeFixture(EIGHT);
        Files.write(storeDir.resolve("service-api"), List.of("元の違反", "新しい違反"), StandardCharsets.UTF_8);
        assertThrows(AssertionError.class, () -> verifyStoreCounts(storeDir, EIGHT));
    }

    @Test
    void 凍結行が一行減っても上限未満なので通る() throws IOException {
        writeFixture(EIGHT);
        Files.write(storeDir.resolve("service-api"), List.of(), StandardCharsets.UTF_8);
        assertDoesNotThrow(() -> verifyStoreCounts(storeDir, EIGHT));
    }

    @Test
    void 同文言の二行は上限内でも拒否する() throws IOException {
        List<ArchUnitFreezeStoreIntegrityTest.FrozenStoreExpectation> duplicateLines =
            List.of(expectation(SERVICE_API, "duplicate-lines", 2));
        writeFixture(duplicateLines);
        Files.write(storeDir.resolve("duplicate-lines"),
            java.util.Collections.nCopies(2, fixtureLines(SERVICE_API, 1).getFirst()));
        assertThrows(AssertionError.class, () -> verifyStoreCounts(storeDir, duplicateLines));
        assertThrows(AssertionError.class, () -> verifyStoreCounts(storeDir,
            List.of(expectation(SERVICE_API, "duplicate-lines", 1))));
    }

    @Test
    void 全八ストアは上限ちょうどと一件未満と空で通り一件超過を拒否する() throws IOException {
        for (var e : ArchUnitFreezeStoreIntegrityTest.EXPECTATIONS) {
            var limit = expectation(e.ruleDescription(), e.storeFileName(), 2);
            for (int count : List.of(2, 1, 0)) {
                Files.write(storeDir.resolve(e.storeFileName()), fixtureLines(e.ruleDescription(), count));
                assertDoesNotThrow(() -> verifyStoreCounts(storeDir, List.of(limit)), e.ruleDescription());
            }
            Files.write(storeDir.resolve(e.storeFileName()), fixtureLines(e.ruleDescription(), 3));
            assertThrows(AssertionError.class, () -> verifyStoreCounts(storeDir, List.of(limit)));
            var zero = expectation(e.ruleDescription(), e.storeFileName(), 0);
            Files.write(storeDir.resolve(e.storeFileName()), List.of());
            assertDoesNotThrow(() -> verifyStoreCounts(storeDir, List.of(zero)));
            Files.write(storeDir.resolve(e.storeFileName()), fixtureLines(e.ruleDescription(), 1));
            assertThrows(AssertionError.class, () -> verifyStoreCounts(storeDir, List.of(zero)));
        }
    }

    @Test
    void 全八形式の重複と逆順と空白行と空行と別形式は拒否する() throws IOException {
        for (var e : ArchUnitFreezeStoreIntegrityTest.EXPECTATIONS) {
            List<String> valid = fixtureLines(e.ruleDescription(), 2);
            int next = (ArchUnitFreezeStoreIntegrityTest.EXPECTATIONS.indexOf(e) + 1)
                % ArchUnitFreezeStoreIntegrityTest.EXPECTATIONS.size();
            String otherRule = ArchUnitFreezeStoreIntegrityTest.EXPECTATIONS.get(next).ruleDescription();
            for (List<String> invalid : List.of(List.of(valid.getFirst(), valid.getFirst()),
                    valid.reversed(), List.of(" "), List.of(""), List.of("別の形式"), fixtureLines(otherRule, 1))) {
                Files.write(storeDir.resolve(e.storeFileName()), invalid);
                var limit = expectation(e.ruleDescription(), e.storeFileName(), invalid.size());
                assertThrows(AssertionError.class, () -> verifyStoreCounts(storeDir, List.of(limit)),
                    e.ruleDescription() + ": " + invalid);
            }
        }
    }

    @Test
    void 三依存ストアの旧形式と識別suffix欠落は拒否する() throws IOException {
        for (var e : ArchUnitFreezeStoreIntegrityTest.EXPECTATIONS) {
            String line = fixtureLines(e.ruleDescription(), 1).getFirst();
            if (!line.contains(" | dependency: ")) {
                continue;
            }
            for (String invalid : List.of(line.substring(0, line.indexOf(" | dependency: ")),
                    line.replace(" [occurrence=1]", ""))) {
                Files.writeString(storeDir.resolve(e.storeFileName()), invalid + "\n");
                var one = expectation(e.ruleDescription(), e.storeFileName(), 1);
                assertThrows(AssertionError.class, () -> verifyStoreCounts(storeDir, List.of(one)));
            }
        }
    }

    @Test
    void storedRulesの同じキー二重登録は同じ値でも拒否する() throws IOException {
        writeFixture(EIGHT);
        Properties duplicate = new Properties();
        duplicate.setProperty(SERVICE_API, "service-api");
        try (OutputStream out = Files.newOutputStream(storeDir.resolve("stored.rules"),
                java.nio.file.StandardOpenOption.APPEND)) {
            duplicate.store(out, "二重登録");
        }
        assertThrows(AssertionError.class, () -> verifyStoreMapping(storeDir, EIGHT));
    }

    @Test
    void 余分な実ファイルを拒否する() throws IOException {
        writeFixture(EIGHT);
        Files.writeString(storeDir.resolve("unexpected-store"), "");
        assertThrows(AssertionError.class, () -> verifyStoreMapping(storeDir, EIGHT));
    }

    // ─────────────────────────────────────────────────────────────
    // AC-6(i) 第 8 ストア（金銭系の番人）の行の形式
    // ─────────────────────────────────────────────────────────────

    /** 実際の γ の行（偵察 out22 の 22 件版）からプリミティブ型を含むもの（AC-5 中-1）と、両形式の代表。 */
    private static final List<String> MONEY_VALID_ROWS = List.of(
        moneyOrphan("com.mannschaft.app.billing.BillingContractPriceReconcileService.reconcile(java.util.UUID, long)"),
        moneyOrphan("com.mannschaft.app.payment.service.PaymentGateService.resolveState("
            + "boolean, com.mannschaft.app.payment.dto.GateCheckResponse)"),
        moneyOrphan("com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationOperationJournal.findOpen(int)"),
        moneyOrphan("com.mannschaft.app.market.service.MarketQueryService.getSummary()"),
        moneyOrphan("com.mannschaft.app.alpha.service.OuterService$Inner.settle(com.mannschaft.app.alpha.dto.Key$Part)"),
        moneyEntry("com.mannschaft.app.payment.controller.TeamPaymentRequestController.detail(java.lang.Long, java.util.UUID)",
            "com.mannschaft.app.payment.service.PaymentRequestService.requireRequestOfTeam(java.lang.Long, java.util.UUID)"),
        moneyEntry("com.mannschaft.app.recruitment.controller.RecruitmentNoShowController.resolveDispute(java.lang.Long, long)",
            "com.mannschaft.app.recruitment.service.RecruitmentNoShowService.getDisputeDeadlineAt(java.lang.Long)"));

    @Test
    void 金銭系の両形式とプリミティブ型と入れ子クラスの行は通る() throws IOException {
        List<String> rows = MONEY_VALID_ROWS.stream().sorted().toList();
        Files.write(storeDir.resolve("money-authz"), rows, StandardCharsets.UTF_8);
        assertDoesNotThrow(() -> verifyStoreCounts(storeDir,
            List.of(expectation(MONEY, "money-authz", rows.size()))));
    }

    @Test
    void 金銭系の参照型のLongとプリミティブのlongは別の行として扱う() throws IOException {
        List<String> rows = List.of(
            moneyOrphan("com.mannschaft.app.alpha.service.QuoteService.quote(java.lang.Long)"),
            moneyOrphan("com.mannschaft.app.alpha.service.QuoteService.quote(long)"));
        assertEquals(rows, rows.stream().sorted().toList(), "自然順");
        Files.write(storeDir.resolve("money-authz"), rows, StandardCharsets.UTF_8);
        assertDoesNotThrow(() -> verifyStoreCounts(storeDir, List.of(expectation(MONEY, "money-authz", 2))),
            "重複ではない 2 行として受け付ける");
        assertThrows(AssertionError.class,
            () -> verifyStoreCounts(storeDir, List.of(expectation(MONEY, "money-authz", 1))),
            "2 行と数える（上限 1 を超える）");
    }

    @Test
    void 金銭系の行番号つきと種類なしと参照型の単純名の行は拒否する() throws IOException {
        String orphan = moneyOrphan("com.mannschaft.app.alpha.service.RefundService.refund(java.lang.Long)");
        String entry = moneyEntry("com.mannschaft.app.alpha.controller.RefundController.refund(java.lang.Long)",
            "com.mannschaft.app.alpha.service.RefundService.refund(java.lang.Long)");
        List<String> invalid = List.of(
            orphan + " at (RefundService.java:42)",
            orphan.replace("refund(java.lang.Long)", "refund(java.lang.Long) (RefundService.java:42)"),
            entry + " at (RefundController.java:7)",
            orphan.replace(" [MONEY-ORPHAN]", ""),
            entry.replace(" [MONEY-ENTRY]", ""),
            orphan.replace("[MONEY-ORPHAN]", "[MONEY-ENTRY]"),
            entry.replace("[MONEY-ENTRY]", "[MONEY-ORPHAN]"),
            orphan.replace("(java.lang.Long)", "(Long)"),
            moneyOrphan("com.mannschaft.app.billing.BillingContractPriceReconcileService.reconcile(UUID, long)"),
            entry.replace("refund(java.lang.Long) [MONEY-ENTRY]", "refund(Long) [MONEY-ENTRY]"),
            entry.replace("RefundService.refund(java.lang.Long)", "RefundService.refund(Long)"),
            orphan.replace("(java.lang.Long)", "(java.lang.Long,long)"),
            "RefundService.refund(java.lang.Long) [MONEY-ORPHAN] is a money service method without authorization "
                + "and without production callers");
        // 正しい行が通ること（形式が登録されていること）を同じ試験で先に確かめ、拒否が形式未登録による空振りでないことを示す。
        Files.write(storeDir.resolve("money-authz"), List.of(entry, orphan).stream().sorted().toList());
        assertDoesNotThrow(() -> verifyStoreCounts(storeDir, List.of(expectation(MONEY, "money-authz", 2))));
        for (String line : invalid) {
            Files.writeString(storeDir.resolve("money-authz"), line + "\n");
            assertThrows(AssertionError.class,
                () -> verifyStoreCounts(storeDir, List.of(expectation(MONEY, "money-authz", 1))), line);
        }
    }

    /** 配列の引数型（{@code JavaClass#getName()} の表記・陣立て書 AC-5・検分 中-1）。プリミティブ・参照型・多次元。 */
    private static final List<String> MONEY_ARRAY_ROWS = List.of(
        moneyOrphan("com.mannschaft.app.alpha.service.SplitService.split([I)"),
        moneyOrphan("com.mannschaft.app.alpha.service.SplitService.split([J, [Ljava.lang.String;, [[J)"),
        moneyOrphan("com.mannschaft.app.alpha.service.SplitService.split([[Lcom.mannschaft.app.alpha.dto.Key$Part;, long)"),
        moneyOrphan("com.mannschaft.app.alpha.service.SplitService.split([Z, [B, [C, [S, [F, [D)"),
        // 次元数の上限（JVM の 255 次元）ちょうど。
        moneyOrphan("com.mannschaft.app.alpha.service.SplitService.split(" + "[".repeat(255) + "I)"),
        moneyOrphan("com.mannschaft.app.alpha.service.SplitService.split(" + "[".repeat(255) + "Ljava.lang.String;)"),
        moneyEntry("com.mannschaft.app.alpha.controller.SplitController.split([Ljava.lang.Long;)",
            "com.mannschaft.app.alpha.service.SplitService.split([I)"));

    @Test
    void 金銭系の配列の引数型のgetName表記の行は通る() throws IOException {
        List<String> rows = MONEY_ARRAY_ROWS.stream().sorted().toList();
        Files.write(storeDir.resolve("money-authz"), rows, StandardCharsets.UTF_8);
        assertDoesNotThrow(() -> verifyStoreCounts(storeDir,
            List.of(expectation(MONEY, "money-authz", rows.size()))));
    }

    @Test
    void 金銭系の不正な配列表記の行は拒否する() throws IOException {
        String valid = moneyOrphan("com.mannschaft.app.alpha.service.SplitService.split([Ljava.lang.String;)");
        List<String> invalid = List.of(
            valid.replace("([Ljava.lang.String;)", "(java.lang.String[])"),
            valid.replace("([Ljava.lang.String;)", "(long[])"),
            valid.replace("([Ljava.lang.String;)", "([Ljava.lang.String)"),
            valid.replace("([Ljava.lang.String;)", "([LString;)"),
            valid.replace("([Ljava.lang.String;)", "([Ljava.lang.String;;)"),
            valid.replace("([Ljava.lang.String;)", "([)"),
            valid.replace("([Ljava.lang.String;)", "([Q)"),
            valid.replace("([Ljava.lang.String;)", "([II)"),
            valid.replace("([Ljava.lang.String;)", "([I;)"),
            valid.replace("([Ljava.lang.String;)", "([L;)"),
            valid.replace("([Ljava.lang.String;)", "(I)"),
            valid.replace("([Ljava.lang.String;)", "([long)"),
            // クラス名の先頭が数字（JavaIdentifierStart でない）の参照型配列と通常の FQN（再検分 中-1）。
            valid.replace("([Ljava.lang.String;)", "([Ljava.lang.0Bad;)"),
            valid.replace("([Ljava.lang.String;)", "(java.lang.0Bad)"),
            valid.replace("([Ljava.lang.String;)", "(java.0lang.String)"),
            // 次元数の上限超え（256 次元。再検分 低-1）。
            valid.replace("([Ljava.lang.String;)", "(" + "[".repeat(256) + "I)"),
            valid.replace("([Ljava.lang.String;)", "(" + "[".repeat(256) + "Ljava.lang.String;)"));
        // 正しい配列の行が通ること（拒否が形式未対応による空振りでないこと）を先に確かめる。
        Files.writeString(storeDir.resolve("money-authz"), valid + "\n");
        assertDoesNotThrow(() -> verifyStoreCounts(storeDir, List.of(expectation(MONEY, "money-authz", 1))));
        for (String line : invalid) {
            Files.writeString(storeDir.resolve("money-authz"), line + "\n");
            assertThrows(AssertionError.class,
                () -> verifyStoreCounts(storeDir, List.of(expectation(MONEY, "money-authz", 1))), line);
        }
    }

    private static String moneyOrphan(String signature) {
        return signature + " [MONEY-ORPHAN] is a money service method without authorization and without production callers";
    }

    private static String moneyEntry(String endpoint, String target) {
        return endpoint + " [MONEY-ENTRY] directly calls unauthorized money service method " + target
            + " without local authorization";
    }

    private static List<ArchUnitFreezeStoreIntegrityTest.FrozenStoreExpectation> without(String rule) {
        return EIGHT.stream().filter(e -> !e.ruleDescription().equals(rule)).toList();
    }

    private static List<String> fixtureLines(String rule, int count) {
        List<String> result = new ArrayList<>();
        for (int i = 1; i <= count; i++) {
            String source = "com.mannschaft.app.alpha.Service" + i;
            String repo = "com.mannschaft.app.beta.repository.ExampleRepository";
            String entity = "com.mannschaft.app.beta.entity.ExampleEntity";
            String dependency = " | dependency: Field <" + source + ".日本語> has type <";
            String line;
            if (rule.contains("(Wave4)")) {
                line = source + ".read() is a public Controller Mapping endpoint without an authorization signal "
                    + "(@PreAuthorize / AccessControlService / ContentVisibilityChecker / *AccessGuard / *AccessService call) at (Service.java:1)";
            } else if (rule.endsWith("(D-1)")) {
                line = source + " (domain 'alpha') depends on other-domain entity " + entity
                    + " (domain 'beta')" + dependency + entity + "> in (Service.java:1) [occurrence=1]";
            } else if (rule.endsWith("(D-3)")) {
                line = source + " (domain 'alpha', @Transactional) depends on other-domain repository " + repo
                    + " (domain 'beta')" + dependency + repo + "> in (Service.java:1) [occurrence=1]";
            } else if (rule.endsWith("(D-5)")) {
                line = source + " (domain 'alpha') depends on other-domain repository " + repo
                    + " (domain 'beta')" + dependency + repo + "> in (Service.java:1) [occurrence=1]";
            } else if (rule.endsWith("(D-3T)")) {
                line = "@Transactional entry " + source + ".read() (domain 'alpha') reaches other-domain repository "
                    + repo + " (domain 'beta') [D-3T]";
            } else if (rule.endsWith("(D-2b)")) {
                line = "Class <" + source + "> is not assignable to com.mannschaft.app.common.entity.UuidV7Entity in (Service.java:0)";
            } else if (rule.equals(SERVICE_API)) {
                line = source + ".read() exposes @Entity class " + entity + " in its signature at (Service.java:1)";
            } else if (rule.equals(MONEY)) {
                // 奇数番は β1（MONEY-ENTRY）、偶数番は γ（MONEY-ORPHAN）。1 件だけでも両形式が交互に現れるよう番号で振り分ける。
                line = i % 2 == 1 ? moneyEntry(source.replace("Service", "Controller") + ".read(java.lang.Long)",
                        source + ".charge(java.lang.Long)")
                    : moneyOrphan(source + ".refund(java.util.UUID, long)");
            } else {
                throw new AssertionError("未知の検体ルール: " + rule);
            }
            result.add(line);
        }
        return result.stream().sorted().toList();
    }

    private void writeFixture(List<ArchUnitFreezeStoreIntegrityTest.FrozenStoreExpectation> expectations)
            throws IOException {
        writeRules(expectations);
        for (var expectation : expectations) {
            Files.write(storeDir.resolve(expectation.storeFileName()),
                !EIGHT.stream().anyMatch(e -> e.ruleDescription().equals(expectation.ruleDescription()))
                    ? java.util.Collections.nCopies(expectation.expectedLineCount(), "日本語の違反")
                    : fixtureLines(expectation.ruleDescription(), expectation.expectedLineCount()), StandardCharsets.UTF_8);
        }
    }

    private void writeRules(List<ArchUnitFreezeStoreIntegrityTest.FrozenStoreExpectation> expectations)
            throws IOException {
        Properties rules = new Properties();
        for (var expectation : expectations) {
            rules.setProperty(expectation.ruleDescription(), expectation.storeFileName());
        }
        try (OutputStream out = Files.newOutputStream(storeDir.resolve("stored.rules"))) {
            rules.store(out, "所有一時ストア");
        }
    }

    private static ArchUnitFreezeStoreIntegrityTest.FrozenStoreExpectation expectation(
            String description, String file, int count) {
        return new ArchUnitFreezeStoreIntegrityTest.FrozenStoreExpectation(description, file, count);
    }
}
