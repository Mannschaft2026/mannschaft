#!/usr/bin/env python3
"""範囲外の言及の洗い出しの番人（scope_out_mentions.py）の単体テストと、凍結台帳の整合検査
（戦役 CMP-261201-2347、陣 A4-7 T9・試験 S16・受け入れ条件 AC-14）。

実行（リポジトリルートで。unittest でも pytest でも走る）:
    python3 -m unittest discover -s docs/features/early_release/scripts -p 'test_scope_out_mentions.py' -v
    python3 -m pytest -q docs/features/early_release/scripts/test_scope_out_mentions.py

PR 軽量検査（.github/workflows/pr-light-checks.yml）で走る。範囲内ページから届く文言に範囲外の語を足すと赤（凍結台帳に無い）、
直したのに台帳から行を消さないと赤（陳腐化）。BE カタログの印の漏れ・範囲内が参照する範囲外の権限名（S5d の凍結表）も同じ台帳で数える。
"""
import json
import os
import sys
import tempfile
import textwrap
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import scope_out_mentions as som  # noqa: E402

SCOPE_IN_ROUTES = """# fixture
/my                 # rule: x
/teams/*            # rule: x
/teams/*/guide      # rule: x
"""

SCOPE_OUT_ROUTES = """# fixture
/teams/*/shifts     # rule: x
/teams/*/settings/billing    # rule: x
/organizations/*/settings/billing    # rule: x
"""

SCOPE_IN_TXT = """# fixture
team
role
dashboard
notification
template
"""

MODULE_SCOPE = textwrap.dedent("""\
    package com.mannschaft.app.template;
    public final class ModuleExtendedScope {
        public static final Map<String, String> IN_SCOPE = Map.ofEntries(
                Map.entry("schedule", "schedule"),
                Map.entry("todo", "todo"));
        public static final Map<String, String> OUT_OF_SCOPE = Map.ofEntries(
                Map.entry("shift", "shift"),
                Map.entry("reservation", "reservation"));
        public static final Map<String, String> OUT_OF_SCOPE_IN_SCOPE_PACKAGE = Map.of("x", "y");
    }
    """)

PERMISSION_SCOPE = textwrap.dedent("""\
    package com.mannschaft.app.role;
    public final class PermissionExtendedScope {
        public static final Set<String> IN_SCOPE = Set.of(
                "MANAGE_SCHEDULES", "MANAGE_POSTS");
        public static final Set<String> OUT_OF_SCOPE = Set.of(
                // コメント
                "MANAGE_SHIFTS", "MANAGE_FILES", "jobs.manage");
        public static final String MEMBER_DEFAULT_OUT_OF_SCOPE = "MANAGE_FILES";
    }
    """)

NOTIFICATION_TYPE = textwrap.dedent("""\
    package com.mannschaft.app.notification;
    public enum NotificationType {
        SCHEDULE_CREATED(NotificationPriority.NORMAL, "SCHEDULE"),
        RESERVATION_REMINDER(NotificationPriority.HIGH, "RESERVATION"),
        SYSTEM_NOTICE(NotificationPriority.NORMAL, "SYSTEM");

        private static final Set<NotificationType> EXTENDED_SCOPE = EnumSet.of(
                RESERVATION_REMINDER);
    }
    """)

WIDGET_KEY = textwrap.dedent("""\
    package com.mannschaft.app.dashboard;
    public enum WidgetKey {
        NOTICES(ScopeType.PERSONAL, true, 0),
        TEAM_BILLING(ScopeType.TEAM, true, 1);

        private static final Map<WidgetKey, String> EXTENDED_SCOPE_PACKAGE = Map.ofEntries(
                Map.entry(TEAM_BILLING, "billing"));
        private static final Map<WidgetKey, String> IN_SCOPE_PACKAGE = Map.ofEntries(
                Map.entry(NOTICES, "notification"));
    }
    """)

FEATURE_DISPLAY = textwrap.dedent("""\
    package com.mannschaft.app.template;
    public final class FeatureDisplayCatalog {
        private static final List<String> COMMON = List.of("guide", "billing");
        private static final List<String> TEAM = Stream.concat(COMMON.stream(), Stream.of("shifts")).toList();
        private static final List<String> ORGANIZATION = Stream.concat(COMMON.stream(), Stream.of()).toList();
        private static final Set<String> EXTENDED_TEAM = Set.of("billing", "shifts");
        private static final Set<String> EXTENDED_ORGANIZATION = Set.of("billing");
        private static final Map<String, String> ROUTELESS_ORGANIZATION = Map.of(
                "guide", "組織にはガイドの専用画面が無い");
    }
    """)

MIGRATION_MODULES = textwrap.dedent("""\
    INSERT INTO module_definitions (name, slug, description, module_type) VALUES
    ('スケジュール', 'schedule', '予定', 'DEFAULT'),
    ('TODO', 'todo', 'タスク', 'DEFAULT'),
    ('シフト', 'shift', 'シフト管理', 'OPTIONAL'),
    ('予約', 'reservation', '予約', 'OPTIONAL');
    """)

MIGRATION_PERMISSIONS = textwrap.dedent("""\
    INSERT INTO permissions (name, display_name, scope) VALUES
    ('MANAGE_SCHEDULES', 'スケジュール管理', 'TEAM'),
    ('MANAGE_POSTS', '投稿管理', 'TEAM'),
    ('MANAGE_SHIFTS', 'シフト管理', 'TEAM'),
    ('MANAGE_FILES', 'ファイル管理', 'TEAM'),
    ('jobs.manage', '求人管理', 'TEAM');
    """)

JA = {
    "common.json": {
        "guide": {
            "title": "使い方",
            "intro": "試合と予定を管理します",
            "intro_closed": "予定を管理します",
            "steps": {"step1": "予定を登録", "step2": "共有ファイルを添付"},
        },
        "perm": {"MANAGE_SCHEDULES": "予定の管理", "MANAGE_POSTS": "投稿の管理", "MANAGE_FILES": "ファイル管理"},
        "mod": {"schedule": "予定", "todo": "TODO", "shift": "シフト表", "reservation": "店舗の予約"},
        "plain": {"ok": "保存しました", "schedulePost": "予約投稿を設定しました", "solved": "解決済"},
        "empty": "有料です",
        "unused": {"x": "有料プランのご案内"},
    },
}

BASE_FILES = {
    "docs/features/early_release/scope-in-routes.txt": SCOPE_IN_ROUTES,
    "docs/features/early_release/scope-out-routes.txt": SCOPE_OUT_ROUTES,
    "docs/features/early_release/scope-in.txt": SCOPE_IN_TXT,
    "backend/src/main/java/com/mannschaft/app/template/ModuleExtendedScope.java": MODULE_SCOPE,
    "backend/src/main/java/com/mannschaft/app/role/PermissionExtendedScope.java": PERMISSION_SCOPE,
    "backend/src/main/java/com/mannschaft/app/notification/NotificationType.java": NOTIFICATION_TYPE,
    "backend/src/main/java/com/mannschaft/app/dashboard/WidgetKey.java": WIDGET_KEY,
    "backend/src/main/java/com/mannschaft/app/template/FeatureDisplayCatalog.java": FEATURE_DISPLAY,
    "backend/src/main/resources/db/migration/V1.001__modules.sql": MIGRATION_MODULES,
    "backend/src/main/resources/db/migration/V1.002__permissions.sql": MIGRATION_PERMISSIONS,
    # 範囲内のパッケージ（team）が範囲外の権限名を参照する（S5d の凍結表に当たる）。コメントの中は数えない
    "backend/src/main/java/com/mannschaft/app/team/TeamShiftSettingsController.java":
        'class A {\n  // "MANAGE_FILES" はコメント\n  String p = "MANAGE_SHIFTS";\n}\n',
    # 範囲外のパッケージ（shift）は走査しない
    "backend/src/main/java/com/mannschaft/app/shift/ShiftService.java": 'class B { String p = "MANAGE_SHIFTS"; }\n',
    "frontend/app/app.vue": "<template><NuxtLayout><NuxtPage /></NuxtLayout></template>\n",
    "frontend/app/layouts/default.vue": "<template><div><slot /></div></template>\n",
    "frontend/app/pages/my/index.vue": textwrap.dedent("""\
        <script setup lang="ts">
        const { t } = useI18n()
        const saved = t('plain.ok')
        </script>
        <template>
          <div :title="t('guide.title')">{{ t('plain.ok') }}<MyCard /></div>
        </template>
        """),
    "frontend/app/components/my/MyCard.vue": "<template><span>{{ $t('guide.title') }}</span></template>\n",
    # 範囲外ページ（起点にならない）
    "frontend/app/pages/teams/[slug]/shifts.vue": "<template><span>{{ $t('unused.x') }}</span></template>\n",
}

LEDGER_HEADER = "# fixture\n" + som.COLUMNS + "\n"


def build(root, files):
    for rel, text in files.items():
        p = os.path.join(root, rel)
        os.makedirs(os.path.dirname(p), exist_ok=True)
        with open(p, "w", encoding="utf-8") as f:
            f.write(text)


def build_ja(root, ja):
    files = {f"frontend/app/locales/ja/{name}": json.dumps(body, ensure_ascii=False) for name, body in ja.items()}
    build(root, files)


class FixtureTest(unittest.TestCase):
    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.root = self._tmp.name
        build(self.root, BASE_FILES)
        build_ja(self.root, JA)
        self.ledger = os.path.join(self.root, "ledger.tsv")
        with open(self.ledger, "w", encoding="utf-8") as f:
            f.write(LEDGER_HEADER)
        self.rules = {}

    def tearDown(self):
        self._tmp.cleanup()

    def scan(self):
        return som.scan(self.root, rules=self.rules)

    def page(self, text):
        build(self.root, {"frontend/app/components/my/MyCard.vue": textwrap.dedent(text)})

    def mentions(self):
        return {t: r["content"] for (k, t), r in self.scan().items() if k == som.KIND_TEXT}

    def check(self):
        return som.check(self.scan(), som.read_ledger(self.ledger))

    def write(self):
        som.write_ledger(self.ledger, self.scan(), som.read_ledger(self.ledger))

    # --- 基本形 -------------------------------------------------------------------------------

    def test_範囲外の語の無い文言と範囲外ページの文言は数えず_既定のFixtureは権限名参照と印の漏れだけ(self):
        found = self.scan()
        self.assertEqual(self.mentions(), {})
        # 範囲外ページ（/teams/*/shifts）の unused.x は起点にならない
        self.assertNotIn((som.KIND_TEXT, "unused.x"), found)
        # S5d の凍結表: 範囲内の team パッケージの参照だけ（コメント・範囲外パッケージは数えない）
        refs = sorted(t for (k, t) in found if k == som.KIND_PERMISSION_REF)
        self.assertEqual(refs, ["team/TeamShiftSettingsController.java: MANAGE_SHIFTS"])

    def test_新しい言及を足すと赤_台帳に載せれば緑(self):
        self.write()
        self.assertEqual(self.check(), ([], []))
        self.page("<template><span>{{ $t('guide.title') }} {{ $t('guide.intro') }}</span></template>\n")
        self.assertEqual(self.mentions(), {"guide.intro": "試合"})
        new, stale = self.check()
        self.assertEqual([(k, t) for k, t, *_ in new], [(som.KIND_TEXT, "guide.intro")])
        self.assertEqual(stale, [])
        self.write()
        self.assertEqual(self.check(), ([], []))

    def test_台帳に載った言及を別のファイルからも参照すると件数差で赤(self):
        self.page("<template><span>{{ $t('guide.intro') }}</span></template>\n")
        self.write()
        self.assertEqual(self.check(), ([], []))
        build(self.root, {"frontend/app/components/my/Other.vue":
                          "<template><span>{{ $t('guide.intro') }}</span></template>\n"})
        self.page("<template><span>{{ $t('guide.intro') }}<Other /></span></template>\n")
        new, stale = self.check()
        self.assertEqual([(t, have) for _k, t, have, _w in new], [("guide.intro", "試合 / 2")])

    def test_台帳だけに残った行で赤(self):
        with open(self.ledger, "a", encoding="utf-8") as f:
            f.write(f"{som.KIND_TEXT}\tguide.intro\t試合\t1\t直した\n")
        self.write_known_rows()
        new, stale = self.check()
        self.assertEqual(new, [])
        self.assertEqual([(k, t) for k, t, *_ in stale], [(som.KIND_TEXT, "guide.intro")])

    def write_known_rows(self):
        # 文言以外の既知の行（権限名参照・印の漏れ）だけを台帳に足す（陳腐化の検査を文言の行に絞るため）
        ledger = som.read_ledger(self.ledger)
        found = {k: v for k, v in self.scan().items() if k[0] != som.KIND_TEXT}
        rows = dict(ledger)
        for key, row in found.items():
            rows[key] = (row["content"], row["count"], "既知")
        with open(self.ledger, "w", encoding="utf-8") as f:
            f.write(LEDGER_HEADER)
            for (k, t), (c, n, r) in sorted(rows.items()):
                f.write(f"{k}\t{t}\t{c}\t{n}\t{r}\n")

    def test_理由が空の行は赤(self):
        self.write()
        text = open(self.ledger, encoding="utf-8").read().rstrip("\n").split("\n")
        body = [line for line in text if line.startswith(som.KIND_PERMISSION_REF)]
        self.assertTrue(body)
        cols = body[0].split("\t")
        cols[4] = ""
        with open(self.ledger, "w", encoding="utf-8") as f:
            f.write("\n".join([line if line != body[0] else "\t".join(cols) for line in text]) + "\n")
        with self.assertRaises(SystemExit):
            som.read_ledger(self.ledger)

    def test_範囲内の複合語は範囲外の語として数えず_1語の文字列はキーとみなさない(self):
        self.page("<template><span>{{ $t('plain.schedulePost') }}{{ $t('plain.solved') }}{{ x === 'empty' }}</span></template>\n")
        self.assertEqual(self.mentions(), {})

    def test_スクリプトの対応表とテンプレートの束縛属性のキーも拾う(self):
        self.page("""\
            <script setup lang="ts">
            const items = [{ labelKey: 'guide.steps.step2' }]
            </script>
            <template><Comp :label="t('mod.reservation')" /><i18n-t keypath="unused.x" /></template>
            """)
        self.assertEqual(self.mentions(), {"guide.steps.step2": "共有ファイル", "mod.reservation": "予約・店舗",
                                           "unused.x": "有料・プラン"})

    # --- 動的キーの展開 -----------------------------------------------------------------------

    def test_動的キーは既定で実在するキーの1段に展開する(self):
        self.page("""\
            <script setup lang="ts">
            const { t } = useI18n()
            const label = (k: string) => t(`guide.steps.${k}`)
            </script>
            <template><span>{{ label(x) }}</span></template>
            """)
        self.assertEqual(self.mentions(), {"guide.steps.step2": "共有ファイル"})

    def test_同じファイルの関数の引数は呼び出しのリテラルに展開する(self):
        self.page("""\
            <script setup lang="ts">
            const { t, tm } = useI18n()
            function guideKey(key: string): string {
              return `guide.${key}`
            }
            </script>
            <template><span>{{ t(guideKey('title')) }}{{ t(guideKey(`intro_closed`)) }}</span></template>
            """)
        # guide.intro（「試合」を含む）は呼び出しのリテラルに無いので展開しない
        self.assertEqual(self.mentions(), {})

    def test_展開規則の表で変数を値の一覧やBEカタログの範囲内に絞る(self):
        self.page("""\
            <script setup lang="ts">
            const { t } = useI18n()
            const a = (p: Perm) => t(`perm.${p.name}`)
            const b = (m: Mod) => t(`mod.${m.slug}`)
            const c = () => t(`guide.${part}`)
            </script>
            """)
        # 規則が無ければ 1 段の全キーに展開する（範囲外の MANAGE_FILES・shift・reservation、guide.intro も届く）
        self.assertEqual(self.mentions(), {"perm.MANAGE_FILES": "ファイル管理", "mod.shift": "シフト",
                                           "mod.reservation": "予約・店舗", "guide.intro": "試合"})
        self.rules = {
            ("components/my/MyCard.vue", "p.name"): som.Catalog("permission"),
            ("components/my/MyCard.vue", "m.slug"): som.Catalog("module"),
            ("components/my/MyCard.vue", "part"): som.Values("title", "intro_closed"),
        }
        self.assertEqual(self.mentions(), {})

    def test_展開規則の変換_権限コードのドットをアンダースコアへ(self):
        build_ja(self.root, {"common.json": dict(JA["common.json"], names={"jobs_manage": "求人の管理"})})
        self.page("""\
            <script setup lang="ts">
            const label = (code: string) => t(`names.${permissionKey(code)}`)
            </script>
            """)
        self.assertEqual(self.mentions(), {"names.jobs_manage": "求人"})
        self.rules = {("components/my/MyCard.vue", "permissionKey(code)"): som.Catalog("permission",
                                                                                         dots_to_underscores=True)}
        self.assertEqual(self.mentions(), {})

    def test_tm_の部分木と_変数の部分木を辿る関数(self):
        self.page("""\
            <script setup lang="ts">
            const { t, tm } = useI18n()
            function resolveSteps(key: string): string[] {
              const raw = tm(key) as Record<string, string>
              return Object.keys(raw).map((k) => t(`${key}.${k}`))
            }
            const steps = computed(() => resolveSteps('guide.steps'))
            </script>
            """)
        self.assertEqual(self.mentions(), {"guide.steps.step2": "共有ファイル"})

    def test_使われない展開規則は赤(self):
        self.rules = {("components/my/MyCard.vue", "gone"): som.Values("x")}
        found = self.scan()
        self.assertIn((som.KIND_STALE_RULE, "components/my/MyCard.vue ${gone}"), found)
        with self.assertRaises(SystemExit):
            som.render_ledger(found, {})

    # --- 展開できないキー ---------------------------------------------------------------------

    def test_展開できない動的キーは台帳の行になる(self):
        self.page("""\
            <script setup lang="ts">
            const { t } = useI18n()
            const a = t(`${prefix.value}.title`)
            const b = t(someKey)
            const c = `${base}.csv`
            </script>
            """)
        found = self.scan()
        rows = {t: r for (k, t), r in found.items() if k == som.KIND_DYNAMIC}
        # 先頭が解けないテンプレートを翻訳関数に渡したものだけ（変数そのもの・翻訳関数に渡さない文字列は数えない）
        self.assertEqual(list(rows), ["components/my/MyCard.vue ${prefix.value}.title"])
        self.assertEqual(rows["components/my/MyCard.vue ${prefix.value}.title"]["count"], 1)
        new, _ = self.check()
        self.assertIn((som.KIND_DYNAMIC, "components/my/MyCard.vue ${prefix.value}.title"), [(k, t) for k, t, *_ in new])
        self.write()
        self.assertEqual(self.check(), ([], []))
        # 展開規則で先頭を解けば、展開できない行ではなくなる（台帳の行は陳腐化して赤）
        self.rules = {("components/my/MyCard.vue", "prefix.value"): som.Values("guide")}
        new, stale = self.check()
        self.assertIn((som.KIND_DYNAMIC, "components/my/MyCard.vue ${prefix.value}.title"),
                      [(k, t) for k, t, *_ in stale])

    # --- BE カタログの印の漏れ ----------------------------------------------------------------

    def test_BEカタログの印の漏れ_既定のFixture(self):
        found = self.scan()
        marks = sorted(t for (k, t) in found if k == som.KIND_MARK)
        # 印の付いていない種別は無い。COMMON の billing はチーム・組織とも範囲外の印あり。
        self.assertEqual(marks, [])

    def test_BEカタログの印の漏れ_印なし_範囲内の印で範囲外の語_ルートの分類と食い違い(self):
        build(self.root, {
            "backend/src/main/resources/db/migration/V1.003__more.sql":
                "INSERT INTO module_definitions (name, slug) VALUES ('駐車場', 'parking');\n"
                "INSERT INTO permissions (name, display_name) VALUES ('MANAGE_PARKING', '駐車場');\n",
            "backend/src/main/java/com/mannschaft/app/notification/NotificationType.java":
                NOTIFICATION_TYPE.replace("SYSTEM_NOTICE(", "SHIFT_PUBLISHED(NotificationPriority.NORMAL, \"SHIFT\"),\n"
                                                             "    SYSTEM_NOTICE("),
            "backend/src/main/java/com/mannschaft/app/template/FeatureDisplayCatalog.java":
                FEATURE_DISPLAY.replace('Set.of("billing", "shifts")', 'Set.of("billing")'),
        })
        marks = sorted(t for (k, t) in self.scan() if k == som.KIND_MARK)
        self.assertEqual(marks, [
            "FeatureDisplayCatalog TEAM:shifts",
            "ModuleExtendedScope parking",
            "NotificationType SHIFT_PUBLISHED",
            "PermissionExtendedScope MANAGE_PARKING",
        ])

    def test_BEカタログを読めなければ止まる(self):
        os.remove(os.path.join(self.root, "backend/src/main/java/com/mannschaft/app/dashboard/WidgetKey.java"))
        with self.assertRaises(SystemExit):
            self.scan()


class RepositoryLedgerTest(unittest.TestCase):
    def test_凍結台帳が現在の言及と完全一致する(self):
        found = som.scan(som.ROOT)
        new, stale = som.check(found, som.read_ledger(som.LEDGER))
        msg = ("scope-out-mentions.tsv が現在の言及と一致しない。範囲外の語は閉鎖中に出さないこと（_closed 版・出し分け）。"
               "直した行は台帳から消すこと（再生成: " + som.REGEN + "）\n")
        self.assertEqual((new, stale), ([], []), msg + "\n".join(som.describe(new, stale)))

    def test_展開規則の表は全て使われている(self):
        found = som.scan(som.ROOT)
        self.assertEqual(sorted(t for (k, t) in found if k == som.KIND_STALE_RULE), [])

    def test_陣立て書が挙げた動的キーは展開規則の表にある(self):
        placeholders = {(f, p) for f, p in som.EXPANSION_RULES}
        for key in [("components/ScopeGuideContent.vue", "scopeKey"),
                    ("components/ScopeGuideContent.vue", "scopeKey.value"),
                    ("components/MemberPermissionSetupDialog.vue", "permission.name"),
                    ("pages/admin/member-permissions.vue", "name")]:
            self.assertIn(key, placeholders)


if __name__ == "__main__":
    unittest.main()
