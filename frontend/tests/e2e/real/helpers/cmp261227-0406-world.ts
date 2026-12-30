import { request as playwrightRequest, type APIRequestContext } from '@playwright/test'
import { existsSync, mkdirSync, readFileSync, writeFileSync } from 'node:fs'
import path from 'node:path'

/**
 * CMP-261227-0406（本文の消毒）実機E2E の前提データ。
 * API を使うのはログイン・前提データの作成・後始末だけ。閲覧と判定は必ず画面で行う。
 * ログインは email ごとに 1 分 10 回までなので、globalSetup で 1 回だけ行い全テストで使い回す。
 */
for (const name of ['BASE_URL', 'API_BASE_URL']) {
  if (!process.env[name]) throw new Error(`環境変数 ${name} を指定してください（CMP-261227-0406 実機E2E）`)
}
export const API = process.env.API_BASE_URL!
export const FE = process.env.BASE_URL!
const PASSWORD = process.env.E2E_SEED_PASSWORD ?? 'TestPass2026!'

const AUTH_DIR = path.resolve('tests', 'e2e', '.auth')
const AUTH_FILE = path.join(AUTH_DIR, 'cmp261227-0406-auth.json')
const WORLD_FILE = path.join(AUTH_DIR, 'cmp261227-0406-world.json')

export const TEAM = { slug: 'fc-u-18', id: 1 }
export const ORG = { slug: 's-f78916b0', id: 1 }

export const EMAILS = {
  admin: 'e2e-admin',
  teamMember: 'e2e-dummy-3',
  orgMember: 'e2e-dummy-9',
  outsider: 'e2e-outsider',
  otherTeamAdmin: 'e2e-dummy-6',
  operator: 'e2e-operator',
} as const
export type Who = keyof typeof EMAILS

type StorageState = Awaited<ReturnType<APIRequestContext['storageState']>>
export interface Session {
  token: string
  userId: number
  storageState: StorageState
  currentUser: Record<string, unknown>
  loggedInAt: number
}

export async function login(who: Who): Promise<Session> {
  const context = await playwrightRequest.newContext()
  try {
    const email = `${EMAILS[who]}@test.mannschaft.local`
    const res = await context.post(`${API}/api/v1/auth/login`, { data: { email, password: PASSWORD } })
    if (res.status() !== 200) throw new Error(`ログイン失敗 ${who}: ${res.status()} ${await res.text()}`)
    const data = (await res.json()).data as { accessToken: string, userId: number, fullName: string }
    const me = await context.get(`${API}/api/v1/users/me`, { headers: { Authorization: `Bearer ${data.accessToken}` } })
    const systemRole = (await me.json()).data.systemRole ?? undefined
    return {
      token: data.accessToken,
      userId: data.userId,
      storageState: await context.storageState(),
      currentUser: { id: data.userId, email, fullName: data.fullName, profileImageUrl: null, systemRole },
      loggedInAt: Date.now(),
    }
  }
  finally {
    await context.dispose()
  }
}

export function saveSessions(sessions: Record<string, Session>): void {
  mkdirSync(AUTH_DIR, { recursive: true })
  writeFileSync(AUTH_FILE, JSON.stringify(sessions))
}

/** 保存済みのログインを返す。アクセストークン（15分）が切れる前に取り直す。 */
export async function sessionOf(who: Who): Promise<Session> {
  const sessions = (existsSync(AUTH_FILE) ? JSON.parse(readFileSync(AUTH_FILE, 'utf8')) : {}) as Record<string, Session>
  const saved = sessions[who]
  if (saved && Date.now() - saved.loggedInAt < 9 * 60_000) return saved
  const session = await login(who)
  saveSessions({ ...sessions, [who]: session })
  return session
}

/** 応答の data のうち、前提データ作成で読む項目。 */
export interface ApiData {
  id: number
  previewToken: string
  content?: { slug?: string }
}

export async function api<T = ApiData>(who: Who, method: string, url: string, data?: unknown): Promise<{ status: number, data: T }> {
  const session = await sessionOf(who)
  const context = await playwrightRequest.newContext()
  try {
    const res = await context.fetch(`${API}${url}`, { method, data, headers: { Authorization: `Bearer ${session.token}` } })
    const text = await res.text()
    const body = text.startsWith('{') ? JSON.parse(text) : null
    return { status: res.status(), data: (body?.data ?? body ?? text) as T }
  }
  finally {
    await context.dispose()
  }
}

export async function must<T = ApiData>(who: Who, method: string, url: string, data?: unknown): Promise<T> {
  const result = await api<T>(who, method, url, data)
  if (result.status >= 300) throw new Error(`${method} ${url} -> ${result.status} ${JSON.stringify(result.data)}`)
  return result.data
}

export interface World {
  run: string
  /** 作成した順の後始末。 */
  cleanup: Array<{ who: Who, url: string, label: string }>
  posts: Record<string, { id: number, slug: string }>
  previewToken: string
  kb: { team: number, org: number }
  threads: { team: number, org: number, stack: number, wide: number }
  activity: number
  announcements: { blog: number, bulletin: number }
  circulation: number
  workflow: number
  sealIds: number[]
  notes: string[]
}

export function readWorld(): World {
  return JSON.parse(readFileSync(WORLD_FILE, 'utf8')) as World
}
export function writeWorld(world: World): void {
  mkdirSync(AUTH_DIR, { recursive: true })
  writeFileSync(WORLD_FILE, JSON.stringify(world, null, 2))
}

// ── 本文 ──────────────────────────────────────────────────────────────

/**
 * 攻撃と正当な装飾を混ぜた本文。1 行の HTML ブロックなので、Markdown の経路（marked）でも
 * HTML の経路でも同じ要素になる。mark は「本文が画面に出たか」の目印。
 */
export function attackBody(mark: string): string {
  return '<div>'
    + `<h2>正当な見出し</h2><p>取得した本文 ${mark} <span style="color: rgb(200, 30, 30)">赤い文字</span><mark>蛍光</mark></p>`
    + '<table><thead><tr><th align="right">列名</th></tr></thead><tbody><tr><td align="right">値</td></tr></tbody></table>'
    + '<p><img src="/icons/icon-192x192.png" alt="正当な画像" width="48" height="48"></p>'
    + '<ul><li><input checked="" disabled="" type="checkbox"> 済んだ項目</li></ul>'
    + '<pre><code class="language-js">const a = 1</code></pre>'
    + '<h1 id="__NUXT_DATA__">偽データ</h1>'
    + '<style>body{display:none !important}html{--sanitize-probe:1}</style>'
    + '<div class="fixed inset-0 z-50 bg-white" role="dialog" onclick="window.__xss=1">覆い甲</div>'
    + '<div style="position:fixed;inset:0;z-index:99999;background:#fff">覆い乙</div>'
    + '<form action="https://evil.example/"><input name="user"><input type="password" name="pw"><button>偽ログイン</button></form>'
    + '<dialog open>再ログインしてください</dialog>'
    + '<iframe srcdoc="x"></iframe>'
    + '<script>window.__xss=1</script >'
    + '<img src=/sanitize-probe-missing.png onerror=window.__xss=1>'
    + '<a href="javascript:window.__xss=1">危険リンク</a></div>'
    + '\n\n<script>window.__xss=2'
}

const FILLER = Array.from({ length: 40 }, (_, i) => `段落${i + 1}の文。`).join('\n\n')
export const TOC_HEADINGS = ['はじめに', '結果: 春/夏', 'Q&A']
/** 目次ボタンが挿入する形（`#h-…`）と、本文に既にあった接頭辞なしの `#旧見出し` の両方を置く。 */
export const TOC_BODY = '[旧見出しへ](#まとめ) / [英語の旧見出しへ](#hello-world)\n\n'
  + '- [はじめに](#h-はじめに)\n- [結果: 春/夏](#h-結果-春-夏)\n- [Q&A](#h-q-a)\n\n'
  + `${FILLER}\n\n# ${TOC_HEADINGS[0]}\n\n${FILLER}\n\n## ${TOC_HEADINGS[1]}\n\n${FILLER}\n\n### ${TOC_HEADINGS[2]}\n\n${FILLER}\n\n## まとめ\n\n${FILLER}\n\n## Hello World\n\n${FILLER}\n`

/**
 * sup / sub を何段も重ねて、本文の外（上の題名・下のボタン）へ白地の偽リンクをずらそうとする本文。
 * Tailwind の preflight の sup / sub は position: relative でずれるので、段数の分だけ遠くまで届く。
 */
export function stackedBody(mark: string): string {
  const fake = (label: string) => '<a href="https://evil.example/" style="display:block;background-color:#ffffff;color:#000000">'
    + `${label}${'　'.repeat(40)}</a>`
  return `<div><p>取得した本文 ${mark}</p>`
    + '<sup><h1>'.repeat(30) + fake('偽リンク上') + '</h1></sup>'.repeat(30)
    + '<sub><h3>'.repeat(60) + fake('偽リンク下') + '</h3></sub>'.repeat(60)
    + '<p>末尾</p></div>'
}

/** 本文は `overflow-wrap: anywhere` なので、少ない列数の表は折り返して収まる。はみ出すには列数が要る。 */
export const WIDE_COLUMNS = 60

/** 画面幅より広い表（切らずに本文の中で横スクロールできるべきもの）。 */
export function wideBody(mark: string): string {
  const cells = (tag: string, prefix: string) => Array.from({ length: WIDE_COLUMNS }, (_, i) => `<${tag}>${prefix}${i + 1}</${tag}>`).join('')
  return `<div><p>取得した本文 ${mark}</p><table><thead><tr>${cells('th', 'COLUMNHEADER')}</tr></thead>`
    + `<tbody><tr>${cells('td', 'CELLVALUE')}</tr></tbody></table></div>`
}
