package com.mannschaft.app.moduleevent.report;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Set;

/** 一覧gateの試練用入口。構造検証と固定SHA比較は次のgreen工程で実装する。 */
final class ModuleRegistrationList {
    private ModuleRegistrationList() {
    }

    static Set<String> read(Path list, Set<String> knownModules) throws IOException {
        return Set.of();
    }

    static void requireAppendOnly(Path repository, Path relativeList, String eventName,
            Path eventPayload, String headSha, Set<String> knownModules) throws IOException {
        // 試練段階では比較しない。未検出をassertion failureとして観測する。
    }
}
