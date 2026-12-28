#!/usr/bin/env python3
"""範囲内画面が叩く API の正本（scope-in-screen-apis.tsv）の陳腐化検出（戦役 CMP-261201-2347、陣 A3-0）。

閉鎖中の範囲内 API 巡回 IT（ExtendedScopeInScopePatrolIT）は、コミット済みの TSV を入力に読む。FE の画面や
composable、BE の Controller を変えたのに TSV を再生成し忘れると、巡回は古い入力で緑のまま新しい依存を見逃す。
ここで「抽出スクリプトの出力 == コミット済み TSV」を比べ、再生成漏れを赤にする（必須チェック Compile & Test の同居 step `screen_api_list`（.github/workflows/backend-ci.yml の detect ジョブ）で実行）。

    python3 -m unittest discover -s docs/features/early_release/scripts -p 'test_screen_api_deps.py' -v
"""
import ntpath
import os
import sys
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import extract_screen_api_deps as deps  # noqa: E402

TSV = os.path.join(deps.ROOT, "docs/features/early_release/scope-in-screen-apis.tsv")
REGEN = "python3 docs/features/early_release/scripts/extract_screen_api_deps.py --tsv --out docs/features/early_release/scope-in-screen-apis.tsv"


class ScreenApiDepsTsvTest(unittest.TestCase):
    def test_正本が抽出結果と一致する_画面やControllerの変更での再生成漏れ(self):
        generated = deps.emit_tsv(analyzed())
        with open(TSV, encoding="utf-8") as f:
            committed = f.read()
        if generated != committed:
            gen_lines, com_lines = set(generated.splitlines()), set(committed.splitlines())
            added = sorted(gen_lines - com_lines)[:20]
            removed = sorted(com_lines - gen_lines)[:20]
            self.fail("scope-in-screen-apis.tsv が抽出結果と一致しない。再生成すること: " + REGEN
                      + "\n抽出にだけある行（先頭20）:\n" + "\n".join(added)
                      + "\nTSV にだけある行（先頭20）:\n" + "\n".join(removed))

    def test_先頭の変数は同じファイルの三項束縛で展開し_別パッケージの同形パスを拾わない(self):
        class _Src:  # narrow_first_var が使うのは text だけ
            text = ("const base = props.scopeType === 'team' ? 'teams' : 'organizations'\n"
                    "async function a() { const base = props.scopeType === 'team' ? 'teams' : 'organizations' }\n")

        v = "/api/v1/\x00base\x01/\x00id\x01/members"
        self.assertEqual(deps.narrow_first_var(v, _Src),
                         ["/api/v1/teams/\x00id\x01/members", "/api/v1/organizations/\x00id\x01/members"])
        # 束縛が見つからない・食い違う場合は展開しない（取りこぼしより過大検出の側に倒す）
        _Src.text = "const base = x ? 'a' : 'b'\nconst base = y ? 'c' : 'd'\n"
        self.assertEqual(deps.narrow_first_var(v, _Src), [v])
        _Src.text = ""
        self.assertEqual(deps.narrow_first_var(v, _Src), [v])
        # 三項式でない同名の束縛が混ざるときは展開しない（過大検出の側に倒す）
        _Src.text = ("const base = props.scopeType === 'team' ? 'teams' : 'organizations'\n"
                     "function f() { const base = props.base }\n")
        self.assertEqual(deps.narrow_first_var(v, _Src), [v])

    def test_範囲外ウィジェットの部品表は範囲内画面から静的に到達しない(self):
        """陣 A3-3: 部品表の部品は BE のウィジェット一覧に載ったときだけ遅延読み込みで描画する。範囲内画面から
        タグ・静的 import で届くと、閉鎖中も読み込まれて範囲外 API を叩き得る（上の表から黙って消えるだけになる）。"""
        gated = analyzed()["gated"]
        self.assertGreater(len(gated), 0, "部品表が読めない: " + deps.GATED_WIDGET_REGISTRY)
        reached = [g["comp"] for g in gated if g["static"]]
        self.assertEqual(reached, [], "範囲内画面から静的に到達する部品表の部品")
        # 部品表の部品は実際に範囲外 API を叩く（部品表が飾りでないこと）
        self.assertTrue(any(g["out"] for g in gated))

    def test_管理者レンズの範囲外単品APIは範囲内画面から静的に到達せず部品からだけ届く(self):
        """陣 A3-3: 管理者レンズの支払・通報・予約サマリ・予算の単品 API は閉鎖中 403 FEATURE_GATE_001。範囲内画面から
        静的に届くと巡回 IT が範囲内の API の閉鎖 403 として観測する。部品表経由でだけ届くこと（抽出が辿れていること）を確かめる。"""
        d = analyzed()
        gated_only = {p for g in d["gated"] for (_, p) in g["only"]}
        for path in ("/api/v1/dashboard/organization/{orgSlug}/admin-payment-summary",
                     "/api/v1/dashboard/team/{teamSlug}/admin-report-stats",
                     "/api/v1/dashboard/organization/{orgSlug}/admin-report-stats",
                     "/api/v1/dashboard/team/{teamSlug}/admin-reservation-summary",
                     "/api/v1/dashboard/team/{teamSlug}/admin-budget-summary",
                     "/api/v1/dashboard/organization/{orgSlug}/admin-budget-summary"):
            self.assertNotIn(("GET", path), d["api"], "範囲内画面から静的に届く: " + path)
            self.assertIn(path, gated_only, "部品表の部品から辿れない（抽出の盲点）: " + path)
        # 範囲内のレンズ API（メンバー統計・業務アラート）は範囲内画面から辿れる
        for path in ("/api/v1/dashboard/team/{teamSlug}/admin-member-stats",
                     "/api/v1/dashboard/organization/{orgSlug}/admin-business-alert"):
            self.assertIn(("GET", path), d["api"], "範囲内画面から辿れない（抽出の盲点）: " + path)

    def test_プロフィールは範囲内だが通報APIは閉鎖中に読み込まない部品に限る(self):
        d = analyzed()
        self.assertIn(("GET", "/api/v1/public/users/{userId}"), d["api"])
        operations = {
            ("GET", "/api/v1/person-reports/eligible-scopes"),
            ("POST", "/api/v1/person-reports"),
            ("POST", "/api/v1/person-reports/platform"),
        }
        self.assertTrue(operations.isdisjoint(d["api"]), "閉鎖中の巡回に人への通報APIが含まれる")
        dialog = next(g for g in d["gated"] if g["key"] == "person-report-dialog")
        self.assertFalse(dialog["static"])
        self.assertTrue(operations.issubset(dialog["out"]))

    def test_パス途中の三項束縛を候補ごとに展開できる(self):
        class Fake:
            pass
        src = Fake()
        text = ("async function f(scopeType, slug) {\n"
                "  const base = scopeType === 'TEAM' ? `team/${slug}` : `organization/${slug}`\n"
                "  return api(`/api/v1/dashboard/${base}/admin-x`)\n"
                "}\n")
        src.masked, src.lits = deps.lex(text)
        src.fns = deps.functions(src.masked)
        src.owner_of = lambda pos: deps.Src.owner_of(src, pos)
        alts = deps.alt_bindings(src)
        lit = next(v for (_, _, v) in src.lits if "/api/v1" in v)
        got = sorted(deps.normalize(c) for c in deps.expand_inner(lit, "f", alts))
        self.assertEqual(got, [("api", "v1", "dashboard", "organization", "\x00", "admin-x"),
                               ("api", "v1", "dashboard", "team", "\x00", "admin-x")])

    def test_引数の型にセミコロン区切りのオブジェクト型がある関数も関数として切り出す(self):
        # `params?: { page?: number; size?: number }` の `;` で関数の切り出しを打ち切ると、本体の API 呼び出しが
        # 外側の composable 関数に帰属し、その composable を使う全画面から届くと過大に数えていた（陣 A4-2 T5）。
        text = ("export function useX() {\n"
                "  async function getSupporters(slug: string, params?: { page?: number; size?: number }) {\n"
                "    return api(`/api/v1/teams/${slug}/supporters`)\n"
                "  }\n"
                "  return { getSupporters }\n"
                "}\n")
        masked, lits = deps.lex(text)
        fns = deps.functions(masked)
        self.assertIn("getSupporters", [n for n, _, _ in fns])

        class Fake:
            pass
        src = Fake()
        src.fns = fns
        pos = next(st for (st, _, v) in lits if "/api/v1" in v)
        self.assertEqual(deps.Src.owner_of(src, pos), "getSupporters")

    def test_式本体の矢印関数は式の終わりで切り出し_後ろの関数を巻き込まない(self):
        # `const f = (e) => expr` の本体は depth 0 の改行で終わる。後ろの `{` まで走査すると、無関係な範囲
        # （下の関数の API 呼び出し）まで f の本体に含めてしまう（陣 A4-2 T5 検分）。
        text = ("const dateOf = (dt: string) => dt.split('T')[0] ?? ''\n"
                "const isMultiDay = (e: Item) => dateOf(e.startAt) !== dateOf(e.endAt)\n"
                "const load = (id: string) => api(\n"
                "  `/api/v1/x/${id}`,\n"
                ")\n"
                "const o = {\n"
                "  mine: (c?: string) =>\n"
                "    api(`/api/v1/z/me${c}`),\n"
                "}\n"
                "if (ready) {\n"
                "  api(`/api/v1/y`)\n"
                "}\n")
        masked, lits = deps.lex(text)
        fns = {n: (s, e) for n, s, e in deps.functions(masked)}
        self.assertEqual(text[fns["isMultiDay"][0]:fns["isMultiDay"][1]].count("\n"), 0)
        self.assertNotIn("api(", text[fns["isMultiDay"][0]:fns["isMultiDay"][1]])

        class Fake:
            pass
        src = Fake()
        src.fns = list(deps.functions(masked))
        owners = {v.split("/")[3]: deps.Src.owner_of(src, st) for (st, _, v) in lits if "/api/v1" in v}
        # 複数行にわたる式本体（括弧の中の改行）・次の行から始まる式本体は最後まで含める。式の外の呼び出しはどの関数にも属さない。
        self.assertEqual(owners, {"x": "load", "z": "mine", "y": None})

    def test_部品表の書式を読める(self):
        sample = ("  'recruitment-feed': defineAsyncComponent(() => import('~/components/widgets/WidgetRecruitmentFeed.vue')),\n"
                  "  favorites: defineAsyncComponent(() => import('~/components/widgets/WidgetFavorites.vue')),\n")
        self.assertEqual([(m.group(1), m.group(2)) for m in deps.GATED_WIDGET_RE.finditer(sample)],
                         [("recruitment-feed", "components/widgets/WidgetRecruitmentFeed.vue"),
                          ("favorites", "components/widgets/WidgetFavorites.vue")])


_ANALYZED = []


def analyzed():
    """実リポジトリの抽出結果（1 回だけ走らせて使い回す。数十秒かかるため）。"""
    if not _ANALYZED:
        _ANALYZED.append(deps.analyze())
    return _ANALYZED[0]


class AnalysisReuseTest(unittest.TestCase):
    def test_実解析は1回だけ行い結果を共用する(self):
        from unittest.mock import patch
        result = {}
        with patch.object(sys.modules[__name__], "_ANALYZED", []), \
             patch.object(deps, "analyze", return_value=result) as analyze:
            self.assertIs(analyzed(), result)
            self.assertIs(analyzed(), result)
            analyze.assert_called_once_with()


def _ep(method, path, in_scope=False, pkg="x"):
    return dict(method=method, path=path, segs=tuple(x for x in path.split("/") if x), pkg=pkg, rel=pkg + "/C.java",
                cls="C", in_scope=in_scope, closed_method=False)


def _by_len(eps):
    out = {}
    for ep in eps:
        out.setdefault(len(ep["segs"]), []).append(ep)
    return out


def _calls(text, eps, rel="composables/useX.ts"):
    """本文 text の API 呼び出しを (所属関数, メソッド（照合に使った値）, 当たった BE の (method, path) の集合) で返す。"""
    src = deps.Src.from_text(text, rel)
    return [(owner, method, sorted((ep["method"], ep["path"]) for ep in hits))
            for (owner, segs, method, hits) in deps.file_api_calls(src, _by_len(eps))]


class CallUnitExtractionTest(unittest.TestCase):
    """陣 A4-5 T1（AC-5a）: メソッド判定を呼び出し単位にする・基底パス関数を解く・型引数をタグと誤認しない・
    FE の変数セグメントを BE の固定語より BE のパス変数に優先して照合する。"""

    SEAL = ("export function useSealApi() {\n"
            "  const api = useApi()\n"
            "  async function getSeals(userId: number) {\n"
            "    const res = await api<{ data: ElectronicSeal[] }>(`/api/v1/users/${userId}/seals`)\n"
            "    return res.data\n"
            "  }\n"
            "  async function createSeal(userId: number, body: Record<string, unknown>) {\n"
            "    const res = await api<{ data: ElectronicSeal }>(`/api/v1/users/${userId}/seals`, {\n"
            "      method: 'POST',\n"
            "      body,\n"
            "    })\n"
            "    return res.data\n"
            "  }\n"
            "  return { getSeals, createSeal }\n"
            "}\n")

    def test_AC5a_1_後続の別呼び出しのmethodを拾わない_一覧GETはGET(self):
        eps = [_ep("GET", "/api/v1/users/{userId}/seals"), _ep("POST", "/api/v1/users/{userId}/seals")]
        self.assertEqual(_calls(self.SEAL, eps), [
            ("getSeals", "GET", [("GET", "/api/v1/users/{userId}/seals")]),
            ("createSeal", "POST", [("POST", "/api/v1/users/{userId}/seals")]),
        ])

    def test_AC5a_2_methodが変数のときは決めつけない(self):
        text = "async function send(m: string) { return api('/api/v1/things', { method: m }) }\n"
        eps = [_ep("GET", "/api/v1/things"), _ep("POST", "/api/v1/things")]
        self.assertEqual(_calls(text, eps), [("send", None, [("GET", "/api/v1/things"), ("POST", "/api/v1/things")])])

    def test_AC5a_3_基底パス関数とラッパー関数を解く(self):
        # useTeamLoyaltyApi の形: `${team(id)}/operation-catalog` を get<T>(url) ラッパーで呼ぶ
        text = ("export function useL() {\n"
                "  const api = useApi()\n"
                "  const team = (id: number) => `/api/v1/teams/${id}/loyalty`\n"
                "  async function get<T>(url: string) {\n"
                "    return (await api<{ data: T }>(url)).data\n"
                "  }\n"
                "  async function put<T>(url: string, body: object) {\n"
                "    return (await api<{ data: T }>(url, { method: 'PUT', body })).data\n"
                "  }\n"
                "  return {\n"
                "    catalog: (id: number) => get<Catalog>(`${team(id)}/operation-catalog`),\n"
                "    saveSettings: (id: number, body: object) => put<S>(`${team(id)}/settings`, body),\n"
                "  }\n"
                "}\n")
        eps = [_ep("GET", "/api/v1/teams/{teamId}/loyalty/operation-catalog"),
               _ep("GET", "/api/v1/teams/{teamId}/loyalty/settings"),
               _ep("PUT", "/api/v1/teams/{teamId}/loyalty/settings")]
        self.assertEqual(_calls(text, eps), [
            ("catalog", "GET", [("GET", "/api/v1/teams/{teamId}/loyalty/operation-catalog")]),
            ("saveSettings", "PUT", [("PUT", "/api/v1/teams/{teamId}/loyalty/settings")]),
        ])

    def test_AC5a_4_三項式を返す基底パス関数は両方の候補に展開する(self):
        # useMatchApi の形: base(orgId, teamId) がチーム／組織配下の 2 通りを返す
        text = ("export function useM() {\n"
                "  const api = useApi()\n"
                "  const base = (orgId: number | null, teamId: number) => orgId === null\n"
                "    ? `/api/v1/teams/${teamId}/matches`\n"
                "    : `/api/v1/organizations/${orgId}/teams/${teamId}/matches`\n"
                "  async function resolveMatchBySchedule(orgId: number | null, teamId: number, scheduleId: number) {\n"
                "    const res = await api<{ data: X | null }>(\n"
                "      `${base(orgId, teamId)}/by-schedule/${scheduleId}`,\n"
                "    )\n"
                "    return res.data\n"
                "  }\n"
                "  return { resolveMatchBySchedule }\n"
                "}\n")
        eps = [_ep("GET", "/api/v1/teams/{teamId}/matches/by-schedule/{scheduleId}"),
               _ep("GET", "/api/v1/organizations/{orgId}/teams/{teamId}/matches/by-schedule/{scheduleId}"),
               _ep("GET", "/api/v1/teams/{teamId}/matches"),
               _ep("POST", "/api/v1/teams/{teamId}/matches")]
        got = _calls(text, eps)
        self.assertEqual(sorted(h for (o, m, hs) in got for h in hs), [
            ("GET", "/api/v1/organizations/{orgId}/teams/{teamId}/matches/by-schedule/{scheduleId}"),
            ("GET", "/api/v1/teams/{teamId}/matches/by-schedule/{scheduleId}"),
        ])
        self.assertEqual({o for (o, _, _) in got}, {"resolveMatchBySchedule"})

    def test_AC5a_4b_束縛した基底パスを第1引数にそのまま渡す呼び出しも数える(self):
        # useMatchApi の作成: api(base(orgId, teamId), { method: 'POST' })。戻り値の型 Promise<X> と呼び出しの型引数を跨がない
        text = ("export function useM() {\n"
                "  const api = useApi()\n"
                "  const base = (orgId: number | null, teamId: number) => orgId === null\n"
                "    ? `/api/v1/teams/${teamId}/matches`\n"
                "    : `/api/v1/organizations/${orgId}/teams/${teamId}/matches`\n"
                "  async function createMatch(orgId: number | null, teamId: number): Promise<Res> {\n"
                "    try {\n"
                "      return await api<{ data: Res }>(base(orgId, teamId), { method: 'POST', body: {} })\n"
                "    } finally { done() }\n"
                "  }\n"
                "  return { createMatch }\n"
                "}\n")
        eps = [_ep("GET", "/api/v1/teams/{teamId}/matches"), _ep("POST", "/api/v1/teams/{teamId}/matches"),
               _ep("POST", "/api/v1/organizations/{orgId}/teams/{teamId}/matches")]
        self.assertEqual(sorted(_calls(text, eps)), [
            ("createMatch", "POST", [("POST", "/api/v1/organizations/{orgId}/teams/{teamId}/matches")]),
            ("createMatch", "POST", [("POST", "/api/v1/teams/{teamId}/matches")]),
        ])

    def test_AC5a_4c_呼び出しの引数の中の三項は基底パスにしない(self):
        # Codex #5934 所見 2: 戻り値そのものが三項式でないとき（api(...) の引数の中の三項）は呼び出しとして数える
        text = ("export function useT() {\n"
                "  const api = useApi()\n"
                "  const list = () => api(flag ? '/api/v1/things' : '/api/v1/other')\n"
                "  return { list }\n"
                "}\n")
        eps = [_ep("GET", "/api/v1/things"), _ep("GET", "/api/v1/other")]
        self.assertEqual(sorted(_calls(text, eps)), [
            ("list", None, [("GET", "/api/v1/other")]),
            ("list", None, [("GET", "/api/v1/things")]),
        ])

    def test_AC5a_4d_明示定義のgetラッパーに束縛名を渡す呼び出しも数える(self):
        # Codex #5934 所見 3: get は KEYWORDS だが明示定義のラッパーなら束縛名の呼び出しでも除外しない
        text = ("export function useT() {\n"
                "  const api = useApi()\n"
                "  const BASE = '/api/v1/things'\n"
                "  async function get<T>(url: string) {\n"
                "    return api<T>(url)\n"
                "  }\n"
                "  async function a() { return get<X>(BASE) }\n"
                "  async function b() { return get<X>('/api/v1/things') }\n"
                "  return { a, b }\n"
                "}\n")
        eps = [_ep("GET", "/api/v1/things"), _ep("POST", "/api/v1/things")]
        self.assertEqual(sorted(_calls(text, eps)), [
            ("a", "GET", [("GET", "/api/v1/things")]),
            ("b", "GET", [("GET", "/api/v1/things")]),
        ])

    def test_AC5a_5_FEの変数セグメントはBEの固定語よりパス変数に当てる(self):
        text = "async function getFileMetadata(fileId: number) { return api(`/api/v1/files/${fileId}`) }\n"
        eps = [_ep("GET", "/api/v1/files/{fileId}"), _ep("GET", "/api/v1/files/folders")]
        self.assertEqual(_calls(text, eps), [("getFileMetadata", "GET", [("GET", "/api/v1/files/{fileId}")])])
        # 固定語にしか当たらないときは従来どおり当てる（取りこぼしより過大検出の側）
        self.assertEqual(_calls(text, eps[1:]), [("getFileMetadata", "GET", [("GET", "/api/v1/files/folders")])])

    def test_AC5a_6_型引数をテンプレートのタグと誤認しない(self):
        text = ("<script setup lang=\"ts\">\n"
                "const detail = ref<EventDetail | null>(null)\n"
                "const m = new Map<string, Foo>()\n"
                "</script>\n"
                "<template>\n"
                "  <div><EventCard :e=\"detail\" /><template #x><lazy-bar /></template></div>\n"
                "</template>\n")
        src = deps.Src.from_text(text, "pages/calendar.vue")
        self.assertEqual(src.tags, {"div", "EventCard", "template", "lazy-bar"})

    def test_AC5a_7_実リポジトリで除外前の抽出が範囲外のGETを正しいメソッドで検出する(self):
        raw = analyzed()["api_raw"]
        for path in ("/api/v1/users/{userId}/seals",
                     "/api/v1/users/{userId}/stamps",
                     "/api/v1/me/ad-preferences",
                     # /api/v1/teams/{teamId}/loyalty/operation-catalog は、範囲内画面から呼ぶ唯一の経路
                     # （useLoyaltyStaffAccess の SYSTEM_ADMIN 救済分岐）を戦役 Z-A PR5 で撤去したため実リポジトリの検出例から外した。
                     "/api/v1/teams/{teamId}/matches/by-schedule/{scheduleId}",
                     "/api/v1/organizations/{orgId}/teams/{teamId}/matches/by-schedule/{scheduleId}"):
            with self.subTest(path=path):
                self.assertIn(("GET", path), raw)

    def test_AC5a_8_実リポジトリで誤認していた行が消える(self):
        raw = analyzed()["api_raw"]
        # 印鑑の作成（createSeal）は画面から呼ばない。一覧 GET の直後の POST を拾っていた
        self.assertNotIn(("POST", "/api/v1/users/{userId}/seals"), raw)
        # calendar.vue の型引数 <EventDetail> をタグと誤認して届いていたイベントの GET
        for path in ("/api/v1/events/{eventId}/channel", "/api/v1/events/{eventId}/checkins",
                     "/api/v1/events/{eventId}/delegations"):
            with self.subTest(path=path):
                self.assertNotIn(("GET", path), raw)
        # FE の変数セグメントが BE の固定語に当たって届いていた forms・property・workflow の GET
        for path in ("/api/v1/{scopeType}/{scopeId}/form-submissions/{submissionId}",
                     "/api/v1/{scopeType}/{scopeId}/form-templates/{templateId}",
                     "/api/v1/{scope}/{scopeId}/property-history/{packageId}",
                     "/api/v1/{scope}/{scopeId}/vendors/{vendorId}",
                     "/api/v1/{scopeType}/{scopeId}/workflow-requests/{requestId}",
                     "/api/v1/{scopeType}/{scopeId}/workflow-templates/{templateId}"):
            with self.subTest(path=path):
                self.assertNotIn(("GET", path), raw)


class ClosureGuardedSourcesTest(unittest.TestCase):
    """陣 A4-5 T1（AC-5b・AC-5c、Codex P2-7）: CLOSURE_GUARDED_SOURCES は呼び出し経路単位で外す。
    判定済みの部品（閉鎖判定を持つ）経由の経路だけを外し、同じ API 関数を判定なしで呼ぶ画面の経路は残す。"""

    FILES = {
        "pages/judged.vue": "<template><GuardBox /></template>\n",
        "pages/unjudged.vue": ("<script setup lang=\"ts\">\nconst { load } = useThingApi()\nonMounted(() => load())\n"
                               "</script>\n<template><div /></template>\n"),
        "pages/other.vue": "<template><div /></template>\n",
        "components/GuardBox.vue": ("<script setup lang=\"ts\">\nconst open = useExtendedScopeOpen()\n"
                                    "const { load } = useThingApi()\nwatch(open, (v) => { if (v) load() })\n"
                                    "</script>\n<template><div /></template>\n"),
        "components/PlainBox.vue": "<script setup lang=\"ts\">\nconst { load } = useThingApi()\n</script>\n",
        "composables/useThingApi.ts": ("export function useThingApi() {\n  const api = useApi()\n"
                                       "  async function load() { return api('/api/v1/things') }\n"
                                       "  async function save() { return api('/api/v1/things', { method: 'POST' }) }\n"
                                       "  return { load, save }\n}\n"),
    }
    EPS = [_ep("GET", "/api/v1/things"), _ep("POST", "/api/v1/things")]

    def setUp(self):
        import tempfile
        self.tmp = tempfile.TemporaryDirectory()
        self.fe = os.path.join(self.tmp.name, "app")
        for rel, text in self.FILES.items():
            p = os.path.join(self.fe, rel)
            os.makedirs(os.path.dirname(p), exist_ok=True)
            with open(p, "w", encoding="utf-8") as f:
                f.write(text)
        self.files = deps.load_fe(self.fe)
        eps_by_len = _by_len(self.EPS)
        for s in self.files.values():
            s.api_calls = deps.file_api_calls(s, eps_by_len)
        self.graph = deps.Graph(self.files, self.fe)

    def tearDown(self):
        self.tmp.cleanup()

    def _run(self, registry):
        screens = [("pages/" + n, os.path.join(self.fe, "pages", n)) for n in ("judged.vue", "unjudged.vue", "other.vue")]
        full = {screen: self.graph.reach(path) for screen, path in screens}
        return deps.apply_guarded_sources(screens, full, registry, self.graph, self.fe)

    def test_AC5b_判定済み経路だけ外れ_未判定経路は残る(self):
        reg = {("components/GuardBox.vue", "GET", "/api/v1/things"): "閉鎖中は読み込まない"}
        excluded, used = self._run(reg)
        self.assertEqual(excluded, {"pages/judged.vue": {("GET", "/api/v1/things")}})
        self.assertEqual(used, set(reg))

    def test_AC5b_未判定経路が判定済み経路と並んでも未判定の画面は残る(self):
        # judged が PlainBox（判定なし）も描くと、GuardBox を切っても API に届く → 外さない
        self.FILES = dict(self.FILES, **{"pages/judged.vue": "<template><GuardBox /><PlainBox /></template>\n"})
        self.tearDown()
        self.setUp()
        reg = {("components/GuardBox.vue", "GET", "/api/v1/things"): "閉鎖中は読み込まない"}
        excluded, used = self._run(reg)
        self.assertEqual(excluded, {})
        self.assertEqual(deps.check_guarded_sources(reg, used, self.fe),
                         ["CLOSURE_GUARDED_SOURCES の行が、どの範囲内画面の経路も外していない（陳腐化。消すこと）: "
                          "('components/GuardBox.vue', 'GET', '/api/v1/things')"])

    def test_AC5b_同じ画面の判定済み部品が並んで同じAPIを呼んでも外れる(self):
        # Codex #5934 所見 1: GuardBox と GuardBox2（どちらも判定済み）を並べた画面。片方ずつ切ると他方から届くが、
        # API ごとに登録済み部品をまとめて切って判定するので外れ、両登録とも使われた扱いになる
        self.FILES = dict(self.FILES, **{
            "pages/judged.vue": "<template><GuardBox /><GuardBox2 /></template>\n",
            "components/GuardBox2.vue": self.FILES["components/GuardBox.vue"],
        })
        self.tearDown()
        self.setUp()
        reg = {("components/GuardBox.vue", "GET", "/api/v1/things"): "閉鎖中は読み込まない",
               ("components/GuardBox2.vue", "GET", "/api/v1/things"): "閉鎖中は読み込まない"}
        excluded, used = self._run(reg)
        self.assertEqual(excluded, {"pages/judged.vue": {("GET", "/api/v1/things")}})
        self.assertEqual(used, set(reg))
        self.assertEqual(deps.check_guarded_sources(reg, used, self.fe), [])

    def test_AC5c_1_陳腐化した登録を検出する(self):
        reg = {("components/GuardBox.vue", "GET", "/api/v1/things"): "閉鎖中は読み込まない",
               ("components/GuardBox.vue", "POST", "/api/v1/things"): "呼んでいない"}
        excluded, used = self._run(reg)
        problems = deps.check_guarded_sources(reg, used, self.fe)
        self.assertEqual(len(problems), 1)
        self.assertIn("('components/GuardBox.vue', 'POST', '/api/v1/things')", problems[0])
        self.assertIn("陳腐化", problems[0])

    def test_AC5c_2_閉鎖判定の印が無い部品の登録を拒む(self):
        reg = {("components/PlainBox.vue", "GET", "/api/v1/things"): "印が無い"}
        _, used = self._run(reg)
        problems = deps.check_guarded_sources(reg, used, self.fe)
        self.assertTrue(any("閉鎖判定" in p and "components/PlainBox.vue" in p for p in problems), problems)

    def test_AC5c_3_画面そのものは登録できない(self):
        reg = {("pages/judged.vue", "GET", "/api/v1/things"): "画面は CLOSURE_GUARDED_CALLS へ"}
        _, used = self._run(reg)
        problems = deps.check_guarded_sources(reg, used, self.fe)
        self.assertTrue(any("CLOSURE_GUARDED_CALLS" in p for p in problems), problems)

    def test_AC5c_4_実リポジトリの登録は整合し_除外は登録の行に限られる(self):
        d = analyzed()
        self.assertEqual(deps.check_guarded_sources(deps.CLOSURE_GUARDED_SOURCES, d["guarded_sources_used"], deps.FE), [])
        removed = set(d["api_raw"]) - set(d["api"])
        allowed = {(m, p) for (_, m, p) in deps.CLOSURE_GUARDED_SOURCES} | {(m, p) for (_, m, p) in deps.CLOSURE_GUARDED_CALLS}
        self.assertTrue(removed <= allowed, sorted(removed - allowed))


class TypeOnlyImportTest(unittest.TestCase):
    """陣 A4-5 T5: 型だけの import（`import type` / `import { type X }`）は到達を作らない。
    型を借りただけの画面が、その composable の中の同名関数（save・remove など）を呼んだことにしない（名前衝突の過大計上）。"""

    COMPOSABLE = ("export interface Thing { id: string }\n"
                  "export function useThingApi() {\n  const api = useApi()\n"
                  "  async function save() { return api('/api/v1/things', { method: 'POST' }) }\n"
                  "  return { save }\n}\n")

    def _calls(self, page_script):
        import tempfile
        with tempfile.TemporaryDirectory() as tmp:
            fe = os.path.join(tmp, "app")
            for rel, text in {"pages/p.vue": f"<script setup lang=\"ts\">\n{page_script}\n</script>\n<template><div /></template>\n",
                              "composables/useThingApi.ts": self.COMPOSABLE}.items():
                path = os.path.join(fe, rel)
                os.makedirs(os.path.dirname(path), exist_ok=True)
                with open(path, "w", encoding="utf-8") as f:
                    f.write(text)
            files = deps.load_fe(fe)
            eps = _by_len([_ep("POST", "/api/v1/things")])
            for f in files.values():
                f.api_calls = deps.file_api_calls(f, eps)
            graph = deps.Graph(files, fe)
            return deps.call_keys(graph.reach(os.path.join(fe, "pages/p.vue")))

    def test_import_type_は到達を作らない(self):
        self.assertEqual(self._calls("import type { Thing } from '~/composables/useThingApi'\nconst save = () => 1\nconst t: Thing | null = null"), set())

    def test_波括弧内の_type_だけの_import_も到達を作らない(self):
        self.assertEqual(self._calls("import { type Thing } from '~/composables/useThingApi'\nconst save = () => 1\nconst t: Thing | null = null"), set())

    def test_値の_import_が混ざれば到達する(self):
        self.assertEqual(self._calls("import { useThingApi, type Thing } from '~/composables/useThingApi'\nconst { save } = useThingApi()\nsave()"),
                         {("POST", "/api/v1/things")})


class PathNormalizationTest(unittest.TestCase):
    """Windows で範囲外 API の行が丸ごと消えた事故（パス区切りの混在）の再発防止。
    ntpath（Windows のパス規則）を注入するので、ubuntu の CI でも修正を外せば赤になる。"""

    ROOT_WIN = "C:\\repo\\mannschaft"

    def test_基準パスは区切り混在にならない(self):
        fe, pages = deps.base_paths(self.ROOT_WIN, ntpath)
        self.assertEqual(fe, "C:\\repo\\mannschaft\\frontend\\app")
        self.assertEqual(pages, "C:\\repo\\mannschaft\\frontend\\app\\pages")

    def test_import解決の結果は辞書キー_walk由来_と同じ表記(self):
        fe, _ = deps.base_paths(self.ROOT_WIN, ntpath)
        walked = ntpath.join(fe, "composables", "useApi.ts")  # os.walk(FE) が作るキー
        src = ntpath.join(fe, "pages", "index.vue")
        for spec in ("~/composables/useApi", "../composables/useApi"):
            r = deps._resolve_import(spec, src, pm=ntpath, fe=fe, isfile=lambda p: p == walked)
            self.assertEqual(r, walked, spec)

    def test_実環境の基準パスは正規化済み(self):
        self.assertEqual(deps.FE, os.path.normpath(deps.FE))
        self.assertEqual(deps.FE_PAGES, os.path.normpath(deps.FE_PAGES))


if __name__ == "__main__":
    unittest.main()
