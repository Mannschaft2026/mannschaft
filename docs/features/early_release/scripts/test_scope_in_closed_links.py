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
        # 位置を問わず数える（保守側）ので、導線に渡していない notLink（7 行目）も数える。GuardedLink の属性は数えない
        self.assertEqual(got, [
            (2, "/pricing"),
            (3, "/billing/plans?scope=${props.scopeType}"),
            (5, "/teams/${props.slug}/payments"),
            (7, "/villages"),
            (10, "/villages/${id}"),
            (20, "/my/files"),
            (21, "/billing/plans"),
        ])

    def test_範囲外ページと到達しない部品は起点にならない(self):
        build(self.root, {"frontend/app/components/other/Unused.vue":
                          "<template><NuxtLink to=\"/villages\">x</NuxtLink></template>\n"})
        self.assertEqual(self.scan(), [])

    SIDEBAR_DEF = textwrap.dedent("""\
        <script setup lang="ts">
        const categories = [{ items: [{ path: 'shifts' }, { absolutePath: '/villages' }] }]
        </script>
        <template><BaseSidebar :categories="categories" /></template>
        """)

    def test_サイドバー定義の項目は_BaseSidebar_が_isRouteAvailable_を通すときだけ違反にしない(self):
        build(self.root, {"frontend/app/components/my/MyCard.vue": self.SIDEBAR_DEF,
                          "frontend/app/components/BaseSidebar.vue": textwrap.dedent("""\
                              <script setup lang="ts">
                              const { isRouteAvailable } = useRouteAvailability()
                              function isItemVisible(item) { return isRouteAvailable(itemLinkTo(item)) }
                              </script>
                              <template><nav /></template>
                              """)})
        self.assertEqual(self.scan(), [])

    def test_サイドバー定義の項目は_BaseSidebar_が出口で判定しない間は違反(self):
        build(self.root, {"frontend/app/components/my/MyCard.vue": self.SIDEBAR_DEF,
                          "frontend/app/components/BaseSidebar.vue": "<template><nav /></template>\n"})
        self.assertEqual([(v["line"], v["literal"]) for v in self.scan()], [(2, "/villages")])

    def test_位置を問わず閉鎖先リテラルを拾う_対応表の値と基底パスの別名(self):
        build(self.root, {"frontend/app/components/my/MyCard.vue": textwrap.dedent("""\
            <script setup lang="ts">
            const basePath = computed(() => {
              return props.scopeType === 'team' ? `/teams/${props.scopeId}` : `/organizations/${props.scopeId}`
            })
            function linkTo(key: string): string | undefined {
              const personal: Record<string, string> = { todos: '/todos', corkboard: '/my/files' }
              if (props.scopeType === 'personal') return personal[key]
              const base = basePath.value!
              const scoped: Record<string, string> = { schedule: `${base}/schedule`, pay: `${base}/payments` }
              return scoped[key]
            }
            </script>
            <template><NuxtLink :to="linkTo(w.key)">x</NuxtLink></template>
            """)})
        self.assertEqual(sorted((v["line"], v["literal"]) for v in self.scan()),
                         [(6, "/my/files"), (9, "${base}/payments")])

    def test_拾う書き方の拡張_連結_別名router_window_open_url_キー_自ドメイン絶対URL(self):
        build(self.root, {"frontend/app/components/my/MyCard.vue": textwrap.dedent("""\
            <script setup lang="ts">
            const r = useRouter()
            function a() { r.push('/villages') }
            function b() { window.open('/billing/plans', '_blank') }
            const links = [{ url: '/pricing' }, { link: 'https://mannschaft.app/my/files' }]
            const share = `${window.location.origin}/villages/abc`
            </script>
            <template>
              <NuxtLink :to="'/teams/' + source.teamSlug + '/payments'">p</NuxtLink>
            </template>
            """)})
        self.assertEqual(sorted((v["line"], v["literal"]) for v in self.scan()), [
            (3, "/villages"),
            (4, "/billing/plans"),
            (5, "/pricing"),
            (5, "https://mannschaft.app/my/files"),
            (6, "${window.location.origin}/villages/abc"),
            (9, "/teams/${source.teamSlug}/payments"),
        ])

    def test_ガードの型_祖先のvif_computed_if_早期return_は同じ閉鎖パターンなら違反にしない(self):
        build(self.root, {"frontend/app/components/my/MyCard.vue": textwrap.dedent("""\
            <script setup lang="ts">
            const { isRouteAvailable } = useRouteAvailability()
            const canPricing = computed(() => isRouteAvailable('/pricing'))
            function a() {
              if (isRouteAvailable('/villages/abc')) navigateTo('/villages/abc')
            }
            function b() {
              if (!isRouteAvailable('/billing/plans')) return
              navigateTo('/billing/plans')
            }
            function c() {
              if (canPricing.value) {
                navigateTo('/pricing')
              }
            }
            </script>
            <template>
              <section v-if="isRouteAvailable(`/teams/${slug}/payments`)">
                <div><NuxtLink :to="`/teams/${slug}/payments`">p</NuxtLink></div>
              </section>
              <NuxtLink v-if="canPricing" to="/pricing">x</NuxtLink>
            </template>
            """)})
        self.assertEqual(self.scan(), [])

    def test_ガードの引数と別の閉鎖パターンの導線は除外しない(self):
        build(self.root, {"frontend/app/components/my/MyCard.vue": textwrap.dedent("""\
            <script setup lang="ts">
            const { isRouteAvailable } = useRouteAvailability()
            const canPricing = computed(() => isRouteAvailable('/pricing'))
            function a() {
              if (isRouteAvailable('/villages')) navigateTo('/my/files')
            }
            function b() {
              if (!isRouteAvailable('/pricing')) return
              navigateTo('/billing/plans')
            }
            </script>
            <template>
              <section v-if="isRouteAvailable('/pricing')">
                <NuxtLink to="/villages">v</NuxtLink>
              </section>
              <NuxtLink v-if="isRouteAvailable('/teams')" to="/pricing">x</NuxtLink>
              <NuxtLink v-if="canPricing" to="/my/files">y</NuxtLink>
              <NuxtLink v-if="!isRouteAvailable('/villages')" to="/villages">z</NuxtLink>
            </template>
            """)})
        self.assertEqual(sorted((v["line"], v["literal"]) for v in self.scan()), [
            (5, "/my/files"),
            (9, "/billing/plans"),
            (14, "/villages"),
            (16, "/pricing"),
            (17, "/my/files"),
            (18, "/villages"),
        ])

    def test_台帳の増加禁止_基点より行や件数が増えたら赤_基点に台帳が無ければ比べない(self):
        base = {("a.vue", "/x"): (2, "r"), ("b.vue", "/y"): (1, "r")}
        self.assertEqual(scl.increases(base, {("a.vue", "/x"): (1, "r")}), [])
        self.assertEqual(scl.increases(base, {("a.vue", "/x"): (3, "r")}), [("a.vue", "/x", 3, 2)])
        self.assertEqual(scl.increases(base, {("c.vue", "/z"): (1, "r")}), [("c.vue", "/z", 1, 0)])
        self.assertEqual(scl.increases(None, {("c.vue", "/z"): (1, "r")}), [])
        self.assertEqual(scl.parse_ledger(LEDGER_HEADER + "a.vue\t/x\t2\tr\n"), {("a.vue", "/x"): (2, "r")})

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

    def test_チャットのSTOMP宛先は誤検出として台帳に載せない(self):
        # STOMP の宛先（/topic/... /app/...）は画面遷移ではない。`/villages/...` だけの基底文字列にすると誤検出になるので、
        # 宛先は完全な文字列で書く（陣 A4-5 T8・AC-1i）。誤検出を台帳で吸収する形に戻さない。
        files = {f for f, _ in scl.read_ledger(scl.LEDGER)}
        self.assertNotIn("composables/chat/useChatWebSocket.ts", files)
        src = open(os.path.join(scl.deps.FE, "composables/chat/useChatWebSocket.ts"), encoding="utf-8").read()
        self.assertNotIn("const base = `/villages/", src)


if __name__ == "__main__":
    unittest.main()
