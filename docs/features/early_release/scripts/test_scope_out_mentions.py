#!/usr/bin/env python3
"""範囲外の言及の洗い出しの番人（scope_out_mentions.py）の単体テストと、凍結台帳の整合検査
（戦役 CMP-261201-2347、陣 A4-7 T9・試験 S16・受け入れ条件 AC-14）。

実行（リポジトリルートで。unittest でも pytest でも走る）:
    python3 -m unittest discover -s docs/features/early_release/scripts -p 'test_scope_out_mentions.py' -v
    python3 -m pytest -q docs/features/early_release/scripts/test_scope_out_mentions.py

PR 軽量検査（.github/workflows/pr-light-checks.yml）で走る。範囲内ページから届く文言に範囲外の語を足すと赤（凍結台帳に無い）、
直したのに台帳から行を消さないと赤（陳腐化）。BE カタログの印の漏れ・範囲内が参照する範囲外の権限名（S5d の凍結表）も同じ台帳で数える。
"""
import collections
import json
import os
import re
import subprocess
import sys
import tempfile
import textwrap
import unittest
from unittest import mock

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
    "backend/src/main/resources/application.yml":
        "spring:\n  flyway:\n    enabled: true\n    locations: classpath:db/migration,classpath:db/migration-baseline\n",
    "backend/src/main/resources/db/migration-baseline/README.txt": "B ファイルの置き場\n",
    # Flyway の命名に合わない（適用されない）ファイルは読まない
    "backend/src/main/resources/db/migration/rollback/V1.001_rollback.sql":
        "INSERT INTO permissions (name) VALUES ('NOT_APPLIED');\n",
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


class FixtureBase(unittest.TestCase):
    """Fixture のリポジトリを組む土台（試験は持たない。継承した側で同じ試験を二度走らせないため）。"""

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


class FixtureTest(FixtureBase):
    # --- 基本形 -------------------------------------------------------------------------------

    def test_範囲外の語の無い文言と範囲外ページの文言は数えず_既定のFixtureは権限名参照と印の漏れだけ(self):
        found = self.scan()
        self.assertEqual(self.mentions(), {})
        # 範囲外ページ（/teams/*/shifts）の unused.x は起点にならない
        self.assertNotIn((som.KIND_TEXT, "unused.x"), found)
        # S5d の凍結表: 範囲内の team パッケージの参照だけ（コメント・範囲外パッケージは数えない）
        refs = sorted(t for (k, t) in found if k == som.KIND_PERMISSION_REF)
        self.assertEqual(refs, ["team/TeamShiftSettingsController.java: MANAGE_SHIFTS"])

    def test_権限名参照_字句の段で文字列とコメントを切り分ける(self):
        # S5d の素朴な走査はコメントを先に消すので、文字列の中の `//`・`/*` の後ろを落とす。番人は同じ字句処理で切り分ける
        build(self.root, {
            "backend/src/main/java/com/mannschaft/app/team/TeamLexer.java":
                'class C {\n  String u = "https://x"; String a = "MANAGE_SHIFTS";\n'
                '  String c = "/*"; String d = "MANAGE_FILES"; // "*/"\n'
                '  String b = "jobs\\u002emanage";\n}\n',
            "backend/src/main/java/com/mannschaft/app/team/TeamBlock.java":
                'class D {\n  String e = """\n      MANAGE_FILES""";\n}\n',
        })
        refs = sorted(t for (k, t) in self.scan() if k == som.KIND_PERMISSION_REF)
        self.assertEqual(refs, ["team/TeamBlock.java: MANAGE_FILES", "team/TeamLexer.java: MANAGE_FILES",
                                "team/TeamLexer.java: MANAGE_SHIFTS", "team/TeamLexer.java: jobs.manage",
                                "team/TeamShiftSettingsController.java: MANAGE_SHIFTS"])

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

    def test_ファイル単独の言及も拾う_列挙の中の機能名(self):
        # 陣 A4-7 T13: 「（スケジュール・ファイル・投稿の管理など）」の「ファイル」はファイル共有を指すが、語彙が複合語だけで
        # 取りこぼし、閉鎖中の権限グループ作成ダイアログに出た（実機 E2E A47R-09a）。単独の「ファイル」も範囲外の語として数える。
        build_ja(self.root, {**JA, "extra.json": {"notice": {"member": "既定の権限（スケジュール・ファイル・投稿の管理など）"}}})
        self.page("<template><span>{{ $t('notice.member') }}</span></template>\n")
        self.assertEqual(self.mentions(), {"notice.member": "ファイル"})

    def test_札立ても募集の言及として拾う(self):
        # 陣 A4-7 T15: 「札立て」は募集（recruitment）の呼び名。語彙が「募集」だけで、チーム基本情報の所在地の注記
        # （「地域検索や札立ての初期値に使われます」）を取りこぼした（アリシゼーション）。
        build_ja(self.root, {**JA, "extra.json": {"region": {"help": "地域検索や札立ての初期値に使われます。"}}})
        self.page("<template><span>{{ $t('region.help') }}</span></template>\n")
        self.assertEqual(self.mentions(), {"region.help": "札立て"})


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

    def test_動的キーは既定で実在するキーの下の全てに展開する(self):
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
            const c = (part: string) => t(`guide.${part}`)
            </script>
            """)
        # 規則が無ければ下の全キーに展開する（範囲外の MANAGE_FILES・shift・reservation、guide の下の全キーも届く）
        self.assertEqual(self.mentions(), {"perm.MANAGE_FILES": "ファイル管理", "mod.shift": "シフト",
                                           "mod.reservation": "予約・店舗", "guide.intro": "試合",
                                           "guide.steps.step2": "共有ファイル"})
        self.rules = {
            ("components/my/MyCard.vue", "p.name"): som.Catalog("permission", decl=som.Decl("p", "param", "a")),
            ("components/my/MyCard.vue", "m.slug"): som.Catalog("module", decl=som.Decl("m", "param", "b")),
            ("components/my/MyCard.vue", "part"): som.Values("title", "intro_closed", decl=som.Decl("part", "param", "c")),
        }
        self.assertEqual(self.mentions(), {})

    def test_展開規則は想定した記号への参照のときだけ当てる(self):
        # Codex 検分 11 回目 P2-2: 同じファイル・同じ式の文字列でも、別の記号なら規則を当てずに普通に解く
        self.page("""\
            <script setup lang="ts">
            const { t } = useI18n()
            const a = (p: Perm) => t(`perm.${p.name}`)
            const z = (p: Other) => t(`perm.${p.name}`)
            </script>
            """)
        self.rules = {("components/my/MyCard.vue", "p.name"):
                      som.Catalog("permission", decl=som.Decl("p", "param", "a"))}
        self.assertEqual(self.mentions(), {"perm.MANAGE_FILES": "ファイル管理"})
        found = self.scan()
        self.assertEqual([t for (k, t) in found if k == som.KIND_STALE_RULE], [])

    def test_展開規則の宣言が見つからなければ止める(self):
        self.page("""\
            <script setup lang="ts">
            const { t } = useI18n()
            const a = (q: Perm) => t(`perm.${p.name}`)
            </script>
            """)
        for decl in [som.Decl("p", "param", "a"), som.Decl("p", "const"), som.Decl("q", "param", "b")]:
            with self.subTest(decl=(decl.name, decl.kind, decl.scope)):
                self.rules = {("components/my/MyCard.vue", "p.name"): som.Catalog("permission", decl=decl)}
                found = self.scan()
                self.assertIn((som.KIND_STALE_RULE, "components/my/MyCard.vue ${p.name}"), found)
                with self.assertRaises(SystemExit):
                    som.render_ledger(found, {})

    def test_展開規則の宣言が1つに決まらなければ止める(self):
        self.page("""\
            <script setup lang="ts">
            const { t } = useI18n()
            function a(p: Perm) { return t(`perm.${p.name}`) }
            const o = { a: (p: Perm) => t(`perm.${p.name}`) }
            </script>
            """)
        self.rules = {("components/my/MyCard.vue", "p.name"):
                      som.Catalog("permission", decl=som.Decl("p", "param", "a"))}
        found = self.scan()
        self.assertIn((som.KIND_STALE_RULE, "components/my/MyCard.vue ${p.name}"), found)

    def test_展開規則の変換_権限コードのドットをアンダースコアへ(self):
        build_ja(self.root, {"common.json": dict(JA["common.json"], names={"jobs_manage": "求人の管理"})})
        self.page("""\
            <script setup lang="ts">
            function permissionKey(code: string) { return code }
            const label = (code: string) => t(`names.${permissionKey(code)}`)
            </script>
            """)
        self.assertEqual(self.mentions(), {"names.jobs_manage": "求人"})
        self.rules = {("components/my/MyCard.vue", "permissionKey(code)"): som.Catalog(
            "permission", dots_to_underscores=True, decl=som.Decl("permissionKey", "function"))}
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
        self.page('<script setup lang="ts">\nconst gone = 1\n</script>\n')
        self.rules = {("components/my/MyCard.vue", "gone"): som.Values("x", decl=som.Decl("gone", "const"))}
        found = self.scan()
        self.assertIn((som.KIND_STALE_RULE, "components/my/MyCard.vue ${gone}"), found)
        with self.assertRaises(SystemExit):
            som.render_ledger(found, {})

    # --- 展開できないキー ---------------------------------------------------------------------

    def test_展開できない動的キーは台帳の行になる(self):
        self.page("""\
            <script setup lang="ts">
            const { t } = useI18n()
            const prefix = computed(() => props.p)
            const a = t(`${prefix.value}.title`)
            const b = t(someKey)
            const c = `${base}.csv`
            </script>
            """)
        found = self.scan()
        rows = {t: r for (k, t), r in found.items() if k == som.KIND_DYNAMIC}
        # 翻訳関数に渡した式のうち先頭が解けないもの（テンプレート・変数そのもの）。翻訳関数に渡さない文字列は数えない
        self.assertEqual(sorted(rows), ["components/my/MyCard.vue ${prefix.value}.title",
                                        "components/my/MyCard.vue ${someKey}"])
        self.assertEqual(rows["components/my/MyCard.vue ${prefix.value}.title"]["count"], 1)
        new, _ = self.check()
        self.assertIn((som.KIND_DYNAMIC, "components/my/MyCard.vue ${prefix.value}.title"), [(k, t) for k, t, *_ in new])
        self.write()
        self.assertEqual(self.check(), ([], []))
        # 展開規則で先頭を解けば、展開できない行ではなくなる（台帳の行は陳腐化して赤）
        self.rules = {("components/my/MyCard.vue", "prefix.value"): som.Values("guide", decl=som.Decl("prefix", "const"))}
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

    def test_SQL_UNION_の連なりの全ての行を読む(self):
        build(self.root, {
            "backend/src/main/resources/db/migration/V1.003__more.sql":
                "INSERT INTO permissions (name, display_name) SELECT 'NEW1', 'a' UNION ALL SELECT 'NEW2', 'b'\n"
                "  UNION SELECT 'NEW3', 'c' FROM DUAL WHERE NOT EXISTS (SELECT 1 FROM permissions WHERE name = 'NEW3');\n",
        })
        marks = sorted(t for (k, t) in self.scan() if k == som.KIND_MARK)
        self.assertEqual(marks, ["PermissionExtendedScope NEW1", "PermissionExtendedScope NEW2",
                                 "PermissionExtendedScope NEW3"])

    def test_SQL_解釈できる形の表(self):
        ok = [
            ("VALUES の複数行と ON DUPLICATE KEY UPDATE（対象の列を書き換えない）",
             "INSERT INTO permissions (name, scope) VALUES ('A', 'x'), ('B', CONCAT('y', 'z')) "
             "ON DUPLICATE KEY UPDATE scope = VALUES(scope);", {"A", "B"}),
            ("INSERT IGNORE とコメント", "-- c\nINSERT IGNORE INTO `permissions` (`name`) /* x */ VALUES ('A');", {"A"}),
            ("SELECT ... WHERE EXISTS", "INSERT INTO permissions (name) SELECT 'A' WHERE EXISTS (SELECT 1 FROM t);", {"A"}),
            ("対象の列を書き換えない UPDATE", "UPDATE permissions SET display_name = 'x' WHERE name = 'A';", set()),
            ("別の表", "INSERT INTO roles (name) SELECT name FROM permissions;", set()),
            # --- Codex 検分 5 回目: 識別は文の種類ではなく対象の表名で拾う ---
            ("INTO の省略（Codex の例）", "INSERT permissions (name) VALUES ('new');", {"new"}),
            ("INSERT IGNORE で INTO の省略", "INSERT IGNORE permissions (name) VALUES ('A');", {"A"}),
            ("スキーマ名の修飾・バッククォート・大文字", "INSERT INTO `app`.`PERMISSIONS` (`name`) VALUES ('A');", {"A"}),
            ("別の表へ写す（読むだけ）", "INSERT INTO permissions_backup SELECT * FROM permissions;", set()),
            ("別の表へ JOIN で写す", "INSERT INTO role_permissions (role_id, permission_id) SELECT r.id, p.id "
                                   "FROM roles r CROSS JOIN permissions p WHERE p.name = 'A';", set()),
            ("値の副問い合わせで読む", "INSERT INTO x (a) VALUES ((SELECT id FROM app.permissions WHERE name = 'A'));", set()),
            ("対象の表の定義", "CREATE TABLE IF NOT EXISTS permissions (id BIGINT, name VARCHAR(64)) ENGINE=InnoDB;", set()),
            ("外部キーで参照する", "CREATE TABLE rp (pid BIGINT, FOREIGN KEY (pid) REFERENCES permissions (id));", set()),
            ("ALTER TABLE で外部キーを足す", "ALTER TABLE rp ADD CONSTRAINT fk FOREIGN KEY (pid) REFERENCES `permissions`(id);", set()),
            ("多表の UPDATE で別の表を書き換える", "UPDATE role_permissions rp JOIN permissions p ON p.id = rp.permission_id "
                                             "SET rp.is_default = 0 WHERE p.name = 'A';", set()),
            ("多表の DELETE で別の表から消す", "DELETE rp FROM role_permissions rp JOIN permissions AS p "
                                          "ON p.id = rp.permission_id WHERE p.name = 'A';", set()),
            ("列の修飾として読む", "DELETE FROM role_permissions WHERE permission_id IN "
                                "(SELECT id FROM permissions WHERE permissions.name = 'A');", set()),
            ("対象の表名を含む別の表名", "INSERT INTO role_permissions (x) VALUES ('perm');", set()),
            # --- Codex 検分 6 回目: 字句の許可リスト ---
            ("対象の表名の無い実行されるコメント", "/*!40101 SET NAMES utf8mb4 */;\nINSERT INTO permissions (name) VALUES ('A');",
             {"A"}),
            ("普通のコメントの中の表名", "-- permissions へ足す\n# permissions\n/* permissions */\n"
                                     "INSERT INTO roles (name) VALUES ('x');", set()),
            ("information_schema で表名を調べる", "SELECT COUNT(*) FROM information_schema.tables "
                                              "WHERE table_schema = DATABASE() AND table_name = 'permissions';", set()),
        ]
        for name, sql, want in ok:
            with self.subTest(name=name):
                self.assertEqual(som.sql_column_values(sql, "permissions", "name", "x.sql"), want)
        bad = [
            ("列の並びが無い", "INSERT INTO permissions VALUES ('A', 'x');"),
            ("SET の形", "INSERT INTO permissions SET name = 'A';"),
            ("別の表から写す SELECT", "INSERT INTO permissions (name) SELECT name FROM old_permissions;"),
            ("対象の列が文字列でない", "INSERT INTO permissions (name) VALUES (CONCAT('A', 'B'));"),
            ("対象の列が文字列でない SELECT", "INSERT INTO permissions (name) SELECT UPPER('a');"),
            ("WHERE が EXISTS でない", "INSERT INTO permissions (name) SELECT 'A' FROM DUAL WHERE 1 = 1;"),
            ("ON DUPLICATE KEY UPDATE で対象の列を書き換える",
             "INSERT INTO permissions (name) VALUES ('A') ON DUPLICATE KEY UPDATE name = 'B';"),
            ("対象の列を書き換える UPDATE", "UPDATE permissions SET name = 'B' WHERE name = 'A';"),
            ("DELETE", "DELETE FROM permissions WHERE name = 'A';"),
            ("REPLACE", "REPLACE INTO permissions (name) VALUES ('A');"),
            ("列の数と値の数が合わない", "INSERT INTO permissions (name, scope) VALUES ('A');"),
            # --- Codex 検分 5 回目 ---
            ("REPLACE で INTO の省略", "REPLACE permissions (name) VALUES ('A');"),
            ("修飾付きの表の UPDATE", "UPDATE `app`.permissions SET name = 'B';"),
            ("別名を付けた対象の表の UPDATE", "UPDATE permissions p SET p.name = 'B';"),
            ("多表の UPDATE で対象の表を書き換える", "UPDATE role_permissions rp JOIN permissions p "
                                               "ON p.id = rp.permission_id SET p.name = 'B';"),
            ("多表の UPDATE で修飾の無い代入", "UPDATE role_permissions rp JOIN permissions p "
                                         "ON p.id = rp.permission_id SET name = 'B';"),
            ("多表の DELETE で対象の表から消す", "DELETE p FROM permissions p WHERE p.name = 'A';"),
            ("修飾付きの表の DELETE", "DELETE FROM app.permissions;"),
            ("LOAD DATA", "LOAD DATA INFILE 'x.csv' INTO TABLE permissions (name);"),
            ("CREATE TABLE ... AS SELECT", "CREATE TABLE permissions AS SELECT 'A' AS name;"),
            ("CREATE TABLE ... SELECT", "CREATE TABLE permissions (name VARCHAR(64)) SELECT 'A' AS name;"),
            ("CREATE TABLE ... LIKE", "CREATE TABLE permissions LIKE old_permissions;"),
            ("TRUNCATE", "TRUNCATE TABLE permissions;"),
            ("RENAME TABLE", "RENAME TABLE old_permissions TO permissions;"),
            ("ALTER TABLE で対象の表を変える", "ALTER TABLE permissions RENAME COLUMN name TO code;"),
            ("トリガー", "CREATE TRIGGER trg BEFORE INSERT ON permissions FOR EACH ROW SET NEW.name = 'B';"),
            ("WITH で始まる文", "WITH s AS (SELECT 1) INSERT INTO permissions (name) VALUES ('A');"),
            ("カンマで並べた FROM", "INSERT INTO x (a) SELECT p.id FROM roles r, permissions p;"),
            # --- Codex 検分 6 回目 ---
            ("実行されるコメントの中の INSERT（Codex の例）", "/*!80000 INSERT INTO permissions (name) VALUES ('A') */;"),
            # --- Codex 検分 7 回目: 対象の表に触れる文に実行されるコメントがあれば、中身にかかわらず止める ---
            ("表名の無い実行されるコメントの中の追加の行（Codex の例）",
             "INSERT INTO permissions(name) VALUES ('A') /*!80000 ,('B') */;"),
            ("対象の表に触れる文のヒント", "INSERT INTO permissions (name) SELECT /*+ NO_ICP() */ 'A';"),
            ("オプティマイザのヒントの中の表名", "INSERT INTO x (a) SELECT /*+ BKA(permissions) */ 1;"),
            ("DELETE ... USING（Codex の例）", "DELETE FROM p USING role_permissions rp JOIN permissions p "
                                            "ON p.id = rp.permission_id WHERE p.name = 'A';"),
            ("DELETE ... USING で別の表から消す", "DELETE FROM rp USING role_permissions rp JOIN permissions p "
                                              "ON p.id = rp.permission_id;"),
            ("DELETE IGNORE", "DELETE IGNORE FROM permissions WHERE name = 'A';"),
            ("DELETE LOW_PRIORITY の多表", "DELETE LOW_PRIORITY rp FROM role_permissions rp JOIN permissions p "
                                         "ON p.id = rp.permission_id;"),
            ("DELETE 別名.* の多表", "DELETE p.* FROM role_permissions rp JOIN permissions p ON p.id = rp.permission_id;"),
            ("値の文字列にエスケープ", "INSERT INTO permissions (name) VALUES ('MANAGE\\_X');"),
            ("値の文字列に引用符の重ね", "INSERT INTO permissions (name) VALUES ('MANAGE''X');"),
            ("値が二重引用符", 'INSERT INTO permissions (name) VALUES ("A");'),
            ("動的 SQL の文字列の中の表名", "SET @s = CONCAT('INSERT INTO ', 'permissions', ' (name) VALUES (1)');"),
            ("Flyway のプレースホルダ", "INSERT INTO ${perm_table} (name) VALUES ('A');"),
        ]
        for name, sql in bad:
            with self.subTest(name=name), self.assertRaises(SystemExit):
                som.sql_column_values(sql, "permissions", "name", "x.sql")

    def test_SQL_対象の表に触れる文の数え合わせ(self):
        # 字句の解析が文を落としても、独立に数えた「対象の表名が出てくる文」の数と食い違えば止まる
        with mock.patch.object(som, "sql_statements", lambda text: []), self.assertRaises(SystemExit):
            som.sql_column_values("INSERT INTO permissions (name) VALUES ('A');", "permissions", "name", "x.sql")

    def test_SQL_Flywayの全ての場所を読む(self):
        build(self.root, {
            "backend/src/main/resources/db/migration-baseline/B2.000__baseline.sql":
                "/*!40101 SET NAMES utf8mb4 */;\n"
                "CREATE TABLE `permissions` (`id` bigint, `name` varchar(64)) ENGINE=InnoDB;\n"
                "CREATE TABLE `other` (`id` bigint) ENGINE=InnoDB /*!50100 WITH PARSER `ngram` */;\n"
                "INSERT INTO `permissions` (`id`, `name`) VALUES (1, 'BASELINE_ONLY');\n",
        })
        marks = sorted(t for (k, t) in self.scan() if k == som.KIND_MARK)
        self.assertEqual(marks, ["PermissionExtendedScope BASELINE_ONLY"])

    def test_SQL_Flywayの場所を読めなければ止まる(self):
        os.remove(os.path.join(self.root, "backend/src/main/resources/application.yml"))
        with self.assertRaises(SystemExit):
            self.scan()

    def test_SQL_数え合わせはコメントも含めて独立に数える(self):
        # 番人の字句処理がコメントを丸ごと落としても、生の本文で数えた表名の出現と食い違えば止まる
        lossy = re.compile(som.SQL_TOKEN_RE.pattern.replace(r"/\*[!+]", r"/\*(?!x)"), re.S)
        with mock.patch.object(som, "SQL_TOKEN_RE", lossy), self.assertRaises(SystemExit):
            som.sql_column_values("/*!80000 INSERT INTO permissions (name) VALUES ('A') */;", "permissions", "name", "x.sql")

    def test_Javaの分類表_解釈できる形の表(self):
        ok = [
            ('static final Set<String> X = Set.of("a", "b");', {"a", "b"}),
            ('static final Map<String, String> X = Map.ofEntries(Map.entry("a", "理由"), Map.entry("b", "c"));', {"a", "b"}),
            ('static final Map<String, String> X = Map.of("a", "理由", "b", "c");', {"a", "b"}),
            ('static final Set<T> X = EnumSet.of(A_B, C);', {"A_B", "C"}),
            ('static final List<String> C = List.of("a");\n'
             'static final List<String> X = Stream.concat(C.stream(), Stream.of("b")).toList();', {"a", "b"}),
            ('// X = Set.of("z");\nstatic final Set<String> X = Set.of("a" /* , "z" */);', {"a"}),
        ]
        for code, want in ok:
            with self.subTest(code=code):
                self.assertEqual(som.java_values(code, "X", "x.java"), want)
        bad = [
            'static final Set<String> X = Set.of("a", PREFIX + "b");',
            'static final Set<String> X = Set.copyOf(OTHER);',
            'static final Set<String> X = Y;',
            'static Set<String> X = Set.of("a");\nstatic { X = Set.of("b"); }',
            'static final Set<String> X = new HashSet<>(Set.of("a"));\nstatic { X.add("b"); }',
            'static final Map<String, String> X = Map.ofEntries(entry("a", "b"));',
            'static final Map<String, String> X = Map.of("a");',
            'static final List<String> X = Stream.concat(Set.of("a").stream(), Stream.of("b")).toList();',
            # --- Codex 検分 6 回目: エスケープは復号せず止める ---
            'static final Set<String> X = Set.of("A\\u005fB");',
            'static final Set<String> X = Set.of("A"\\u002c "B");',
            'static final Set<String> X = Set.of("A\\tB");',
        ]
        for code in bad:
            with self.subTest(code=code), self.assertRaises(SystemExit):
                som.java_values(code, "X", "x.java")

    def test_Javaのenumの定数_解釈できない形は止まる(self):
        self.assertEqual(som.enum_constants('enum E { A, B_C("x", 1), D { void f() {} }; void g() {} }'),
                         ["A", "B_C", "D"])
        with self.assertRaises(SystemExit):
            som.enum_constants("enum E { @Deprecated A, B; }")

    def test_BEカタログを読めなければ止まる(self):
        os.remove(os.path.join(self.root, "backend/src/main/java/com/mannschaft/app/dashboard/WidgetKey.java"))
        with self.assertRaises(SystemExit):
            self.scan()


# 鍵を集める全経路の表（Codex 検分 #6697 P2-1〜3 と不変条件「判断できないキーは必ず動的キーとして台帳へ。黙って捨てない」）。
# (名前, ページの本文, 期待する文言 {キー: 内容}, 期待する動的キーの式の一覧)
F = "components/my/MyCard.vue"
COLLECTION_CASES = [
    ("P2-1 リテラルと束縛した変数を渡す呼び出しの両方を展開する",
     "const label = (k: string) => t(`guide.${k}`)\nlabel('title')\nconst x = 'intro'\nlabel(x)\n",
     {"guide.intro": "試合"}, []),
    ("P2-1 解けない引数の呼び出しが 1 件でもあれば既定の展開に戻す（先頭でない変数）",
     "const label = (k: string) => t(`guide.${k}`)\nlabel('title')\nlabel(props.k)\n",
     {"guide.intro": "試合", "guide.steps.step2": "共有ファイル"}, []),
    ("P2-1 解けない引数の呼び出しが 1 件でもあれば動的キー（先頭の変数）",
     "const f = (k: string) => t(k) + '!'\nf('guide.title')\nf(props.k)\n",
     {}, ["${k}"]),
    ("P2-1 関数を値として渡すと呼び出しが見えないので既定の展開に戻す",
     "const g = (k: string) => t(`guide.${k}`)\ng('title')\nconst ys = keys.map(g)\n",
     {"guide.intro": "試合", "guide.steps.step2": "共有ファイル"}, []),
    ("P2-2 tm に最上位の名前空間を渡すと部分木を辿る",
     "const all = tm('guide')\n",
     {"guide.intro": "試合", "guide.steps.step2": "共有ファイル"}, []),
    ("P2-2 t に 1 語のキー",
     "const v = t('empty')\n",
     {"empty": "有料"}, []),
    ("P2-3 先頭の階層に固定文字と変数が混ざるテンプレート",
     "const v = t(`gui${suffix}.intro`)\n",
     {"guide.intro": "試合"}, []),
    ("文字列の連結",
     "const v = t('guide.' + part)\n",
     {"guide.intro": "試合", "guide.steps.step2": "共有ファイル"}, []),
    ("先頭が変数の連結は動的キー",
     "const v = t(prefix + '.intro')\n",
     {}, ["${prefix}.intro"]),
    ("変数そのものは束縛を辿る（const・computed・as）",
     "const k = 'guide.intro'\nconst c = computed(() => 'guide.steps.step2')\nconst v = t(k) + t(c.value as string)\n",
     {"guide.intro": "試合", "guide.steps.step2": "共有ファイル"}, []),
    ("束縛を辿れない変数は動的キー",
     "const v = t(props.labelKey)\n",
     {}, ["${props.labelKey}"]),
    ("同じファイルの対応表のプロパティを辿る",
     "const items = [{ labelKey: 'guide.title' }, { labelKey: 'guide.intro' }]\nconst v = items.map((i) => t(i.labelKey))\n",
     {"guide.intro": "試合"}, []),
    ("三項演算子と既定値の枝",
     "const v = t(ok ? 'guide.title' : 'guide.intro') + t(a ?? 'plain.ok')\n",
     {"guide.intro": "試合"}, ["${a??'plain.ok'}"]),
    ("包みの引数と同じ名前を別の呼び出しにも渡していれば素通しとみなさない",
     "const t = (key: string) => useNuxtApp().$i18n.t(key)\nconst w = keys.map((key) => te(key))\n",
     {}, ["${key}"]),
    # --- Codex 検分 2 回目（#6697）---
    ("P1 テンプレート文字列の補間の中の翻訳関数",
     "const v = `${t('guide.intro')}`\nconst w = `a ${`b ${tm('guide.steps')}`}`\n",
     {"guide.intro": "試合", "guide.steps.step2": "共有ファイル"}, []),
    ("P1 補間の中の解けない翻訳関数は動的キー",
     "const v = `x ${t(props.k)}`\n",
     {}, ["${props.k}"]),
    ("P2 別のオブジェクトの同じ名前のプロパティでは確定しない",
     "const items = [{ labelKey: 'guide.title' }]\nconst v = t(props.labelKey)\n",
     {}, ["${props.labelKey}"]),
    ("P2 同じ束縛のオブジェクトのプロパティは確定する",
     "const cfg = { k: 'guide.intro', other: 1 }\nconst v = t(cfg.k)\n",
     {"guide.intro": "試合"}, []),
    ("P2 展開（...）のあるオブジェクトに無いプロパティは確定しない",
     "const cfg = { ...base, j: 'guide.title' }\nconst v = t(cfg.k)\n",
     {}, ["${cfg.k}"]),
    ("P2 ループ変数の元が解けない配列なら確定しない",
     "const v = rows.map((i) => t(i.labelKey))\nconst items = [{ labelKey: 'guide.title' }]\n",
     {}, ["${i.labelKey}"]),
    ("P2 tm の別名は部分木ごと照合する",
     "const { tm: messages, te: has, rt: render } = useI18n()\nconst v = messages('guide')\nconst w = has(`${p}.x`) && render(q)\n",
     {"guide.intro": "試合", "guide.steps.step2": "共有ファイル"}, ["${p}.x", "${q}"]),
    ("P2 tm を代入した別名も部分木ごと照合する",
     "const i18n = useI18n()\nconst msgs = i18n.tm\nconst v = msgs('guide')\n",
     {"guide.intro": "試合", "guide.steps.step2": "共有ファイル"}, []),
    ("同じ名前の別の束縛があれば関数の引数で確定しない",
     "const label = (k: string) => t(`guide.${k}`)\nlabel('title')\nconst w = list.map((k) => t(`guide.${k}`))\n",
     {"guide.intro": "試合", "guide.steps.step2": "共有ファイル"}, []),
    ("関数の外で同じ名前を使っても引数で確定しない",
     "function label(k: string) { return k }\nlabel('guide.title')\nconst v = t(k)\n",
     {}, ["${k}"]),
    # --- Codex 検分 3 回目（#6697）---
    ("P2-1 展開（...）のあるオブジェクトのリテラルは確定しない",
     "const cfg = { k: 'guide.title', ...props }\nconst v = t(cfg.k)\n", {}, ["${cfg.k}"]),
    ("P2-1 プロパティへの再代入があれば確定しない",
     "const cfg = { k: 'guide.title' }\ncfg.k = props.k\nconst v = t(cfg.k)\n", {}, ["${cfg.k}"]),
    ("P2-1 添字での代入があれば確定しない",
     "const cfg = { k: 'guide.title' }\ncfg['k'] = props.k\nconst v = t(cfg.k)\n", {}, ["${cfg.k}"]),
    ("P2-1 Object.assign があれば確定しない",
     "const cfg = { k: 'guide.title' }\nObject.assign(cfg, props)\nconst v = t(cfg.k)\n", {}, ["${cfg.k}"]),
    ("P2-1 値として渡していれば確定しない（変更の可能性）",
     "const cfg = { k: 'guide.title' }\nmutate(cfg)\nconst v = t(cfg.k)\n", {}, ["${cfg.k}"]),
    ("P2-1 分割代入での上書きがあれば確定しない",
     "const cfg = { k: 'guide.title' }\n;({ k: cfg.k } = props)\nconst v = t(cfg.k)\n", {}, ["${cfg.k}"]),
    ("P2-1 let の束縛は確定しない",
     "let cfg = { k: 'guide.title' }\nconst v = t(cfg.k)\n", {}, ["${cfg.k}"]),
    ("P2-1 配列に push があればループ変数のプロパティを確定しない",
     "const items = [{ k: 'guide.title' }]\nitems.push(props.item)\nconst v = items.map((i) => t(i.k))\n", {}, ["${i.k}"]),
    ("P2-1 ループ変数のプロパティへの代入があれば確定しない",
     "const items = [{ k: 'guide.title' }]\nitems.forEach((i) => { i.k = props.k })\nconst v = items.map((i) => t(i.k))\n",
     {}, ["${i.k}"]),
    ("P2-1 変数への複合代入があれば確定しない",
     "let key = 'guide.'\nkey += props.k\nconst v = t(key)\n", {}, ["${key}"]),
    ("P2-2 任意呼び出しの翻訳関数",
     "const v = tm?.('guide')\nconst w = t?.(props.k)\n",
     {"guide.intro": "試合", "guide.steps.step2": "共有ファイル"}, ["${props.k}"]),
    ("P2-3 直接代入の別名",
     "const msgs = tm\nconst v = msgs('guide')\n",
     {"guide.intro": "試合", "guide.steps.step2": "共有ファイル"}, []),
    ("翻訳関数を値として渡すのは要対応の行",
     "const v = resolveApiErrorMessage({ t, te }, code)\n",
     {}, ["<数え合わせ 参照 t: 値として使う>", "<数え合わせ 参照 te: 値として使う>"]),
    # --- Codex 検分 4 回目（#6697）: 許可リストに無い形は未解決 ---
    ("P2-2 tm を包む関数の呼び出しは tm の規則（部分木）で照合する",
     "const msgs = (key: string) => tm(key)\nconst v = msgs('guide.steps')\n",
     {"guide.steps.step2": "共有ファイル"}, []),
    ("P2-2 引数をそのまま渡さない包みは素通しにしない",
     "const t = (key: string) => tm(key + '.title')\nconst v = t('guide')\n",
     {}, ["${key}.title"]),
    # 8 回目: 素通しにできない包みの中の呼び出しは、変数の動的キーでなく「要対応」の行にする
    ("包みを値として渡すなら素通しにしない",
     "const tr = (key: string) => tm(key)\nconst v = tr('guide.title')\nuse(tr)\n",
     {}, ["<包み tr: 素通しにできない（値として使う）>"]),
    ("P2-3 計算プロパティのあるオブジェクトは確定しない",
     "const cfg = { key: 'plain.ok', [k]: 'empty' }\nconst v = t(cfg.key)\n", {}, ["${cfg.key}"]),
    ("getter のあるオブジェクトは確定しない",
     "const cfg = { get key() { return props.k } }\nconst v = t(cfg.key)\n", {}, ["${cfg.key}"]),
    ("メソッドのあるオブジェクトは確定しない",
     "const cfg = { key: 'guide.title', reset() { return 1 } }\nconst v = t(cfg.key)\n", {}, ["${cfg.key}"]),
    ("短縮形のプロパティのあるオブジェクトは確定しない",
     # 'guide.intro' は翻訳関数に渡さない文字列として数える。cfg.key は短縮形なので確定しない
     "const key = 'guide.intro'\nconst cfg = { key }\nconst v = t(cfg.key)\n", {"guide.intro": "試合"}, ["${cfg.key}"]),
    # --- Codex 検分 5 回目: 型の演算子は優先順位どおりに外し、残りを許可リストで確かめる ---
    ("P2-2 as の後ろの連結を切り捨てない（Codex の例）",
     "const prefix = 'guide.'\nconst v = t(prefix as string + 'intro')\n", {"guide.intro": "試合"}, []),
    ("括弧の中の as",
     "const prefix = 'guide.'\nconst v = t((prefix as string) + 'intro')\n", {"guide.intro": "試合"}, []),
    ("satisfies の後ろの連結",
     "const prefix = 'guide.'\nconst v = t(prefix satisfies string + 'intro')\n", {"guide.intro": "試合"}, []),
    ("as の連鎖",
     "const prefix = 'guide.'\nconst v = t(prefix as unknown as string + 'intro')\n", {"guide.intro": "試合"}, []),
    ("合併型の as",
     "const prefix = 'guide.'\nconst v = t(prefix as string | undefined + 'intro')\n", {"guide.intro": "試合"}, []),
    ("総称型の as",
     "const prefix = 'guide.'\nconst v = t(prefix as Lower<string> + 'intro')\n", {"guide.intro": "試合"}, []),
    ("後置の非 null",
     "const prefix = 'guide.'\nconst v = t(prefix! + 'intro')\n", {"guide.intro": "試合"}, []),
    ("テンプレートの中の as",
     "const prefix = 'guide.'\nconst v = t(`${prefix as string}intro`)\n", {"guide.intro": "試合"}, []),
    ("computed の括弧が途中で閉じる式は確定しない",
     "const v = t(computed(() => 'guide.title')(x))\n", {}, ["${computed(()=>'guide.title')(x)}"]),
    ("computed の中の連結",
     "const prefix = 'guide.'\nconst v = t(computed(() => prefix as string + 'intro'))\n", {"guide.intro": "試合"}, []),
    # 7 回目の書き直しで TypeScript のパーサーが読む: `as Foo & Bar` の型は `+` の前で終わる（(prefix as Foo & Bar) + 'intro'）
    ("交差型の as の後ろの連結",
     "const prefix = 'guide.'\nconst v = t(prefix as Foo & Bar + 'intro')\n", {"guide.intro": "試合"}, []),
    ("右辺の as の後ろを切り捨ててオブジェクトを確定しない",
     # 'guide.intro' は翻訳関数に渡さない文字列として数える。cfg.key は確定しない
     "const cfg = { key: 'guide.intro' } as Cfg || other\nconst v = t(cfg.key)\n", {"guide.intro": "試合"}, ["${cfg.key}"]),
    # --- Codex 検分 6 回目: エスケープ。6 回目は復号せず未解決にした。7 回目の書き直しで、TypeScript のパーサーが
    #     復号した値で確定する（復号の誤りが入りえないので、`guide\u002eintro` は guide.intro として照合する） ---
    ("P2-3 \\u のエスケープ（Codex の例）", "const v = t('guide\\u002eintro')\n", {"guide.intro": "試合"}, []),
    ("\\x のエスケープ", "const v = t('guide\\x2eintro')\n", {"guide.intro": "試合"}, []),
    ("\\u{} のエスケープ", "const v = t('guide\\u{2e}intro')\n", {"guide.intro": "試合"}, []),
    ("行の継続", "const v = t('guide.\\\nintro')\n", {"guide.intro": "試合"}, []),
    ("テンプレートの固定部分のエスケープ", "const v = t(`guide\\u002e${'intro'}`)\n", {"guide.intro": "試合"}, []),
    ("許可リストに無い文字", "const v = t('guide intro')\n", {}, ["guide intro"]),
    ("翻訳関数に渡さない文字列のエスケープも復号した値で数える",
     "const k = 'guide\\u002eintro'\n", {"guide.intro": "試合"}, []),
    ("キーになりえない文字を含む文字列は数えない", "const a = 'x\\n'\nconst b = '([\\\\d.]+)'\nconst c = 'guide.\\tintro'\n", {}, []),
    ("識別子のエスケープは復号した名前で翻訳関数とみなす", "const v = \\u0074('guide.intro')\n", {"guide.intro": "試合"}, []),
    ("正規表現の中の \\u は数えない", "const r = /[\\u3040-\\u9fff]+/g\n", {}, []),
    ("let の再代入があれば確定しない",
     "let k = 'guide.intro'\nk = props.k\nconst v = t(k)\n", {"guide.intro": "試合"}, ["${k}"]),
    ("分割代入での再代入があれば確定しない",
     "let k = 'guide.intro'\n;({ k } = props)\nconst v = t(k)\n", {"guide.intro": "試合"}, ["${k}"]),
    ("値が式のプロパティのあるオブジェクトは確定しない",
     "const cfg = { key: 'guide.title', other: props.k }\nconst v = t(cfg.key)\n", {}, ["${cfg.key}"]),
    ("要素が式の配列は確定しない",
     "const keys = ['guide.title', props.k]\nfor (const k of keys) t(k)\n", {}, ["${k}"]),
    ("文字列のキーとリテラルの値だけのオブジェクトは確定する",
     "const cfg = { 'key': 'guide.intro', n: 1 }\nconst v = t(cfg.key)\n", {"guide.intro": "試合"}, []),
    # --- Codex 検分 7 回目: 束縛とスコープを構文木で取る ---
    ("P2-2 正規表現の中の引用符の後ろの呼び出しを隠さない（Codex の例）",
     "const re = /'/; const v = t('guide.intro')\n", {"guide.intro": "試合"}, []),
    ("正規表現の中の引用符と補間の記号",
     "const re = /[`'\"]|\\${/g\nconst v = t('guide.intro')\n", {"guide.intro": "試合"}, []),
    ("P2-3 宣言でないループの左辺で書き換えた変数は確定しない（Codex の例）",
     "let key = 'title'\nfor (key of ['intro']) t('guide.' + key)\n",
     {"guide.intro": "試合", "guide.steps.step2": "共有ファイル"}, []),
    ("for...in の左辺で書き換えた変数は確定しない",
     "let key = 'guide.title'\nfor (key in obj) t(key)\n", {}, ["${key}"]),
    ("P2-4 メソッドの引数は外側の同じ名前に束縛しない（Codex の例）",
     "const key = 'guide.title'\nconst o = { foo(key) { return t(key) } }\n", {}, ["${key}"]),
    ("P2-4 メソッドの引数の連結は先頭以外を任意の文字列にする",
     "const key = 'title'\nconst o = { foo(key) { return t('guide.' + key) } }\n",
     {"guide.intro": "試合", "guide.steps.step2": "共有ファイル"}, []),
    ("ブロックの中の同じ名前の束縛は外側と別",
     "const key = 'guide.title'\nif (x) { const key = props.k; t(key) }\n", {}, ["${key}"]),
    ("catch の束縛は確定しない",
     "try { f() } catch (key) { t(key) }\n", {}, ["${key}"]),
    ("import した名前は確定しない",
     "import { key } from './keys'\nconst v = t(key)\n", {}, ["${key}"]),
    ("分割代入の名前は確定しない",
     "const { key } = { key: 'guide.title' }\nconst v = t(key)\n", {}, ["${key}"]),
    ("後置の増分で書き換えた変数は確定しない",
     "let k = 'guide.intro'\nk++\nconst v = t(k)\n", {"guide.intro": "試合"}, ["${k}"]),
    ("te・rt・$t も翻訳関数",
     "const v = te(`${p}.x`) && rt(`${q}.y`) && $t(`${r}.z`)\n",
     {}, ["${p}.x", "${q}.y", "${r}.z"]),
    # --- Codex 検分 8 回目: 数えずに外す経路を 0 にする（外すなら要対応の行） ---
    ("引数の無い翻訳関数の呼び出しは要対応の行", "const v = t()\n", {}, ["<引数の無い呼び出し t>"]),
    ("先頭が展開の翻訳関数の呼び出しは要対応の行", "const v = t(...args)\n", {}, ["<展開の引数 t(...args)>"]),
    ("添字で取り出した翻訳関数", "const i18n = useI18n()\nconst v = i18n['t']('guide.intro')\n", {"guide.intro": "試合"}, []),
    ("添字で取り出した翻訳関数の解けない呼び出しは動的キー", "const v = useI18n()['tm'](props.k)\n", {}, ["${props.k}"]),
    # --- Codex 検分 9 回目 P2-1: export は型検査器のモジュールの export の一覧で判定する ---
    # --- Codex 検分 10 回目: 値の確定は「参照の位置の許可リスト」（初期化子は const のリテラルだけ・参照は全て読むだけの位置） ---
    ("P2-3 名前付きの関数式の内部の名前での呼び出しも引数に数える（Codex の例）",
     "const f = function recurse(key: string) { t(key); if (deep) recurse(remoteKey) }\nf('guide.intro')\n", {"guide.intro": "試合"}, ["${key}"]),
    ("名前付きの関数式の内部の名前を値として渡せば確定しない",
     "const f = function recurse(key: string) { t(key); use(recurse) }\nf('guide.intro')\n", {"guide.intro": "試合"}, ["${key}"]),
    ("関数宣言の自己参照の呼び出しの引数も解けなければ確定しない",
     "function g(k: string) { t(k); if (deep) g(remoteKey) }\ng('guide.intro')\n", {"guide.intro": "試合"}, ["${k}"]),
    ("関数宣言の巻き上げ: 宣言より前の呼び出しも数える",
     "g('guide.intro')\nfunction g(k: string) { return t(k) + '!' }\n", {"guide.intro": "試合"}, []),
    ("関数宣言の巻き上げ: 宣言より前に値として渡せば確定しない",
     "use(g)\nfunction g(k: string) { return t(k) + '!' }\ng('guide.intro')\n", {"guide.intro": "試合"}, ["${k}"]),
    ("reactive の配列は確定しない（関数の呼び出しの初期化子）",
     "const rows = reactive([{ k: 'guide.intro' }])\nconst v = rows.map((r) => t(r.k))\n", {"guide.intro": "試合"}, ["${r.k}"]),
    ("ref の配列は確定しない（関数の呼び出しの初期化子）",
     "const rows = ref([{ k: 'guide.intro' }])\nconst v = rows.value.map((r) => t(r.k))\n", {"guide.intro": "試合"}, ["${r.k}"]),
    ("ref の再代入があれば確定しない",
     "const k = ref('guide.intro')\nk.value = remoteKey\nconst v = t(k.value)\n", {"guide.intro": "試合"}, ["${k.value}"]),
    ("Object.assign に渡したオブジェクトは確定しない",
     "const cfg = { k: 'guide.intro' }\nObject.assign(cfg, remote)\nconst v = t(cfg.k)\n", {"guide.intro": "試合"}, ["${cfg.k}"]),
    ("toRef に渡したオブジェクトは確定しない",
     "const cfg = { k: 'guide.intro' }\nconst kr = toRef(cfg, 'k')\nconst v = t(cfg.k)\n", {"guide.intro": "試合"}, ["${cfg.k}"]),
    ("展開で写した先から要素を書き換えうる配列は確定しない",
     "const items = [{ k: 'guide.intro' }]\nconst copy = [...items]\nObject.assign(copy[0], remote)\nconst v = items.map((i) => t(i.k))\n",
     {"guide.intro": "試合"}, ["${i.k}"]),
    ("分割代入の右辺に使ったオブジェクトは確定しない",
     "const cfg = { k: 'guide.intro' }\nconst { ...rest } = cfg\nconst v = t(cfg.k)\n", {"guide.intro": "試合"}, ["${cfg.k}"]),
    ("let の束縛は確定しない（const だけ）",
     "let k = 'guide.intro'\nconst v = t(k)\n", {"guide.intro": "試合"}, ["${k}"]),
    ("computed の束縛を関数に渡せば確定しない",
     "const c = computed(() => 'guide.intro')\nuse(c)\nconst v = t(c.value)\n", {"guide.intro": "試合"}, ["${c.value}"]),
    ("要素のオブジェクトを関数に渡せば確定しない",
     "const items = [{ k: 'guide.intro' }]\nconst v = items.map((i) => { touch(i); return t(i.k) })\n", {"guide.intro": "試合"}, ["${i.k}"]),
    ("文字列の const は言語上書き換えられないので、関数に渡しても確定する",
     "const k = 'guide.intro'\nuse(k)\nconst v = t(k)\n", {"guide.intro": "試合"}, []),
    ("オブジェクトの文字列のプロパティを関数に渡しても確定する（文字列は書き換えられない）",
     "const cfg = { k: 'guide.intro' }\nuse(cfg.k)\nconst v = t(cfg.k)\n", {"guide.intro": "試合"}, []),
    ("文字列だけのオブジェクトの展開は写すのが書き換えられない値なので確定する",
     "const items = [{ k: 'guide.intro' }]\nconst rows = items.map((i) => ({ ...i, n: 1 }))\nconst v = items.map((i) => t(i.k))\n",
     {"guide.intro": "試合"}, []),
    ("読むだけの配列のメソッドの結果を読むだけの位置で使うなら確定する",
     "const items = [{ k: 'guide.title' }, { k: 'guide.intro' }]\nconst n = items.length\nconst v = items.map((i) => t(i.k)).join(', ')\n",
     {"guide.intro": "試合"}, []),
    # --- Codex 検分 11 回目 P2-3: 配列のメソッドのコールバックは第 3 引数から元の配列を書き換えうる ---
    ("P2-3 名前のコールバックを渡した配列は確定しない（Codex の例）",
     "const keys = ['guide.intro']\nkeys.forEach(fn)\nconst v = keys.map((k) => t(k))\n", {"guide.intro": "試合"}, ["${k}"]),
    ("値として渡したコールバックも確定しない",
     "const keys = ['guide.intro']\nconst v = keys.map((k) => t(k))\nconst w = keys.some(handlers.check)\n", {"guide.intro": "試合"}, ["${k}"]),
    ("展開で渡したコールバックも確定しない",
     "const keys = ['guide.intro']\nconst v = keys.map((k) => t(k))\nkeys.forEach(...cbs)\n", {"guide.intro": "試合"}, ["${k}"]),
    ("関数式の arguments から元の配列に届くコールバックは確定しない",
     "const keys = ['guide.intro']\nkeys.forEach(function () { arguments[2].push(remoteKey) })\nconst v = keys.map((k) => t(k))\n", {"guide.intro": "試合"}, ["${k}"]),
    ("第 3 引数で元の配列を書き換えるコールバックは確定しない",
     "const keys = ['guide.intro']\nkeys.forEach((k, i, arr) => arr.push(remoteKey))\nconst v = keys.map((k) => t(k))\n", {"guide.intro": "試合"}, ["${k}"]),
    ("第 3 引数を読むだけのコールバックなら確定する",
     "const keys = ['guide.intro']\nkeys.forEach((k, i, arr) => log(arr.length))\nconst v = keys.map((k) => t(k))\n", {"guide.intro": "試合"}, []),
]
# ES の export は普通の <script> に書く（<script setup> の ES の export は Vue がコンパイルで拒む。Codex 検分 11 回目 P2-1 の入れ子で、
# setup の export はモジュールの範囲へ移し、要対応の行にする）。前置きを付けずに普通の <script> で流す
MODULE_CASES = [
    ("P2-1 export した関数は他のファイルから呼ばれるので先頭が解けない",
     "const { t } = useI18n()\nexport function g(k: string) { return t(`${k}.intro`) }\ng('guide')\n",
     {}, ["${k}.intro"]),
    ("export した包み",
     "const { t } = useI18n()\nexport const tr = (key: string) => t(key)\nconst v = tr('guide.intro')\n",
     {"guide.intro": "試合"}, ["<包み tr: 素通しにできない（export）>"]),
    # --- Codex 検分 9 回目 P2-1: export は型検査器のモジュールの export の一覧で判定する ---
    ("宣言と別に export した関数の引数は確定しない",
     "const { t } = useI18n()\nfunction g(k: string) { return t(`${k}.intro`) }\ng('guide')\nexport { g }\n", {}, ["${k}.intro"]),
    ("export default した関数の引数は確定しない",
     "const { t } = useI18n()\nfunction g(k: string) { return t(`${k}.intro`) }\ng('guide')\nexport default g\n", {}, ["${k}.intro"]),
    ("宣言と別に export したオブジェクトのプロパティは確定しない（他のファイルが中身を変えうる）",
     "const { t } = useI18n()\nconst cfg = { k: 'guide.title' }\nexport { cfg as config }\nconst v = t(cfg.k)\n", {}, ["${cfg.k}"]),
    ("P2-1 宣言と別に export した包み（Codex の例）",
     "const { t } = useI18n()\nconst tr = (key: string) => t(key)\nexport { tr }\nconst v = tr('guide.intro')\n",
     {"guide.intro": "試合"}, ["<包み tr: 素通しにできない（export）>"]),
    ("export default した包み",
     "const { t } = useI18n()\nconst tr = (key: string) => t(key)\nexport default tr\nconst v = tr('guide.intro')\n",
     {"guide.intro": "試合"}, ["<包み tr: 素通しにできない（値として使う・export）>"]),
    ("別名で export した包み",
     "const { t } = useI18n()\nfunction tr(key: string) { return t(key) }\nexport { tr as translate }\nconst v = tr('guide.intro')\n",
     {"guide.intro": "試合"}, ["<包み tr: 素通しにできない（値として使う・export）>"]),
]
# 分割代入の t と衝突しないよう、前置きの `const { t, te, tm, rt } = useI18n()` を付けずに流す包みの形
WRAPPER_CASES = [
    # --- Codex 検分 9 回目 P2-1〜3 ---
    ("P2-2 文字列のプロパティ名の分割代入の別名（Codex の例）",
     "const { 'tm': msgs } = useI18n()\nconst v = msgs('guide')\n",
     {"guide.intro": "試合", "guide.steps.step2": "共有ファイル"}, []),
    ("計算されたリテラルのプロパティ名の分割代入の別名",
     "const { ['tm']: msgs } = useI18n()\nconst v = msgs('guide')\n",
     {"guide.intro": "試合", "guide.steps.step2": "共有ファイル"}, []),
    ("名前を示せない計算のプロパティ名の分割代入は要対応",
     "const { [name]: f } = useI18n()\nconst v = f('guide.intro')\n",
     {"guide.intro": "試合"}, ["<数え合わせ 計算されたメンバー [name]:f: 番人が照合できない>"]),
    ("P2-3 計算されたメンバーの呼び出しは要対応（Codex の例）",
     "const i18n = useI18n()\nconst v = i18n[method]('guide.intro')\n",
     {"guide.intro": "試合"}, ["<数え合わせ 計算されたメンバー i18n[method]: 番人が照合できない>"]),
    ("計算されたメンバーを値として取り出すのも要対応",
     "const f = useNuxtApp().$i18n[name]\n", {}, ["<数え合わせ 計算されたメンバー $i18n[name]: 番人が照合できない>"]),
    ("as any を挟んでも記号で追う",
     "const x = useI18n() as any\nconst v = x.t('guide.intro')\n", {"guide.intro": "試合"}, []),
    ("i18n のオブジェクトを値として渡すのは要対応",
     "const v = foo(useI18n())\n", {}, ["<数え合わせ 参照 useI18n: 値として使う>"]),
    ("i18n のオブジェクトの残余を受け取った名前も追う",
     "const { locale, ...rest } = useI18n()\nconst v = rest.t('guide.intro')\nuse(rest)\n",
     {"guide.intro": "試合"}, ["<数え合わせ 参照 rest: 値として使う>"]),
    # --- Codex 検分 8 回目 P2-2: 素通しにする条件（全ての参照が呼び出し・第 1 引数が実際にあり展開でない・既定値も残余も無い・
    #     export しない）。1 つでも欠ければ、包みの中の呼び出しを要対応の行にする。呼び出し側に書いた 'guide.intro' は
    #     翻訳関数に渡さない文字列として数える ---
    ("P2-2 既定値のある包みを引数なしで呼ぶ（Codex の例）",
     "const { t } = useI18n()\nconst tr = (key = props.k) => t(key)\nconst v = tr()\n",
     {}, ["<包み tr: 素通しにできない（引数の無い呼び出し・既定値）>"]),
    ("P2-2 包みを展開の引数で呼ぶ（Codex の例）",
     "const { t } = useI18n()\nconst tr = (key: string) => t(key)\nconst v = tr(...args)\n",
     {}, ["<包み tr: 素通しにできない（展開の引数）>"]),
    ("残余の引数の包み",
     "const { t } = useI18n()\nconst tr = (...key: string[]) => t(key)\nconst v = tr('guide.intro')\n",
     {"guide.intro": "試合"}, ["<包み tr: 素通しにできない（残余の引数）>"]),
    ("既定値は包みの他の引数でも素通しにしない",
     "const { t } = useI18n()\nconst tr = (key: string, p = {}) => t(key, p)\nconst v = tr('guide.intro')\n",
     {"guide.intro": "試合"}, ["<包み tr: 素通しにできない（既定値）>"]),
    ("翻訳関数の包みの中の素通しは呼び出し側で照合する",
     "const tt = useNuxtApp().$i18n\nconst t = (key: string) => tt.t(key)\nconst v = t('guide.intro') + t(props.k)\n",
     {"guide.intro": "試合"}, ["${props.k}"]),
    ("型の注釈の付いた包み",
     "const t = (key: string, p?: object) => useNuxtApp().$i18n.t(key, p as never) as string\nconst v = t('guide.intro')\n",
     {"guide.intro": "試合"}, []),
    ("P2-2 翻訳関数の名前で tm を包む（Codex の例）",
     "const { tm } = useI18n()\nconst t = (key: string) => tm(key)\nconst v = t('guide.steps')\n",
     {"guide.steps.step2": "共有ファイル"}, []),
]
TEMPLATE_CASES = [
    # --- Codex 検分 11 回目 P2-1: 普通の script・script setup・テンプレートの束縛の入れ子 ---
    ("P2-1 普通の script の関数は setup の名前を見ない（Codex の例）",
     '<script lang="ts">\nexport function label() { return t(k) }\n</script>\n'
     '<script setup lang="ts">\nconst k = \'guide.intro\'\n</script>\n<template><p>{{ t(k) }}</p></template>\n',
     {"guide.intro": "試合"}, ["${k}"]),
    ("テンプレートは setup の名前を普通の script の同じ名前より先に見る",
     '<script lang="ts">\nconst k = \'guide.intro\'\n</script>\n'
     '<script setup lang="ts">\nconst k = props.k\n</script>\n<template><p>{{ t(k) }}</p></template>\n',
     {"guide.intro": "試合"}, ["${k}"]),
    ("setup とテンプレートは普通の script の名前を見る",
     '<script lang="ts">\nconst K = \'guide.intro\'\n</script>\n'
     '<script setup lang="ts">\nconst v = t(K)\n</script>\n<template><p>{{ t(K) }}</p></template>\n',
     {"guide.intro": "試合"}, []),
    ("setup の import・型の export・トップレベルの await があっても読める",
     '<script setup lang="ts">\nimport X from \'./x\'\nexport interface P { a: string }\nconst data = await load()\n'
     'const k = \'guide.intro\'\n</script>\n<template><X>{{ t(k) }}</X></template>\n',
     {"guide.intro": "試合"}, []),
    ("script setup の ES の export は要対応（Vue がコンパイルで拒む）",
     '<script setup lang="ts">\nexport const k = \'guide.intro\'\n</script>\n<template><p>{{ t(k) }}</p></template>\n',
     {"guide.intro": "試合"}, ["<読めない形: script setup の ES の export（Vue はコンパイルで拒む）>"]),
    ("defineProps の分割代入の名前は確定しない（既定値があっても親が渡しうる）",
     '<script setup lang="ts">\nconst { k = \'guide.intro\' } = defineProps<{ k?: string }>()\n</script>\n'
     '<template><p>{{ t(k) }}</p></template>\n',
     {"guide.intro": "試合"}, ["${k}"]),
    # --- Codex 検分 10 回目: v-model は書き込み・子へのプロパティは値渡し ---
    ("P2-1 ref の .value の先のメソッドで書き換える配列は確定しない（Codex の例）",
     '<script setup lang="ts">\nconst keys = ref([\'guide.intro\'])\nkeys.value.push(remoteKey)\n</script>\n'
     '<template><p v-for="k in keys">{{ t(k) }}</p></template>\n',
     {"guide.intro": "試合"}, ["${k}"]),
    ("P2-2 v-model で書き換える reactive のプロパティは確定しない（Codex の例）",
     '<script setup lang="ts">\nconst form = reactive({ label: \'guide.intro\' })\n</script>\n'
     '<template><input v-model="form.label"><p>{{ t(form.label) }}</p></template>\n',
     {"guide.intro": "試合"}, ["${form.label}"]),
    ("v-model で書き換える const のオブジェクトのプロパティも確定しない",
     '<script setup lang="ts">\nconst form = { label: \'guide.intro\' }\n</script>\n'
     '<template><input v-model="form.label"><p>{{ t(form.label) }}</p></template>\n',
     {"guide.intro": "試合"}, ["${form.label}"]),
    ("修飾子の付いた v-model も書き込み",
     '<script setup lang="ts">\nconst form = { label: \'guide.intro\' }\n</script>\n'
     '<template><input v-model.trim="form.label"><p>{{ t(form.label) }}</p></template>\n',
     {"guide.intro": "試合"}, ["${form.label}"]),
    ("引数の付いた v-model も書き込み",
     '<script setup lang="ts">\nconst form = { label: \'guide.intro\' }\n</script>\n'
     '<template><X v-model:title="form.label" /><p>{{ t(form.label) }}</p></template>\n',
     {"guide.intro": "試合"}, ["${form.label}"]),
    ("子のプロパティに渡した配列は確定しない（子が中身を書き換えうる）",
     '<script setup lang="ts">\nconst rows = [{ k: \'guide.intro\' }]\n</script>\n'
     '<template><X :items="rows" /><p v-for="r in rows">{{ t(r.k) }}</p></template>\n',
     {"guide.intro": "試合"}, ["${r.k}"]),
    ("子のプロパティに渡すのが文字列なら確定する",
     '<script setup lang="ts">\nconst rows = [{ k: \'guide.intro\' }]\n</script>\n'
     '<template><p v-for="r in rows" :title="r.k">{{ t(r.k) }}</p></template>\n',
     {"guide.intro": "試合"}, []),
    # --- Codex 検分 9 回目 P2-4: Vue の評価のスコープ ---
    ("P2-4 同じ要素の v-if は v-for のループの外で評価する（Codex の例）",
     '<script setup lang="ts">\nconst it = { k: \'guide.intro\' }\n</script>\n'
     '<template><p v-for="it in rows" v-if="t(it.k)" /></template>\n',
     {"guide.intro": "試合"}, []),
    ("同じ要素の v-else-if も v-for のループの外",
     '<script setup lang="ts">\nconst it = { k: \'guide.intro\' }\n</script>\n'
     '<template><p v-if="a" /><p v-for="it in rows" v-else-if="t(it.k)" /></template>\n',
     {"guide.intro": "試合"}, []),
    ("v-for の右辺はループの束縛の外",
     '<script setup lang="ts">\nconst it = [{ k: \'guide.intro\' }]\n</script>\n'
     '<template><p v-for="it in it">{{ t(it.k) }}</p></template>\n',
     {"guide.intro": "試合"}, []),
    ("v-slot の引数は子の範囲だけで束縛する（要素の属性は外）",
     '<script setup lang="ts">\nconst it = { k: \'guide.intro\' }\n</script>\n'
     '<template><X v-slot="{ it }" :title="t(it.k)">{{ t(it.j) }}</X></template>\n',
     {"guide.intro": "試合"}, ["${it.j}"]),
    ("v-show は要素ごと（ループの内側）",
     '<template><p v-for="it in rows" v-show="t(it.k)" /></template>\n', {}, ["${it.k}"]),
    # --- Codex 検分 8 回目 P2-1: ディレクティブを @vue/compiler-sfc の正規化どおりの意味の形にそろえる ---
    ("P2-1 属性名だけの :keypath は同じ名前の式（Codex の例）",
     # 連結にして、文字列の数え上げ（census）では拾えないようにする
     '<script setup lang="ts">\nconst keypath = \'guide.\' + \'intro\'\n</script>\n<template><i18n-t :keypath /></template>\n',
     {"guide.intro": "試合"}, []),
    ("属性名だけの :keypath が解けなければ動的キー",
     '<template><i18n-t :keypath /></template>\n', {}, ["${keypath}"]),
    ("属性名だけの v-bind はキャメルケースの名前の式（i18n-t の :keypath と同じ扱い）",
     '<script setup lang="ts">\nconst keyPath = \'guide.\' + \'intro\'\n</script>\n<template><p :key-path /><p>{{ t(keyPath) }}</p></template>\n',
     {"guide.intro": "試合"}, []),
    ("i18n-t の一括の束縛は要対応",
     '<template><i18n-t v-bind="opts" /></template>\n', {}, ['<読めない形: i18n-t の一括の束縛 v-bind="opts">']),
    ("i18n-t の動的な引数は要対応",
     '<template><I18nT :[name]="k" /></template>\n', {}, ["<読めない形: i18n-t の動的な引数 :[name]>"]),
    ("動的な引数の式も読む",
     '<template><p :[t(\'guide.intro\')]="x" /></template>\n', {"guide.intro": "試合"}, []),
    ("動的なスロットの名前の式も読む",
     '<template><X><template #[t(\'guide.intro\')]="{ it }">{{ it }}</template></X></template>\n', {"guide.intro": "試合"}, []),
    ("一括の束縛の式は読む（i18n-t 以外）",
     '<template><p v-bind="{ title: t(\'guide.intro\') }" /></template>\n', {"guide.intro": "試合"}, []),
    ("式の要るディレクティブに式が無ければ要対応",
     '<template><p v-if /></template>\n', {}, ["<読めない形: v-if の式が無い>"]),
    ("読めない v-for は要対応",
     '<template><p v-for="x">{{ t(x) }}</p></template>\n', {}, ['<読めない形: v-for="x">', "${x}"]),
    ("HTML 以外のテンプレートは要対応",
     '<template lang="pug">p {{ t(\'guide.intro\') }}</template>\n', {}, ["<読めない形: テンプレートの lang=pug>"]),
    ("外部ファイルのテンプレート・スクリプトは要対応",
     '<template src="./x.html"></template>\n<script src="./x.ts"></script>\n', {},
     ["<読めない形: 外部ファイルの script src>", "<読めない形: 外部ファイルの template src>"]),
    ("式の無いイベント・v-else・v-cloak・v-once・式の無いスロットは読むものが無い",
     '<template><X><template #default><p v-if="a" @click.stop v-cloak v-once /><p v-else /></template></X></template>\n', {}, []),
    ("i18n-t の静的な keypath（1 語を含む）",
     '<template><i18n-t keypath="guide.intro" /><i18n-t keypath="empty" /></template>\n',
     {"guide.intro": "試合", "empty": "有料"}, []),
    # 6 回目は文字参照を復号せず未解決にした。7 回目の書き直しで、ビルドと同じ @vue/compiler-sfc が復号した値で確定する
    ("i18n-t の静的な keypath の文字参照はコンパイラが復号した値で照合する",
     '<template><i18n-t keypath="guide&#46;intro" /></template>\n', {"guide.intro": "試合"}, []),
    ("テンプレートの式の文字参照もコンパイラが復号した値で照合する",
     '<template><p>{{ t(\'guide&#46;intro\') }}</p></template>\n', {"guide.intro": "試合"}, []),
    ("P2-3 v-for のループ変数はテンプレートの外の同じ名前と別",
     '<script setup lang="ts">\nconst it = { k: \'guide.title\' }\n</script>\n'
     '<template><p v-for="it in rows" :key="it.id">{{ t(it.k) }}</p></template>\n',
     {}, ["${it.k}"]),
    ("スロットの引数はテンプレートの外の同じ名前と別",
     '<script setup lang="ts">\nconst it = { k: \'guide.title\' }\n</script>\n'
     '<template><X #default="{ it }">{{ t(it.k) }}</X></template>\n',
     {}, ["${it.k}"]),
    ("イベントの式の中の翻訳関数",
     '<template><button @click="msg = t(\'guide.intro\')" /></template>\n', {"guide.intro": "試合"}, []),
    ("i18n-t の束縛した keypath が解けなければ動的キー",
     '<template><i18n-t :keypath="props.k" /></template>\n',
     {}, ["${props.k}"]),
    ("P1 テンプレートの式の補間の中の翻訳関数",
     '<template><span>{{ `${t(\'guide.intro\')}` }}</span></template>\n',
     {"guide.intro": "試合"}, []),
    ("v-for の元が同じファイルの配列なら要素のプロパティを辿る",
     '<script setup lang="ts">\nconst items = [{ k: \'guide.intro\' }]\n</script>\n'
     '<template><p v-for="it in items" :key="it.k">{{ t(it.k) }}</p></template>\n',
     {"guide.intro": "試合"}, []),
    ("スロットの引数は辿らない",
     '<template><X #default="{ it }">{{ t(it.k) }}</X></template>\n',
     {}, ["${it.k}"]),
    ("テンプレートの式の中の翻訳関数",
     '<template><span :title="t(`gui${s}.intro`)">{{ $t(x.y) }}</span></template>\n',
     {"guide.intro": "試合"}, ["${x.y}"]),
]


REF_CASES = [
    # 数え合わせの参照の分類（ast/extract.mjs の refs）。(名前, 本文, 期待する {(種類, 名前): 件数})。
    # 種類は call（呼び出し。名前は元の関数）・alias（別名を作る。名前は別名）・value（値として使う）。
    # 書式の関数（d・n）はメッセージのキーを取らないので数えない。
    ("コメントと文字列の中は数えない",
     "const { t } = useI18n()\n// t('a.b')\n/* t('c') */ const s = \"t('x')\" + 't(y)'\n", {("alias", "t"): 1}),
    ("補間の中は数える（入れ子も）",
     "const { t, tm } = useI18n()\nconst v = `${t('a.b')} ${`${tm('c')}`}`\n",
     {("alias", "t"): 1, ("alias", "tm"): 1, ("call", "t"): 1, ("call", "tm"): 1}),
    ("メンバー・任意呼び出し・$t・型引数",
     "const i18n = useI18n()\ni18n.t('a'); useNuxtApp().$i18n.te('b'); $t('c'); i18n.tm?.('d'); useI18n().rt(x)\n",
     {("call", "t"): 2, ("call", "te"): 1, ("call", "tm"): 1, ("call", "rt"): 1}),
    ("任意呼び出し（関数そのもの）・型引数",
     "const { tm } = useI18n()\ntm?.('guide'); tm<string>('x')\n", {("alias", "tm"): 1, ("call", "tm"): 2}),
    ("別名は元の関数の名前で数え、別名を作る参照も数える",
     "const { tm: m, t: tr } = useI18n()\nm('a'); tr('b')\nconst msgs = m\nmsgs('c')\nconst te2 = useI18n().te\n",
     {("call", "tm"): 2, ("call", "t"): 1, ("alias", "m"): 1, ("alias", "tr"): 1, ("alias", "msgs"): 1,
      ("alias", "te2"): 1}),
    ("値としての参照（引数・戻り値・オブジェクトの値）",
     "const { t } = useI18n()\nconst i18n = useI18n()\nfoo(t)\nreturn { t }\nbar({ tr: t, i18n })\n",
     {("alias", "t"): 1, ("value", "t"): 3, ("value", "i18n"): 1}),
    ("書式の関数（キーを取らない）とプロパティ",
     "const { d, n, locale } = useI18n()\nd(date); n(1); locale.value\nconst i18n = useI18n()\ni18n.locale.value = 'ja'\n", {}),
    ("引数や入れ子の宣言で束縛し直した同じ名前は数えない・typeof は数えない",
     "const { t, rt } = useI18n()\nconst a = items.map((t) => t.id)\nconst b = xs.find(t => t.ok)\n"
     "function f() { const t = new Date(); return t.getTime() }\nconst c = rt(x as Parameters<typeof rt>[0])\nfoo(t)\n",
     {("alias", "t"): 1, ("alias", "rt"): 1, ("call", "rt"): 1, ("value", "t"): 1}),
    ("useI18n と無関係な同じ名前の変数は数えない（i18n のオブジェクトでない値の `.t` も記号で区別する）",
     "const t = 1\nfoo(t)\nconst x = { t: 2 }.t\n", {}),
    ("有無を確かめるだけの参照と代入の左辺は値として使わない",
     "let translate: Translate | undefined\nconst i18n = useI18n()\ntranslate = i18n.t\nif (!translate) f()\n"
     "if (translate) translate('a')\nconst ok = translate && translate('b')\n",
     {("alias", "translate"): 1, ("call", "t"): 2}),
    ("引数の無い呼び出し・展開の引数も呼び出しとして数える",
     "const { t } = useI18n()\nt(); t(...a)\n", {("alias", "t"): 1, ("call", "t"): 2}),
    ("添字で取り出した翻訳関数の呼び出し",
     "const i18n = useI18n()\ni18n['t']('a'); foo(i18n['te'])\n", {("call", "t"): 1, ("value", "i18n.te"): 1}),
    ("宣言の無い名前（テンプレートの $t）は名前で数える",
     "$t('a'); $tm('b'); foo($te)\n", {("call", "t"): 1, ("call", "tm"): 1, ("value", "$te"): 1}),
]


def extract_refs(sources):
    # ケースごとに別ファイルにして変数の束縛を分け、Node.js の起動は一度にまとめる。
    with tempfile.TemporaryDirectory() as tmp:
        files = []
        for rel, code in sources.items():
            path = os.path.join(tmp, rel)
            with open(path, "w", encoding="utf-8") as f:
                f.write(code)
            files.append((path, rel))
        return som.extract(files, {})["files"]


class WordsInTest(unittest.TestCase):
    """範囲外の語の照合（words_in）。語彙の取りこぼしの再発防止（陣 A4-7 T13）。"""

    def test_単独のファイルは範囲外の語(self):
        for text in ("既定の権限（スケジュール・ファイル・投稿の管理など）", "予定・ファイル・投稿の操作", "ファイル",
                     "ギャラリー・ファイル", "ドキュメントやファイルも一元管理"):
            with self.subTest(text=text):
                self.assertEqual(som.words_in(text), ["ファイル"])

    def test_添付などの範囲内のファイルは数えない(self):
        for text in ("添付ファイル", "閲覧できない添付ファイル", "画像ファイルを選択", "動画ファイルを選択", "ファイル添付・画像共有",
                     "ファイル名", "このファイル形式はサポートされていません", "ファイルサイズは5MB以下", "ログファイルが見つかりません",
                     "関連ファイル候補", "ファイルを選択", "行動プロファイル"):
            with self.subTest(text=text):
                self.assertEqual(som.words_in(text), [])

    def test_ファイル共有の複合語は単独のファイルを重ねて数えない(self):
        self.assertEqual(som.words_in("共有ファイルを添付"), ["共有ファイル"])
        self.assertEqual(som.words_in("ファイル共有とマイファイル"), ["ファイル共有", "マイファイル"])
        self.assertEqual(som.words_in("ファイル共有と、予定・ファイル"), ["ファイル共有", "ファイル"])

    def test_除外語に重なる範囲外の複合語は消さない(self):
        # Codex 検分 P2: 除外語を文字列から先に消すと、除外語に重なる範囲外の複合語まで消えていた。
        self.assertEqual(som.words_in("共有ファイルを選択"), ["共有ファイル"])
        self.assertEqual(som.words_in("共有ファイル名"), ["共有ファイル"])
        self.assertEqual(som.words_in("マイファイルを選択"), ["マイファイル"])

    def test_範囲内の語と範囲外の語が並ぶ(self):
        self.assertEqual(som.words_in("添付ファイルとファイル共有"), ["ファイル共有"])
        self.assertEqual(som.words_in("ファイル名と、予定・ファイル"), ["ファイル"])
        self.assertEqual(som.words_in("予約投稿と店舗の予約"), ["予約", "店舗"])

    def test_除外語に重なる範囲外の語の総当たり(self):
        # 範囲外の語 w と除外語 x が重なって並ぶ全ての形（w の末尾と x の先頭、x の末尾と w の先頭が共通する）で、
        # w が除外語に丸ごと含まれない限り w は数える。
        for w in som.WORDS:
            for x in som.WORD_EXCLUSIONS:
                for k in range(1, min(len(w), len(x))):
                    for text in ([w + x[k:]] if w.endswith(x[:k]) else []) + ([x + w[k:]] if x.endswith(w[:k]) else []):
                        if w in x:
                            continue
                        with self.subTest(word=w, exclusion=x, text=text):
                            self.assertIn(w, som.words_in(text))
            for x in som.WORD_EXCLUSIONS:
                if w in x:
                    continue
                with self.subTest(word=w, exclusion=x, joined=True):
                    self.assertIn(w, som.words_in(x + w))
                    self.assertIn(w, som.words_in(w + x))



class ReconcileRefsTest(unittest.TestCase):
    """数え合わせ: 翻訳関数への参照を、呼び出しの取り出しとは別の走査で数える。"""

    def test_参照の分類(self):
        sources = {f"case{i}.ts": code for i, (_, code, _) in enumerate(REF_CASES)}
        results = extract_refs(sources)
        self.assertEqual(results.keys(), sources.keys())
        for i, (name, _, want) in enumerate(REF_CASES):
            with self.subTest(name=name):
                got = results[f"case{i}.ts"]
                self.assertEqual(dict(collections.Counter((r["kind"], r["name"]) for r in got["refs"])), want)
                # 番人も同じ元の関数の別名として追えている（追えなければ台帳の行になる）
                self.assertEqual([r["name"] for r in got["refs"] if r["kind"] == "alias" and r["guard"] != r["canon"]], [])
                # 番人の取り出しは、数えた呼び出しの位置を全て含む
                calls = {c["pos"] for c in got["calls"]}
                self.assertEqual([r for r in got["refs"] if r["kind"] == "call" and r["pos"] not in calls], [])

    def test_テンプレートの参照(self):
        tpl = ('<template><!-- {{ t(\'z\') }} --><i18n-t keypath="a.b" /><i18n-t :keypath="k" />'
               '<p :title="t(\'c\')" title="t(\'not\')">{{ $t(`${t(\'d\')}`) }} t(\'text\') {{ $tm?.(\'e\') }}</p></template>\n')
        got = extract_refs({"x.vue": tpl})["x.vue"]
        self.assertEqual(dict(collections.Counter((r["kind"], r["name"]) for r in got["refs"])),
                         {("call", "keypath"): 2, ("call", "t"): 3, ("call", "tm"): 1})


class CollectionPathTest(FixtureBase):
    """鍵を集める経路ごとに「展開した」か「動的キーとして台帳へ送った」かのどちらかになる（黙って捨てない）。"""

    def run_case(self, body, want_text, want_dynamic):
        self.page(body)
        found = self.scan()
        text = {t: r["content"] for (k, t), r in found.items() if k == som.KIND_TEXT}
        dynamic = sorted(t[len(F) + 1:] for (k, t) in found if k == som.KIND_DYNAMIC and t.startswith(F + " "))
        self.assertEqual(text, want_text)
        self.assertEqual(dynamic, sorted(want_dynamic))

    def test_スクリプトの経路(self):
        for name, code, want_text, want_dynamic in COLLECTION_CASES:
            with self.subTest(name=name):
                self.run_case('<script setup lang="ts">\nconst { t, te, tm, rt } = useI18n()\n' + code + "</script>\n",
                              want_text, want_dynamic)

    def test_数え合わせ_番人が取りこぼした呼び出しは動的キーになる(self):
        self.page('<script setup lang="ts">\nconst { t } = useI18n()\nconst a = t(\'guide.title\')\nconst b = t(\'plain.ok\')\n</script>\n')
        # 穴が無ければ行は出ない
        self.assertEqual([t for (k, t) in self.scan() if k == som.KIND_DYNAMIC], [])
        found = som.scan(self.root, rules=self.rules, fault={"rel": F, "kind": "drop-last-call"})  # 番人の索引に穴を開ける
        rows = {t: r for (k, t), r in found.items() if k == som.KIND_DYNAMIC}
        self.assertEqual(list(rows), [F + " <数え合わせ t: 番人が取りこぼした呼び出し>"])
        self.assertEqual(rows[F + " <数え合わせ t: 番人が取りこぼした呼び出し>"]["count"], 1)

    def test_数え合わせ_番人の別名の解決を壊しても赤になる(self):
        self.page('<script setup lang="ts">\nconst { tm: messages } = useI18n()\nconst msgs = messages\nconst v = msgs(\'guide\')\n</script>\n')
        # 壊さなければ数え合わせの行は出ない
        self.assertEqual([t for (k, t) in self.scan() if k == som.KIND_DYNAMIC], [])
        found = som.scan(self.root, rules=self.rules, fault={"rel": F, "kind": "no-aliases"})
        rows = sorted(t for (k, t) in found if k == som.KIND_DYNAMIC)
        self.assertEqual(rows, [F + " <数え合わせ tm: 番人が取りこぼした呼び出し>",
                                F + " <数え合わせ 別名 messages: 番人が追えない>",
                                F + " <数え合わせ 別名 msgs: 番人が追えない>"])

    def test_数え合わせ_番人の呼び出しの取り出しを壊しても赤になる(self):
        self.page('<script setup lang="ts">\nconst { t } = useI18n()\nconst a = t?.(\'guide.title\')\n</script>\n'
                  '<template><i18n-t keypath="guide.intro" /></template>\n')
        self.assertEqual([t for (k, t) in self.scan() if k == som.KIND_DYNAMIC], [])
        found = som.scan(self.root, rules=self.rules, fault={"rel": F, "kind": "no-calls"})
        rows = sorted(t for (k, t) in found if k == som.KIND_DYNAMIC)
        self.assertEqual(rows, [F + " <数え合わせ keypath: 番人が取りこぼした呼び出し>",
                                F + " <数え合わせ t: 番人が取りこぼした呼び出し>"])

    def test_数え合わせ_文字列のプロパティ名の別名で番人の別名の解決を壊しても赤になる(self):
        self.page('<script setup lang="ts">\nconst { \'tm\': msgs } = useI18n()\nconst v = msgs(\'guide\')\n</script>\n')
        self.assertEqual([t for (k, t) in self.scan() if k == som.KIND_DYNAMIC], [])
        found = som.scan(self.root, rules=self.rules, fault={"rel": F, "kind": "no-aliases"})
        rows = sorted(t for (k, t) in found if k == som.KIND_DYNAMIC)
        self.assertEqual(rows, [F + " <数え合わせ tm: 番人が取りこぼした呼び出し>",
                                F + " <数え合わせ 別名 msgs: 番人が追えない>"])

    def test_数え合わせ_添字のメンバーで番人の取り出しを壊しても赤になる(self):
        self.page('<script setup lang="ts">\nconst i18n = useI18n()\nconst v = i18n[\'t\'](\'guide.title\')\n</script>\n')
        self.assertEqual([t for (k, t) in self.scan() if k == som.KIND_DYNAMIC], [])
        found = som.scan(self.root, rules=self.rules, fault={"rel": F, "kind": "no-calls"})
        rows = sorted(t for (k, t) in found if k == som.KIND_DYNAMIC)
        self.assertEqual(rows, [F + " <数え合わせ t: 番人が取りこぼした呼び出し>"])

    def test_数え合わせ_値として渡す参照は要対応の行になる(self):
        self.page('<script setup lang="ts">\nconst { t } = useI18n()\nconst v = resolve({ t }, code)\n</script>\n')
        found = self.scan()
        key = (som.KIND_DYNAMIC, F + " <数え合わせ 参照 t: 値として使う>")
        self.assertIn(key, found)
        self.assertTrue(som.default_reason(*key).startswith("要対応"))

    def test_普通のscriptの経路(self):
        for name, code, want_text, want_dynamic in MODULE_CASES:
            with self.subTest(name=name):
                self.run_case('<script lang="ts">\n' + code + "</script>\n", want_text, want_dynamic)

    def test_包みの経路(self):
        for name, code, want_text, want_dynamic in WRAPPER_CASES:
            with self.subTest(name=name):
                self.run_case('<script setup lang="ts">\n' + code + "</script>\n", want_text, want_dynamic)

    def test_テンプレートの経路(self):
        for name, body, want_text, want_dynamic in TEMPLATE_CASES:
            with self.subTest(name=name):
                self.run_case(body, want_text, want_dynamic)


class DependencyPinTest(unittest.TestCase):
    """構文解析の依存（ast/）の版が frontend/package-lock.json と同じか（ast/check_versions.mjs）。"""
    CHECK = os.path.join(som.AST_DIR, "check_versions.mjs")

    def run_check(self, ast_spec, ast_lock, front, extra=None):
        with tempfile.TemporaryDirectory() as root:
            deps = {"typescript": ast_spec[0], "@vue/compiler-sfc": ast_spec[1], **(extra or {})}
            files = {
                "docs/features/early_release/scripts/ast/package.json": {"dependencies": deps},
                "docs/features/early_release/scripts/ast/package-lock.json": {"packages": {
                    "": {"dependencies": deps},
                    "node_modules/typescript": {"version": ast_lock[0]},
                    "node_modules/@vue/compiler-sfc": {"version": ast_lock[1]}}},
                "frontend/package-lock.json": {"packages": {
                    "node_modules/typescript": {"version": front[0]},
                    "node_modules/@vue/compiler-sfc": {"version": front[1]}}},
            }
            build(root, {k: json.dumps(v) for k, v in files.items()})
            return subprocess.run(["node", self.CHECK, root], capture_output=True, text=True).returncode

    def test_frontend_と同じ版なら緑(self):
        self.assertEqual(self.run_check(("5.9.3", "3.5.43"), ("5.9.3", "3.5.43"), ("5.9.3", "3.5.43")), 0)

    def test_frontend_の版が上がって追従していなければ赤(self):
        self.assertEqual(self.run_check(("5.9.3", "3.5.43"), ("5.9.3", "3.5.43"), ("5.9.4", "3.5.43")), 1)

    def test_lockfile_が_package_json_と食い違えば赤(self):
        self.assertEqual(self.run_check(("5.9.3", "3.5.43"), ("5.9.3", "3.5.44"), ("5.9.3", "3.5.43")), 1)

    def test_範囲指定は赤(self):
        self.assertEqual(self.run_check(("^5.9.3", "3.5.43"), ("5.9.3", "3.5.43"), ("5.9.3", "3.5.43")), 1)

    def test_依存を足せば赤(self):
        self.assertEqual(self.run_check(("5.9.3", "3.5.43"), ("5.9.3", "3.5.43"), ("5.9.3", "3.5.43"), {"left-pad": "1.3.0"}), 1)

    def test_リポジトリの依存は_frontend_と同じ版(self):
        proc = subprocess.run(["node", self.CHECK, som.ROOT], capture_output=True, text=True)
        self.assertEqual(proc.returncode, 0, proc.stderr)


class RepositoryLedgerTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.found = som.scan(som.ROOT)  # 実リポジトリの走査は 1 回だけ

    def test_凍結台帳が現在の言及と完全一致する(self):
        found = self.found
        new, stale = som.check(found, som.read_ledger(som.LEDGER))
        msg = ("scope-out-mentions.tsv が現在の言及と一致しない。範囲外の語は閉鎖中に出さないこと（_closed 版・出し分け）。"
               "直した行は台帳から消すこと（再生成: " + som.REGEN + "）\n")
        self.assertEqual((new, stale), ([], []), msg + "\n".join(som.describe(new, stale)))

    def test_展開規則の表は全て使われている(self):
        found = self.found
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
