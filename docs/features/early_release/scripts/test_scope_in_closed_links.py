#!/usr/bin/env python3
"""範囲内ページの閉鎖先リンク番人（scope_in_closed_links.py）の単体テストと、凍結台帳の整合検査
（戦役 CMP-261201-2347、陣 A4-2 / AC-6）。

実行（リポジトリルートで。unittest でも pytest でも走る）:
    python3 -m unittest discover -s docs/features/early_release/scripts -p 'test_scope_in_closed_links.py' -v
    python3 -m pytest -q docs/features/early_release/scripts/test_scope_in_closed_links.py

PR 軽量検査（.github/workflows/pr-light-checks.yml）で走る。範囲内ページから辿れる部品に閉鎖先への直書きリンクを
足すと赤（凍結台帳に無い）、直したのに台帳から行を消さないと赤（陳腐化）。
"""
import os
import sys
import tempfile
import textwrap
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import scope_in_closed_links as scl  # noqa: E402

CLOSED_TS = """export const EXTENDED_SCOPE_CLOSED_ROUTES = [
  '/billing/plans',
  '/my/files',
  '/pricing',
  '/teams/*/shifts',
  '/teams/*/payments',
  '/villages',
  '/villages/*',
] as const
"""

WIDGETS_TS = """import { defineAsyncComponent, type Component } from 'vue'
export const EXTENDED_SCOPE_WIDGET_COMPONENTS: Readonly<Record<string, Component>> = {
  'village-lobby-digest': defineAsyncComponent(() => import('~/components/widgets/WidgetVillageLobbyDigest.vue')),
}
"""

SCOPE_IN = """# fixture
/my                 # rule: x
/teams/*            # rule: x
"""

BASE_FILES = {
    "frontend/app/constants/extendedScopeRoutes.generated.ts": CLOSED_TS,
    "frontend/app/utils/extendedScopeWidgets.ts": WIDGETS_TS,
    "docs/features/early_release/scope-in-routes.txt": SCOPE_IN,
    "frontend/app/app.vue": "<template><NuxtLayout><NuxtPage /></NuxtLayout></template>\n",
    "frontend/app/error.vue": "<template><NuxtLink to=\"/\">top</NuxtLink></template>\n",
    "frontend/app/layouts/default.vue": "<template><div><slot /></div></template>\n",
    # 範囲内ページ（/my）。共通部品・部品表・閉鎖されていない先だけを使う
    "frontend/app/pages/my/index.vue": textwrap.dedent("""\
        <script setup lang="ts">
        const { isRouteAvailable, filterAvailable } = useRouteAvailability()
        const cards = filterAvailable([
          { to: '/my/files', label: 'files' },
        ])
        const shortcuts = [{ to: '/billing/plans' }]
        const visibleShortcuts = computed(() => shortcuts.filter((s) => isRouteAvailable(s.to)))
        </script>
        <template>
          <div>
            <GuardedLink to="/villages">villages</GuardedLink>
            <GuardedLink :to="`/teams/${slug}/shifts`">shifts</GuardedLink>
            <NuxtLink to="/my/projects">projects</NuxtLink>
            <NuxtLink v-if="isRouteAvailable('/my/files')" to="/my/files">files</NuxtLink>
            <MyCard />
          </div>
        </template>
        """),
    "frontend/app/components/my/MyCard.vue": "<template><NuxtLink to=\"/my/join-requests\">x</NuxtLink></template>\n",
    # 部品表に載る部品（遅延読み込みで描画。閉鎖中は BE のウィジェット一覧に載らない）
    "frontend/app/components/widgets/WidgetVillageLobbyDigest.vue":
        "<template><NuxtLink to=\"/villages\">lobby</NuxtLink></template>\n",
    # 範囲外ページ（起点にならない）
    "frontend/app/pages/villages/index.vue": "<template><NuxtLink to=\"/villages/abc\">v</NuxtLink></template>\n",
}

LEDGER_HEADER = "# fixture\nファイル\tリテラル\t件数\t理由\n"


def build(root, files):
    for rel, text in files.items():
        p = os.path.join(root, rel)
        os.makedirs(os.path.dirname(p), exist_ok=True)
        with open(p, "w", encoding="utf-8") as f:
            f.write(text)


class FixtureTest(unittest.TestCase):
    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.root = self._tmp.name
        build(self.root, BASE_FILES)
        self.ledger = os.path.join(self.root, "ledger.tsv")
        with open(self.ledger, "w", encoding="utf-8") as f:
            f.write(LEDGER_HEADER)

    def tearDown(self):
        self._tmp.cleanup()

    def scan(self):
        return scl.scan(self.root)

    def check(self):
        return scl.check(self.scan(), scl.read_ledger(self.ledger))

    def test_共通部品経由と閉鎖されていない先は違反にならず_台帳空で緑(self):
        self.assertEqual(self.scan(), [])
        self.assertEqual(self.check(), ([], []))

    def test_GuardedLink_経由は違反にならない(self):
        literals = [v["literal"] for v in self.scan()]
        self.assertNotIn("/villages", literals)
        self.assertNotIn("/teams/${slug}/shifts", literals)

    def test_部品表のウィジェットは除外する_範囲内ページから静的に参照されても(self):
        build(self.root, {"frontend/app/components/my/MyCard.vue":
                          "<template><div><WidgetVillageLobbyDigest /></div></template>\n"})
        self.assertEqual(self.scan(), [])

    def test_未登録の閉鎖先リテラルを1本足すと赤(self):
        build(self.root, {"frontend/app/components/my/MyCard.vue":
                          "<template><NuxtLink to=\"/teams/x/payments\">x</NuxtLink></template>\n"})
        found = self.scan()
        self.assertEqual([(v["file"], v["line"], v["literal"]) for v in found],
                         [("components/my/MyCard.vue", 1, "/teams/x/payments")])
        new, stale = self.check()
        self.assertEqual(len(new), 1)
        self.assertEqual(stale, [])

    def test_台帳に載せれば緑_同じリテラルをもう1本足すと件数差で赤(self):
        build(self.root, {"frontend/app/components/my/MyCard.vue":
                          "<template><NuxtLink to=\"/villages\">x</NuxtLink></template>\n"})
        scl.write_ledger(self.ledger, self.scan(), scl.read_ledger(self.ledger))
        self.assertEqual(self.check(), ([], []))
        build(self.root, {"frontend/app/components/my/MyCard.vue":
                          "<template><div><NuxtLink to=\"/villages\">x</NuxtLink>\n"
                          "<NuxtLink to=\"/villages\">y</NuxtLink></div></template>\n"})
        new, stale = self.check()
        self.assertEqual(len(new), 1)

    def test_台帳の陳腐化で赤(self):
        with open(self.ledger, "a", encoding="utf-8") as f:
            f.write("components/my/MyCard.vue\t/villages\t1\t直した\n")
        new, stale = self.check()
        self.assertEqual(new, [])
        self.assertEqual(len(stale), 1)

    def test_スクリプトとオブジェクトの各書き方を拾う(self):
        build(self.root, {"frontend/app/components/my/MyCard.vue": textwrap.dedent("""\
            <script setup lang="ts">
            const router = useRouter()
            const base = computed(() => `/teams/${route.params.slug}`)
            const items = [{ label: 'a', to: '/villages' }, { path: '/billing/plans' }]
            function go() {
              navigateTo('/my/files')
              router.push(`${base.value}/shifts`)
            }
            </script>
            <template>
              <div>
                <NuxtLink :to="`${base}/payments`">p</NuxtLink>
                <a href="/billing/plans">b</a>
                <Button @click="navigateTo(flag ? '/my/projects' : '/villages/x')" />
              </div>
            </template>
            """)})
        got = sorted((v["line"], v["literal"]) for v in self.scan())
        self.assertEqual(got, [
            (4, "/billing/plans"),
            (4, "/villages"),
            (6, "/my/files"),
            (7, "${base.value}/shifts"),
            (12, "${base}/payments"),
            (13, "/billing/plans"),
            (14, "/villages/x"),
        ])

    def test_到達する_composable_のデータ駆動導線も拾う_自動importと静的import(self):
        build(self.root, {
            "frontend/app/components/my/MyCard.vue": textwrap.dedent("""\
                <script setup lang="ts">
                import { extraLinks } from '~/constants/extraLinks'
                const groups = useNavGroups()
                </script>
                <template><div /></template>
                """),
            "frontend/app/composables/useNavGroups.ts":
                "export function useNavGroups() {\n  return [{ path: '/villages' }, { path: '/my/projects' }]\n}\n",
            "frontend/app/constants/extraLinks.ts": "export const extraLinks = [{ to: '/billing/plans' }]\n",
            "frontend/app/composables/useUnused.ts": "export function useUnused() { return [{ to: '/villages' }] }\n",
        })
        got = sorted((v["file"], v["line"], v["literal"]) for v in self.scan())
        self.assertEqual(got, [("composables/useNavGroups.ts", 2, "/villages"),
                               ("constants/extraLinks.ts", 1, "/billing/plans")])

    def test_変数に束縛してから導線に渡すものと_link_to_back_to_属性と_to_への代入も拾う(self):
        build(self.root, {"frontend/app/components/my/MyCard.vue": textwrap.dedent("""\
            <script setup lang="ts">
            const pricingCtaTo = '/pricing'
            const planUrl = computed(() => `/billing/plans?scope=${props.scopeType}`)
            const route2 = computed(() => {
              return flag.value ? `/teams/${props.slug}/payments` : `/teams/${props.slug}/admin`
            })
            const notLink = '/villages'
            const badge = computed(() => {
              let to: string | null = null
              to = `/villages/${id}`
              return { to }
            })
            function go() { navigateTo(route2.value) }
            useHead({ title: notLink })
            </script>
            <template>
              <div>
                <NuxtLink :to="pricingCtaTo">p</NuxtLink>
                <NuxtLink :to="planUrl">b</NuxtLink>
                <PageHeader back-to="/my/files" />
                <SummaryCard link-to="/billing/plans" />
                <GuardedLink :to="notLink">guarded</GuardedLink>
              </div>
            </template>
            """)})
        got = sorted((v["line"], v["literal"]) for v in self.scan())
        self.assertEqual(got, [
            (2, "/pricing"),
            (3, "/billing/plans?scope=${props.scopeType}"),
            (5, "/teams/${props.slug}/payments"),
            (10, "/villages/${id}"),
            (20, "/my/files"),
            (21, "/billing/plans"),
        ])

    def test_範囲外ページと到達しない部品は起点にならない(self):
        build(self.root, {"frontend/app/components/other/Unused.vue":
                          "<template><NuxtLink to=\"/villages\">x</NuxtLink></template>\n"})
        self.assertEqual(self.scan(), [])

    def test_サイドバー定義の項目は出口で判定するので違反にしない(self):
        build(self.root, {"frontend/app/components/my/MyCard.vue": textwrap.dedent("""\
            <script setup lang="ts">
            const categories = [{ items: [{ path: 'shifts' }, { absolutePath: '/villages' }] }]
            </script>
            <template><BaseSidebar :categories="categories" /></template>
            """)})
        self.assertEqual(self.scan(), [])

    def test_照合はセグメント単位の前置きで大文字小文字を区別しない(self):
        closed = scl.parse_closed_routes(CLOSED_TS)
        self.assertEqual(scl.match_closed("/Villages", closed), "/villages")
        self.assertEqual(scl.match_closed("/villages/abc/lobby?x=1", closed), "/villages/*")
        self.assertEqual(scl.match_closed("/teams/\x00slug\x01/shifts/", closed), "/teams/*/shifts")
        self.assertIsNone(scl.match_closed("/villagesx", closed))
        self.assertIsNone(scl.match_closed("/teams/x/\x00tab\x01", closed))
        self.assertIsNone(scl.match_closed("/my", closed))


class RepositoryLedgerTest(unittest.TestCase):
    def test_凍結台帳が現在の違反と完全一致する(self):
        new, stale = scl.check(scl.scan(scl.ROOT), scl.read_ledger(scl.LEDGER))
        msg = ("scope-in-closed-links.tsv が現在の違反と一致しない。新規の直書きは GuardedLink / isRouteAvailable を通すこと。"
               "直した行は台帳から消すこと（再生成: " + scl.REGEN + "）\n")
        self.assertEqual((new, stale), ([], []), msg + "\n".join(scl.describe(new, stale)))


if __name__ == "__main__":
    unittest.main()
