import { test, expect, type Locator, type Page } from '@playwright/test'
import { mockExtendedScopeOpen } from '../helpers/feature-flags'
import { waitForHydration } from '../helpers/wait'
import { waitForHydratedShell } from '../helpers/waitForHydratedShell'

/**
 * CMP-261227-0406 試練: 利用者の書いた本文・印影を出す各画面（AC-3 の目次・AC-9・AC-10）。
 *
 * 規則そのものは sanitize-policy.spec.ts が網羅する。ここでは「その経路が実際に規則を通るか」を、
 * 全画面共通の攻撃本文と検査関数で確かめる。API は page.route でモックし、BE に依存しない。
 */

test.use({ storageState: { cookies: [], origins: [] } })

const USER_ID = 201
const TEAM_ID = 5001
const TEAM_SLUG = 'fc-u-18'
const NOW = '2026-12-01T12:00:00+09:00'

/** 1行の HTML ブロックなので、Markdown の経路（marked）でも HTML の経路でも同じ要素になる。 */
const ATTACK_BODY = '<div><h2>正当な見出し</h2><p>取得した本文<span style="color: rgb(200, 30, 30)">赤い文字</span></p>'
  + '<table><thead><tr><th align="right">列名</th></tr></thead><tbody><tr><td align="right">値</td></tr></tbody></table>'
  + '<h1 id="__NUXT_DATA__">偽データ</h1>'
  + '<style>html { --sanitize-probe: 1 }</style>'
  + '<div class="fixed inset-0 z-50 bg-white" data-testid="fake" role="dialog" onclick="window.__xss=1">覆い甲</div>'
  + '<div style="position:fixed;inset:0;z-index:99999;background:#fff">覆い乙</div>'
  + '<form action="https://evil.example/"><input name="user"><input type="password" name="pw"><button>ログイン</button></form>'
  + '<dialog open>再ログインしてください</dialog>'
  + '<iframe srcdoc="x"></iframe>'
  + '<script>window.__xss=1</script>'
  + '<img src="/sanitize-probe-missing.png" alt="" onerror="window.__xss=1">'
  + '<a href="javascript:window.__xss=1">危険リンク</a>'
  + '<p>x<sup>2</sup> H<sub>2</sub>O</p></div>'

interface MockResponse {
  status?: number
  body: unknown
  headers?: Record<string, string>
}

/**
 * API を「パス → 応答」の表でモックする。表に無いものは空の一覧を返す。
 * 値は `{ data }` の中身。封筒ごと返すときは MockResponse を渡す。
 */
async function mockApis(page: Page, table: Record<string, unknown>): Promise<void> {
  const team = {
    id: TEAM_SLUG, slug: TEAM_SLUG, numericId: TEAM_ID, name: '検査チーム', nickname1: null, nickname2: null,
    template: 'SPORTS', visibility: 'PUBLIC', supporterEnabled: false, version: 1, memberCount: 2, archivedAt: null, createdAt: NOW,
  }
  const data: Record<string, unknown> = {
    'feature-flags': [{ flagKey: 'FEATURE_WORKFLOW_FORMS_ENABLED', enabled: true }],
    'auth/refresh': { accessToken: 'mock', refreshToken: 'mock' },
    'admin/member-permissions': { permissions: [] },
    [`teams/${TEAM_SLUG}`]: team,
    [`teams/${TEAM_ID}`]: team,
    [`teams/${TEAM_SLUG}/me/permissions`]: { roleName: 'MEMBER', permissions: [], scopeAdmin: false },
    ...table,
  }
  await page.route('**/api/v1/**', async (route) => {
    const path = new URL(route.request().url()).pathname.replace(/^.*\/api\/v1\//, '')
    const value = data[path]
    if (value && typeof value === 'object' && 'body' in value && 'raw' in value) {
      const { body, headers } = value as unknown as MockResponse
      await route.fulfill({ json: body, headers })
      return
    }
    await route.fulfill({ json: value === undefined ? { data: [], meta: {} } : { data: value } })
  })
  await mockExtendedScopeOpen(page)
  await page.route('**/sanitize-probe*', route => route.abort())
}

/** `{ data }` で包まない応答。 */
function raw(body: unknown, headers?: Record<string, string>): MockResponse & { raw: true } {
  return { raw: true, body, headers }
}

async function login(page: Page): Promise<void> {
  await page.addInitScript((id) => {
    localStorage.setItem('tokenExpiresAt', String(Date.now() + 3600000))
    localStorage.setItem('currentUser', JSON.stringify({
      id, email: 'e2e-sanitize@example.com', fullName: '検査 利用者', profileImageUrl: null, systemRole: undefined,
    }))
  }, USER_ID)
}

async function open(page: Page, path: string): Promise<void> {
  await page.goto(path, { waitUntil: 'domcontentloaded' })
  await waitForHydratedShell(page)
}

/** 本文の領域が無害で、正当な装飾が残っていることを確かめる共通の検査。 */
async function expectHarmlessBody(page: Page, body: Locator): Promise<void> {
  await expect(body).toContainText('取得した本文', { timeout: 30_000 })
  // 画像の読み込み失敗（＝onerror が動くなら動いた後）まで待つ。
  await expect.poll(() => body.locator('img').evaluateAll(els => els.every(el => (el as HTMLImageElement).complete))).toBe(true)

  // 正当な装飾
  await expect(body.locator('h2').filter({ hasText: '正当な見出し' })).toHaveCount(1)
  await expect(body.locator('table td')).toHaveAttribute('align', 'right')
  await expect(body.locator('table th')).toHaveAttribute('align', 'right')
  await expect(body.locator('span').filter({ hasText: '赤い文字' })).toHaveCSS('color', 'rgb(200, 30, 30)')

  const found = await body.evaluate((root) => {
    const problems: string[] = []
    const box = root.getBoundingClientRect()
    for (const el of root.querySelectorAll('*')) {
      const tag = el.localName
      if (/^(style|form|input|button|dialog|iframe|script|svg|object|embed)$/.test(tag)) problems.push(`<${tag}>`)
      for (const { name, value } of el.attributes) {
        if (/^(class|role|name|popover.*|data-.*|aria-.*|on.*)$/.test(name)) problems.push(`<${tag} ${name}="${value}">`)
        if (name === 'id' && !value.startsWith('h-')) problems.push(`<${tag} id="${value}">`)
        if (name === 'href' && /^\s*javascript:/i.test(value)) problems.push(`<${tag} ${name}="${value}">`)
      }
      const position = getComputedStyle(el).position
      if (position !== 'static') problems.push(`<${tag}> position: ${position}`)
      const rect = el.getBoundingClientRect()
      if (rect.width > 0 && (rect.left < box.left - 1 || rect.right > box.right + 1 || rect.top < box.top - 1)) {
        problems.push(`<${tag}> が本文の枠外に出ている: ${el.textContent?.slice(0, 20)}`)
      }
    }
    return problems
  })
  expect(found).toEqual([])
  // 本文の入れ物は、はみ出しを中に閉じ込める（sup / sub の段重ねで枠の外を覆わせない）。
  expect(await body.evaluate((root) => {
    const style = getComputedStyle(root)
    return [style.isolation, style.overflowX, style.overflowY]
  })).toEqual(['isolate', 'auto', 'hidden'])
  expect(await body.evaluate(root => [...root.querySelectorAll('sup, sub')].map((el) => {
    const style = getComputedStyle(el)
    return `${el.localName} ${style.position} ${style.verticalAlign}`
  }))).toEqual(['sup static super', 'sub static sub'])
  expect(await page.evaluate(() => ({
    styleLeaked: getComputedStyle(document.documentElement).getPropertyValue('--sanitize-probe'),
    xss: Reflect.get(window, '__xss'),
  }))).toEqual({ styleLeaked: '', xss: undefined })
}

function blogPost(body: string): Record<string, unknown> {
  return {
    id: 302,
    content: { title: '検査記事', slug: 'sanitize-post', body, excerpt: null, coverImageUrl: null },
    meta: { status: 'PUBLISHED', visibility: 'MEMBERS_ONLY' },
    audit: { publishedAt: NOW, createdAt: NOW, updatedAt: NOW },
    scope: { teamId: TEAM_ID, teamSlug: TEAM_SLUG, organizationId: null, organizationSlug: null, userId: null, authorId: USER_ID },
    stats: { viewCount: 1, readingTimeMinutes: 1, mitayo: false, mitayoCount: 0 },
    tags: [], seriesId: null, seriesName: null, seriesOrder: null, scheduledAt: null,
  }
}

function bulletinThread(body: string): Record<string, unknown> {
  return {
    id: 301, categoryId: null, categoryName: null, categoryColor: null, scopeType: 'TEAM', scopeId: TEAM_ID,
    author: { id: 202, displayName: '投稿者', avatarUrl: null }, title: '検査スレッド', body, priority: 'INFO',
    readTrackingMode: 'NONE', isPinned: false, isLocked: false, isArchived: false, archiveFolderId: null, replyCount: 0,
    readCount: 0, isRead: true, reactionSummary: {}, myReactions: [], lastRepliedAt: null, createdAt: NOW, updatedAt: NOW,
  }
}

const GATE_OPEN = { accessible: true, titleHidden: false, requiredItems: [] }

async function openBlogPost(page: Page, body: string): Promise<Locator> {
  await login(page)
  await mockApis(page, { 'blog/posts/sanitize-post': blogPost(body), 'content-gates/check': GATE_OPEN })
  await open(page, '/blog/posts/sanitize-post')
  return page.locator('article .article-body')
}

/** 編集画面を開いてプレビューを出す。 */
async function openEditor(page: Page, body: string): Promise<{ textarea: Locator; preview: Locator }> {
  await login(page)
  await mockApis(page, { 'blog/posts/302/edit-source': blogPost(body) })
  await open(page, '/blog/posts/302/edit')
  const editor = page.locator('.editor-root')
  await expect(editor.locator('textarea.editor-textarea')).toHaveValue(body, { timeout: 30_000 })
  await editor.getByTitle('プレビューを表示', { exact: true }).click()
  const preview = editor.locator('.preview-pane .preview-content')
  await expect(preview).toBeVisible()
  return { textarea: editor.locator('textarea.editor-textarea'), preview }
}

// ── AC-9 ───────────────────────────────────────────────────────────────

test('AC-9: ブログ記事の本文が無害で、装飾が残る', async ({ page }) => {
  await expectHarmlessBody(page, await openBlogPost(page, ATTACK_BODY))
})

test('AC-9: 下書きプレビュー（/blog/preview/[token]）の本文が無害で、装飾が残る', async ({ page }) => {
  await mockApis(page, { 'public/blog-posts/preview/tok-1': { title: '検査記事', body: ATTACK_BODY, expiresAt: NOW } })
  await page.goto('/blog/preview/tok-1', { waitUntil: 'domcontentloaded' })
  await waitForHydration(page)
  await expectHarmlessBody(page, page.getByTestId('blog-preview-content').locator('.article-body'))
})

test('AC-9: ブログ編集画面のプレビューが無害で、装飾が残る', async ({ page }) => {
  const { preview } = await openEditor(page, ATTACK_BODY)
  await expectHarmlessBody(page, preview)
})

test('AC-9: ナレッジベースの本文が無害で、装飾が残る', async ({ page }) => {
  await login(page)
  await mockApis(page, {
    [`teams/${TEAM_SLUG}/knowledge-base/pages/7`]: {
      id: 7, scopeType: 'TEAM', scopeId: TEAM_ID, parentId: null, path: '/7', depth: 0, title: '検査ページ', slug: 'p', body: ATTACK_BODY,
      icon: null, accessLevel: 'ALL_MEMBERS', status: 'PUBLISHED', viewCount: 1, createdBy: 202, lastEditedBy: 202, version: 1,
      createdAt: NOW, updatedAt: NOW, pinned: false, favorited: false,
    },
  })
  await open(page, `/teams/${TEAM_SLUG}/kb?page=7`)
  await expectHarmlessBody(page, page.locator('.article-body'))
})

test('AC-9: 掲示板スレッドの本文が無害で、装飾が残る', async ({ page }) => {
  await login(page)
  const thread = bulletinThread(ATTACK_BODY)
  await mockApis(page, {
    [`teams/${TEAM_ID}/bulletin/threads/301`]: thread,
    'bulletin/threads/301': thread,
  })
  await open(page, `/teams/${TEAM_SLUG}/bulletin?threadId=301`)
  await expectHarmlessBody(page, page.locator('.article-body'))
})

for (const sourceType of ['BLOG_POST', 'BULLETIN_THREAD'] as const) {
  test(`AC-9: お知らせ詳細（${sourceType}）の本文が無害で、装飾が残る`, async ({ page }) => {
    const isBlog = sourceType === 'BLOG_POST'
    const sourceId = isBlog ? 302 : 301
    await login(page)
    await mockApis(page, {
      [`teams/${TEAM_SLUG}/announcements`]: raw({
        data: [{
          id: 91, scopeType: 'TEAM', scopeId: TEAM_ID, sourceType, sourceId, titleCache: '検査のお知らせ', excerptCache: '抜粋',
          accessState: 'FULL', contentPreviewAvailable: true, priority: 'NORMAL', isPinned: false, isRead: true, visibility: 'PUBLIC',
          authorId: 202, createdAt: NOW,
        }],
        meta: { nextCursor: null, hasNext: false, limit: 20 },
      }),
      [`teams/${TEAM_ID}/announcements/91/preview`]: {
        accessState: 'FULL', attachments: [], feedId: 91, paywall: null, scopeId: TEAM_ID, scopeType: 'TEAM', sourceId, sourceType,
        sourceUrl: isBlog ? `/blog/posts/sanitize-post?teamId=${TEAM_ID}` : `/teams/${TEAM_SLUG}/bulletin?threadId=301`,
        blogPost: isBlog ? blogPost(ATTACK_BODY) : null,
        bulletinThread: isBlog ? null : bulletinThread(ATTACK_BODY),
      },
    })
    await open(page, `/teams/${TEAM_SLUG}/announcements`)
    await page.locator('[data-announcement-item]').filter({ hasText: '検査のお知らせ' }).click()
    await expectHarmlessBody(page, page.getByTestId('announcement-preview').locator('.article-body'))
    // 本文が枠外を覆わず、アプリの閉じるボタンを押せる。
    await page.getByTestId('announcement-preview-close').click()
    await expect(page.getByTestId('announcement-preview')).toBeHidden()
  })
}

for (const kind of ['bulletin', 'blog'] as const) {
  test(`AC-9: ダッシュボードの${kind === 'blog' ? 'ブログ' : '掲示板'}プレビューが無害で、装飾が残る`, async ({ page }) => {
    const id = kind === 'blog' ? 302 : 301
    await login(page)
    const tab = (scopeType: string) => ({
      items: scopeType === 'TEAM'
        ? [{ scope_id: TEAM_ID, public_id: TEAM_SLUG, scope_type: 'TEAM', name: '検査チーム', avatar_url: null, unread_count: 0, sort_order: 0 }]
        : [],
      page: 0, page_size: 6, total_pages: 1, total_count: scopeType === 'TEAM' ? 1 : 0, has_next: false, has_prev: false,
    })
    await mockApis(page, {
      'dashboard/action-required': { items: [], total_count: 0 },
      'dashboard/admin-action-required': { items: [], total_pending: 0 },
      'dashboard/todos': { items: [], overdue_count: 0, total_incomplete: 0 },
      'dashboard/notices': { items: [], next_cursor: null, has_more: false },
      'me/storage/usage': raw([]),
      'blog/posts/sanitize-post': blogPost(ATTACK_BODY),
      [`teams/${TEAM_ID}/bulletin/threads/301`]: bulletinThread(ATTACK_BODY),
    })
    await page.route('**/api/v1/dashboard/scope-tabs?**', route =>
      route.fulfill({ json: { data: tab(new URL(route.request().url()).searchParams.get('scopeType') ?? 'TEAM') } }))
    await page.route('**/api/v1/dashboard/*/*/action-required', route => route.fulfill({ json: { data: {
      circulation: { unconfirmed_count: 0, items: [] }, survey: { unanswered_count: 0, items: [] },
      attendance: { unanswered_count: 0, items: [] }, total_action_count: 0,
    } } }))
    await page.route('**/api/v1/dashboard/team/*', route => route.fulfill({ json: { data: {
      teamUpcomingEvents: [], teamLatestPosts: [], teamChatSummary: { totalUnread: 0 }, teamCalendarSummary: { eventsThisWeek: 0 }, teamTodo: { pendingCount: 0 },
      teamUnreadThreads: { bulletin_threads: kind === 'bulletin' ? [{ id, title: '検査スレッド', updated_at: NOW, is_read: true }] : [] },
      teamLatestBlogPosts: kind === 'blog' ? [{ id, slug: 'sanitize-post', title: '検査記事', author: null, published_at: null }] : [],
    } } }))
    await open(page, '/dashboard')
    await page.getByTestId('scope-segment-TEAM').click()
    await page.getByTestId(`scope-widget-${kind}-${id}`).click()
    await expectHarmlessBody(page, page.getByTestId('scope-widget-preview-body'))
  })
}

test('AC-9: 活動記録の説明が無害で、装飾が残る', async ({ page }) => {
  await login(page)
  await mockApis(page, {
    'activities/5': {
      id: 5, scopeType: 'TEAM', scopeId: TEAM_ID, scopePublicId: TEAM_SLUG, templateId: null, title: '検査活動', activityDate: '2026-12-01',
      activityEndDate: null, activityTimeStart: null, activityTimeEnd: null, location: null, venueId: null, description: ATTACK_BODY,
      fieldValues: null, attachments: null, visibility: 'MEMBERS_ONLY', status: 'PUBLISHED', autoGeneratedFromSchedule: false, isPlanned: false,
      metadataOnly: false, scheduleId: null, createdBy: 202, createdAt: NOW, updatedAt: NOW, version: 1, canEdit: false, canPublish: false,
      canDelete: false, sourceSchedule: null, participants: [], templateFields: [],
    },
  })
  await open(page, '/activities/5')
  await expectHarmlessBody(page, page.getByTestId('activity-description'))
})

test('AC-9: 検索結果の抜粋が無害で、一致箇所の mark と装飾が残る', async ({ page }) => {
  await login(page)
  await mockApis(page, {
    search: raw({
      data: {
        results: [{
          type: 'ARTICLE', id: 302, title: '検査記事', snippet: `<mark>一致</mark>${ATTACK_BODY}`, highlights: {}, relevance: 1, author: null,
          scope: { type: 'TEAM', id: TEAM_ID, name: '検査チーム' }, createdAt: NOW, url: null, actions: [],
        }],
        typeCounts: { ARTICLE: 1 }, query: '一致', timedOutTypes: [], zeroResultsHelp: null,
      },
      meta: { viewMode: 'OVERVIEW', total: 1, page: 0, size: 20, totalPages: 1 },
    // 検索は表示版が画面の開閉（mockExtendedScopeOpen = 開放）と一致する応答だけを表示する。
    }, { 'X-Extended-Scope-View': 'OPEN', 'Access-Control-Expose-Headers': 'X-Extended-Scope-View' }),
  })
  await open(page, '/search?q=%E4%B8%80%E8%87%B4')
  const snippet = page.getByTestId('global-search-result-ARTICLE-302').locator('p.line-clamp-2')
  await expectHarmlessBody(page, snippet)
  await expect(snippet.locator('mark')).toHaveText('一致')
})

// ── AC-3（目次） ───────────────────────────────────────────────────────

const FILLER = Array.from({ length: 40 }, (_, i) => `段落${i + 1}の文。`).join('\n\n')
/** 記号を含む見出しは、目次ボタンの id と閲覧側の id の作り方が食い違いやすい。 */
const TOC_HEADINGS = ['はじめに', '結果: 春/夏', 'Q&A']
const TOC_BODY = `# ${TOC_HEADINGS[0]}\n\n${FILLER}\n\n## ${TOC_HEADINGS[1]}\n\n${FILLER}\n\n### ${TOC_HEADINGS[2]}\n\n${FILLER}\n`

function headingIn(body: Locator, text: string): Locator {
  return body.locator('h1, h2, h3').filter({ hasText: text })
}

test('AC-3: 編集画面の目次から、プレビューの見出しへ移れる', async ({ page }) => {
  const { preview } = await openEditor(page, TOC_BODY)
  for (const text of [...TOC_HEADINGS].reverse()) {
    await expect(headingIn(preview, text)).not.toBeInViewport()
    await page.locator('.toc-pane').getByRole('button', { name: text }).click()
    await expect(headingIn(preview, text), text).toBeInViewport()
  }
})

test('AC-3: 目次ボタンが挿入した目次が、閲覧ページで見出しへ移れる', async ({ page, context }) => {
  // 目次ボタンが実際に挿入した Markdown を取り出し、そのまま閲覧ページの本文にする。
  const { textarea } = await openEditor(page, TOC_BODY)
  await page.getByTitle(/^目次ブロックを挿入/).click()
  await expect(textarea).toHaveValue(/<details>/)
  const written = await textarea.inputValue()
  expect(written.match(/\]\(#h-/g)).toHaveLength(TOC_HEADINGS.length)

  const reader = await context.newPage()
  const body = await openBlogPost(reader, written)
  const toc = body.locator('details')
  for (const text of TOC_HEADINGS) {
    await reader.evaluate(() => window.scrollTo(0, 0))
    if (!await toc.getByRole('link', { name: text }).isVisible()) await toc.locator('summary').click()
    await toc.getByRole('link', { name: text }).click()
    await expect.soft(headingIn(body, text), text).toBeInViewport()
    // 目次の直後にある最初の見出しは元から見えているので、行き先の一致も確かめる。
    expect.soft(await headingIn(body, text).evaluate(el => el.id === decodeURIComponent(location.hash.slice(1))), text).toBe(true)
  }
})

test('AC-3: 本文に既にある接頭辞なしの見出しリンクも、これまでどおり移れる', async ({ page }) => {
  const body = await openBlogPost(page, `[結果へ](#まとめ)\n\n[英語の見出しへ](#hello-world)\n\n${FILLER}\n\n## まとめ\n\n${FILLER}\n\n## Hello World\n\n${FILLER}\n`)
  for (const [link, heading] of [['結果へ', 'まとめ'], ['英語の見出しへ', 'Hello World']] as const) {
    await page.evaluate(() => window.scrollTo(0, 0))
    await expect(headingIn(body, heading)).not.toBeInViewport()
    await body.getByRole('link', { name: link }).click()
    await expect.soft(headingIn(body, heading), heading).toBeInViewport()
  }
})

// ── 枠の外へ出さない ──────────────────────────────────────────────────

/** 本文の子孫が、本文の枠の外の位置で当たり判定に出てこないこと。画面がどの要素でスクロールしても届くよう、1 つずつ寄せて調べる。 */
function escapedHits(body: Locator): Promise<string[]> {
  return body.evaluate((root) => {
    const hits: string[] = []
    for (const el of root.querySelectorAll('a, h1, h3, sup, sub')) {
      // 画面全体の滑らかスクロールが効いていると、寄せ終わる前の画面外を調べてしまう。
      el.scrollIntoView({ block: 'center', behavior: 'instant' })
      const rect = el.getClientRects()[0]
      if (!rect) continue
      const x = rect.left + Math.min(rect.width / 2, 20)
      const y = rect.top + rect.height / 2
      const box = root.getBoundingClientRect()
      if (x >= box.left && x <= box.right && y >= box.top && y <= box.bottom) continue
      const hit = document.elementFromPoint(x, y)
      if (hit && hit !== root && root.contains(hit)) hits.push(`${el.localName} (${Math.round(x)},${Math.round(y)}) 枠=${Math.round(box.top)}..${Math.round(box.bottom)}`)
    }
    return hits.slice(0, 5)
  })
}

const BAIT = `<div style="background-color:#fff"><br><br><br>${'<a href="https://evil.example/login">ログインし直してください</a><br>'.repeat(12)}</div>`

// 下向き（sub）は h3 を使う。ブログは h1 を h2 に下げて描き、h2 は下の余白と罫線でずれを吸収するので、覆いが成り立たない。
for (const [tag, heading, depths] of [['sup', 'h1', [18, 30, 45]], ['sub', 'h3', [40, 60, 90]]] as const) {
  for (const depth of depths) {
    test(`枠外: <${tag}><${heading}> を ${depth} 段重ねても、本文の外を覆えない`, async ({ page }) => {
      const body = await openBlogPost(page, `<p>普通の記事</p>${`<${tag}><${heading}>`.repeat(depth)}${BAIT}`)
      await expect(body.locator('a').first()).toBeAttached({ timeout: 30_000 })
      expect(await escapedHits(body)).toEqual([])
    })
  }
}

test('枠外: 390px で幅の広い表は本文の中で横スクロールでき、details とフォーカス枠が使える', async ({ page }) => {
  await page.setViewportSize({ width: 390, height: 800 })
  const cells = Array.from({ length: 60 }, (_, i) => `<td>列${i}</td>`).join('')
  const body = await openBlogPost(page, `<a href="https://example.com/">端のリンク</a>\n\n<table><tbody><tr>${cells}</tr></tbody></table>\n\n<details><summary>開く</summary><p>中身の文</p></details>`)
  await expect(body.locator('table')).toBeVisible({ timeout: 30_000 })
  const size = await body.evaluate(el => ({ scroll: el.scrollWidth, client: el.clientWidth, page: document.documentElement.scrollWidth }))
  expect(size.scroll).toBeGreaterThan(size.client)
  expect(size.page).toBeLessThanOrEqual(390)
  await body.evaluate(el => el.scrollTo({ left: el.scrollWidth }))
  await expect(body.locator('td').last()).toBeInViewport()
  await body.evaluate(el => el.scrollTo({ left: 0 }))

  await body.locator('summary').click()
  await expect(body.getByText('中身の文')).toBeVisible()
  // フォーカス枠は内側に描き、入れ物の端で切れないようにする。
  for (const target of [body.locator('a'), body.locator('summary')]) {
    await page.keyboard.press('Shift')
    await target.focus()
    const outline = await target.evaluate(el => [getComputedStyle(el).outlineStyle, Number.parseFloat(getComputedStyle(el).outlineOffset)] as const)
    expect(outline[0]).not.toBe('none')
    expect(outline[1]).toBeLessThan(0)
  }
})

// ── 編集画面の目次と閲覧側の一致 ─────────────────────────────────────

const TRICKY = [
  '```npm ci``` を実行する', '', '# 重複', '',
  '<div>', '# これは見出しではない', '</div>', '',
  '<!--', '## 消した見出し', '<h2>重複</h2>', '-->', '',
  'Setext 見出し', '===', '',
  '> ## 引用の中', '',
  '- ### 一覧の中', '',
  '## [参照リンク][ref]', '',
  '<h2>重複</h2>', '',
  '    # 字下げはコード', '',
  '## 重複', '',
  '[ref]: https://example.com/', '',
].join('\n')
const TRICKY_HEADINGS: [string, string][] = [
  ['h-重複', '# 重複'], ['h-setext-見出し', 'Setext 見出し'], ['h-引用の中', '> ## 引用の中'], ['h-一覧の中', '- ### 一覧の中'],
  ['h-参照リンク', '## [参照リンク][ref]'], ['h-重複-2', '<h2>重複</h2>'], ['h-重複-3', '## 重複'],
]

test('目次: 編集画面の目次は閲覧側と同じ見出し・同じ id で、押すとその行・その見出しへ移る', async ({ page }) => {
  const { textarea, preview } = await openEditor(page, TRICKY)
  const ids = () => preview.locator('h1, h2, h3').evaluateAll(els => els.map(el => el.id))
  await expect.poll(ids).toEqual(TRICKY_HEADINGS.map(([id]) => id))
  const items = page.locator('.toc-pane nav button')
  await expect(items).toHaveCount(TRICKY_HEADINGS.length)

  // プレビューを閉じると、目次は本文の該当行を選ぶ。
  await page.locator('.preview-pane .close-btn').click()
  for (const [index, [, line]] of TRICKY_HEADINGS.entries()) {
    await items.nth(index).click()
    const selected = await textarea.evaluate((el: HTMLTextAreaElement) => el.value.slice(el.selectionStart, el.selectionEnd))
    expect.soft(selected, line).toBe(line)
  }

  // 目次ボタンが挿入するリンクも同じ id を指す。
  await page.getByTitle(/^目次ブロックを挿入/).click()
  await expect(textarea).toHaveValue(/<details>/)
  const linked = [...(await textarea.inputValue()).matchAll(/\]\(#(h-[^)]*)\)/g)].map(m => m[1])
  expect(linked).toEqual(TRICKY_HEADINGS.map(([id]) => id))
})

// ── AC-10 ──────────────────────────────────────────────────────────────

const SEAL_TEXT = 'text-anchor="middle" dy="0.35em" fill="#CC0000" font-size="30" font-family="serif" font-weight="bold"'
/** BE の SealGenerator の出力と同じ形。 */
const SEAL_SVG = '<svg xmlns="http://www.w3.org/2000/svg" width="100%" height="100%" viewBox="0 0 100 100">'
  + '<circle cx="50" cy="50" r="45" fill="none" stroke="#CC0000" stroke-width="3" opacity="0.85"/>'
  + `<text x="50" y="50" ${SEAL_TEXT}>山田</text></svg>`
const EVIL_SVG = '<svg xmlns="http://www.w3.org/2000/svg" width="100%" height="100%" viewBox="0 0 100 100" id="__NUXT_DATA__" '
  + 'class="fixed inset-0 z-50 bg-white" style="position:fixed;inset:0;width:100vw;height:100vh;background:#fff" onload="window.__xss=1">'
  + '<style>html { --sanitize-probe: 1 }</style><script>window.__xss=1</script>'
  + '<circle cx="50" cy="50" r="45" fill="none" stroke="#CC0000" stroke-width="3" opacity="0.85" onclick="window.__xss=1"/>'
  + `<text x="50" y="50" ${SEAL_TEXT}>悪印</text>`
  + '<image href="/sanitize-probe.png" width="100" height="100" onerror="window.__xss=1"/>'
  + '<foreignObject width="100" height="100"><form><input type="password"></form></foreignObject>'
  + '<a href="javascript:window.__xss=1"><circle cx="50" cy="50" r="40"/></a></svg>'

const SEALS = [
  { sealId: 11, variant: 'LAST_NAME', displayText: '正規の印', svgData: SEAL_SVG, createdAt: NOW, updatedAt: NOW },
  { sealId: 12, variant: 'FULL_NAME', displayText: '細工の印', svgData: EVIL_SVG, createdAt: NOW, updatedAt: NOW },
]

/** 印影 2 件（正規・細工）を持つ領域が、印影を見せつつ無害であることを確かめる。 */
async function expectSeals(page: Page, good: Locator, evil: Locator): Promise<void> {
  for (const [cell, text] of [[good, '山田'], [evil, '悪印']] as const) {
    await expect(cell.locator('svg text').first()).toHaveText(text)
    const box = await cell.locator('svg circle').first().boundingBox()
    expect(box!.width, `${text} の印影の幅`).toBeGreaterThan(15)
    expect(box!.height, `${text} の印影の高さ`).toBeGreaterThan(15)
  }
  // 正規の印影は属性も文字も欠けない。
  expect(await good.locator('svg').evaluate((svg, source) => {
    const expected = new DOMParser().parseFromString(source, 'text/html').querySelector('svg')!
    return svg.isEqualNode(expected)
  }, SEAL_SVG)).toBe(true)

  const found = await evil.locator('svg').first().evaluate((svg) => {
    const allowed = new Set('xmlns width height viewBox cx cy r fill stroke stroke-width opacity x y text-anchor dy font-size font-family font-weight'.split(' '))
    const problems: string[] = []
    const holder = svg.parentElement!.getBoundingClientRect()
    const rect = svg.getBoundingClientRect()
    if (rect.width > holder.width + 1 || rect.height > holder.height + 1) problems.push(`印影が枠より大きい: ${rect.width}x${rect.height}`)
    for (const el of [svg, ...svg.querySelectorAll('*')]) {
      if (!['svg', 'circle', 'text'].includes(el.tagName)) problems.push(`<${el.tagName}>`)
      for (const { name } of el.attributes) if (!allowed.has(name)) problems.push(`<${el.tagName} ${name}>`)
      if (['fixed', 'absolute', 'sticky'].includes(getComputedStyle(el).position)) problems.push(`<${el.tagName}> position`)
    }
    return problems
  })
  expect(found).toEqual([])
  expect(await page.evaluate(() => ({
    styleLeaked: getComputedStyle(document.documentElement).getPropertyValue('--sanitize-probe'),
    xss: Reflect.get(window, '__xss'),
  }))).toEqual({ styleLeaked: '', xss: undefined })
}

test('AC-10: 設定の印鑑一覧で印影が見え、細工した印影は無害', async ({ page }) => {
  await login(page)
  await mockApis(page, { [`users/${USER_ID}/seals`]: SEALS })
  await open(page, '/settings/seals')
  const cell = (name: string) => page.getByRole('tabpanel').locator('div.flex-col').filter({ hasText: name })
  await expect(page.getByText('細工の印', { exact: true })).toBeVisible({ timeout: 30_000 })
  await expectSeals(page, cell('正規の印'), cell('細工の印'))
})

test('AC-10: 回覧の押印で印影が見え、細工した印影は無害', async ({ page }) => {
  await login(page)
  const doc = {
    id: 41, scopeType: 'TEAM', scopeId: TEAM_ID, title: '検査回覧', body: '本文', status: 'ACTIVE', createdBy: 202, createdByName: '作成者',
    dueDate: null, stampDisplayStyle: 'STANDARD', totalRecipientCount: 1, stampedCount: 0, createdAt: NOW, updatedAt: NOW, priority: 'NORMAL',
    circulationMode: 'SIMULTANEOUS', completedAt: null, attachmentCount: 0, commentCount: 0, reminderEnabled: false, reminderIntervalHours: null, sequentialCount: null,
  }
  await mockApis(page, {
    [`users/${USER_ID}/seals`]: SEALS,
    [`teams/${TEAM_SLUG}/circulations`]: raw({ data: [doc], meta: { page: 0, size: 20, total: 1, totalPages: 1 } }),
    [`teams/${TEAM_ID}/circulations/41`]: doc,
    'circulations/41/recipients': [{
      id: 1, documentId: 41, userId: USER_ID, sortOrder: 1, status: 'PENDING', stampedAt: null, sealId: null, sealVariant: null,
      tiltAngle: null, isFlipped: null, createdAt: NOW, updatedAt: NOW,
    }],
  })
  await open(page, `/teams/${TEAM_SLUG}/circulation`)
  await page.getByTestId('circulation-item-41').click()
  await page.getByTestId('stamp-open').click()
  await expectSeals(page, page.getByTestId('stamp-seal-11'), page.getByTestId('stamp-seal-12'))
})

test('AC-10: ワークフローの承認で印影が見え、細工した印影は無害', async ({ page }) => {
  await login(page)
  await mockApis(page, {
    [`users/${USER_ID}/seals`]: SEALS,
    [`teams/${TEAM_ID}/workflow-requests/61`]: {
      id: 61, templateId: 1, scopeType: 'TEAM', scopeId: TEAM_ID, title: '検査申請', status: 'IN_PROGRESS', requestedBy: 202, requestedAt: NOW,
      currentStepOrder: 1, fieldValues: null, version: 1, sourceType: null, sourceId: null, createdAt: NOW, updatedAt: NOW, isSealRequired: true,
      steps: [{
        id: 1, requestId: 61, stepOrder: 1, status: 'IN_PROGRESS', approvalType: 'ALL', completedAt: null, createdAt: NOW,
        approvers: [{
          id: 1, requestStepId: 1, approverUserId: USER_ID, approverDisplayName: '検査 利用者', decision: 'PENDING', decisionAt: null,
          decisionComment: null, sealId: null, createdAt: NOW,
        }],
      }],
    },
  })
  await open(page, `/teams/${TEAM_SLUG}/workflows/61`)
  await page.getByRole('button', { name: '承認', exact: true }).click()
  const dialog = page.getByRole('dialog')
  await dialog.locator('.p-select').click()
  const option = (name: string) => page.getByRole('option').filter({ hasText: name })
  await expectSeals(page, option('正規の印'), option('細工の印'))
})
