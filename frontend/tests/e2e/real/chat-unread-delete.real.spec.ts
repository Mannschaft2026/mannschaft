import path from 'node:path'
import { test, expect, type BrowserContext, type WebSocketRoute } from '@playwright/test'
import { assertChatUnreadIsolation } from './helpers/chat-unread-isolation'
import {
  API, RUN, apiAs, createActor, createTeam, gotoAndHydrate, joinAsMember, must, openAs, writeAssets,
  type Actor, type Scope,
} from './helpers/n1p1-world'

/**
 * CMP-261113-0111 AC-1/8: 別会員が削除した投稿の未読バッジが、パネル未開封の画面でも消える。
 * モック・手動リロード・閲覧者の既読操作は使わない。投稿と削除は送信者の画面から行う。
 * 専用設定: playwright-chat-unread.config.ts。接続環境変数は helpers/chat-unread-isolation.ts を参照。
 * API/SQL は専用利用者の登録・有効化、チーム/参加/チャンネルの前提作成、後始末だけに使う。
 */
// 通常の real 設定から直接指定されても、試験収集時に共有既定値を拒否する。
assertChatUnreadIsolation()

const actors: Actor[] = []
const contexts: BrowserContext[] = []
const ledger = path.resolve('tests/e2e/.auth', `chat-unread-${RUN}.json`)
let team: Scope | undefined
let outsiderTeam: Scope | undefined
let channelId: number | undefined

test.afterAll(async () => {
  const failures: string[] = []
  for (const context of contexts) {
    try {
      await context.close()
    } catch (error) {
      failures.push(`ブラウザ終了: ${String(error)}`)
    }
  }
  const cleanup = async (actor: Actor, endpoint: string, body?: unknown) => {
    try {
      const result = await apiAs(actor, 'DELETE', endpoint, body)
      if (![200, 204, 404].includes(result.status)) failures.push(`${endpoint}: ${result.status}`)
    } catch (error) {
      failures.push(`${endpoint}: ${String(error)}`)
    }
  }
  const owner = actors[0]
  if (owner && channelId) await cleanup(owner, `/api/v1/chat/channels/${channelId}`)
  if (owner && team) {
    // 別チームの利用者は対象チームへ一度も所属させず、除名APIも呼ばない。
    for (const member of actors.slice(1, 3)) await cleanup(owner, `/api/v1/teams/${team.slug}/members/${member.id}`)
    await cleanup(owner, `/api/v1/teams/${team.slug}`)
  }
  if (actors[3] && outsiderTeam) await cleanup(actors[3], `/api/v1/teams/${outsiderTeam.slug}`)
  if (failures.length === 0) {
    writeAssets([], ledger)
    for (const actor of [...actors].reverse()) await cleanup(actor, '/api/v1/users/me', { currentPassword: actor.password })
  }
  if (failures.length) throw new Error(`専用 fixture の後始末に失敗: ${failures.join('; ')}`)
})

test('別会員が未読投稿を削除すると、パネル未開封の一覧が通知・再接続で追いつく', async ({ browser }, testInfo) => {
  for (const label of ['UnreadOwner', 'UnreadSender', 'UnreadViewer', 'UnreadOutsider']) actors.push(await createActor(label))
  const [owner, sender, viewer, outsider] = actors as [Actor, Actor, Actor, Actor]
  team = await createTeam(owner, `未読削除専用 ${RUN}`, 'MEMBERS_AND_ABOVE', ledger)
  outsiderTeam = await createTeam(outsider, `別チーム専用 ${RUN}`, 'MEMBERS_AND_ABOVE', ledger)
  for (const member of [sender, viewer]) await joinAsMember('teams', owner, team.slug, member)
  const created = await must(owner, 'POST', '/api/v1/chat/channels', {
    channelType: 'TEAM_PUBLIC', teamId: team.numericId, name: `未読削除 ${RUN}`, memberUserIds: [sender.id, viewer.id],
  })
  channelId = created.data.id
  const viewerSession = await openAs(browser, viewer)
  contexts.push(viewerSession.context)
  const viewerPanelRequests: string[] = []
  viewerSession.page.on('request', (request) => {
    const url = new URL(request.url())
    if (url.pathname === `/api/v1/chat/channels/${channelId}/messages`
      || url.pathname === `/api/v1/chat/channels/${channelId}/read`) viewerPanelRequests.push(`${request.method()} ${url.pathname}`)
  })
  await gotoAndHydrate(viewerSession.page, `/teams/${team.slug}/chat`)
  const row = viewerSession.page.getByTestId(`chat-channel-${channelId}`)
  await expect(row).toBeVisible()
  const badge = row.getByTestId('chat-channel-unread')
  await expect(badge).toHaveCount(0)
  await expect(viewerSession.page.getByTestId('team-chat-input')).toHaveCount(0)

  const senderSession = await openAs(browser, sender, `/teams/${team.slug}/chat`)
  contexts.push(senderSession.context)
  await senderSession.page.getByTestId(`chat-channel-${channelId}`).click()
  const input = senderSession.page.getByTestId('team-chat-input')
  await expect(input).toBeVisible()
  const body = `別会員が削除する未読投稿 ${RUN}`
  await input.fill(body)
  const [sent] = await Promise.all([
    senderSession.page.waitForResponse((response) => response.request().method() === 'POST'
      && new URL(response.url()).pathname === `/api/v1/chat/channels/${channelId}/messages`),
    input.press('Enter'),
  ])
  expect(sent.status()).toBe(201)
  const messageId = (await sent.json()).data.id as number
  await expect(badge).toBeVisible()
  await expect(badge).toHaveText('1')
  const bellButton = viewerSession.page.getByRole('button', { name: '通知', exact: true })
  const bellTotal = bellButton.locator('..').locator('.p-badge')
  await bellButton.click()
  const bellChatRow = viewerSession.page.getByRole('dialog').getByRole('button', { name: /チャット/ })
  await expect(bellChatRow).toHaveAccessibleName(/チャット\s*1$/)
  await expect(bellTotal).toHaveText(/^[1-9]\d*$/)
  const totalWithUnread = Number(await bellTotal.innerText())
  await viewerSession.page.screenshot({ path: testInfo.outputPath('未読1件.png'), fullPage: true })

  // AC-5: 未読が実在する間に、別チームの未参加会員から正式なchannel query付きURLを直接開く。
  const outsiderSession = await openAs(browser, outsider)
  contexts.push(outsiderSession.context)
  const denied = outsiderSession.page.waitForResponse((response) => response.request().method() === 'GET'
    && new URL(response.url()).pathname === `/api/v1/teams/${team!.slug}`)
  await gotoAndHydrate(outsiderSession.page, `/teams/${team.slug}/chat?channel=${channelId}`)
  expect([403, 404]).toContain((await denied).status())
  await expect(outsiderSession.page.getByTestId('scope-not-found')).toBeVisible()
  await expect(outsiderSession.page.getByTestId(`chat-channel-${channelId}`)).toHaveCount(0)
  await expect(outsiderSession.page.getByTestId('team-chat-input')).toHaveCount(0)
  await expect(outsiderSession.page.getByTestId('chat-channel-unread')).toHaveCount(0)
  await expect(outsiderSession.page.getByText(team.name, { exact: true })).toHaveCount(0)
  await expect(outsiderSession.page.getByText(body, { exact: true })).toHaveCount(0)
  await outsiderSession.page.screenshot({ path: testInfo.outputPath('別チームからのURL直接遷移.png'), fullPage: true })

  const message = senderSession.page.getByTestId('chat-message').filter({ hasText: body })
  await expect(message).toBeVisible()
  await message.hover()
  const [deleted] = await Promise.all([
    senderSession.page.waitForResponse((response) => response.request().method() === 'DELETE'
      && new URL(response.url()).pathname === `/api/v1/chat/messages/${messageId}`),
    message.getByTestId('chat-message-delete').click(),
  ])
  expect(deleted.status()).toBe(204)
  await expect(badge).toHaveCount(0)
  // モーダルは別のブラウザ文脈がフォーカスを取ると閉じる。開き直す前に常時表示の総数を確認する。
  if (totalWithUnread === 1) {
    await expect(bellTotal).toHaveCount(0)
  } else {
    await expect(bellTotal).toHaveText(String(totalWithUnread - 1))
  }
  if (!await bellChatRow.isVisible()) await bellButton.click()
  await expect(bellChatRow).toHaveAccessibleName(/チャット\s*なし$/)
  await expect(row).toBeVisible()
  await expect(viewerSession.page.getByTestId('team-chat-input')).toHaveCount(0)
  expect(viewerPanelRequests).toEqual([])
  expect([...viewerSession.apiOrigins]).toEqual([new URL(API).origin])
  await viewerSession.page.screenshot({ path: testInfo.outputPath('削除後未読0件.png'), fullPage: true })

  // AC-8: 別文脈の実接続を切り、削除通知を取り逃しても再接続時の再取得で追いつく。
  // 接続時はソケットを実サーバーに接続し、フレームには手を加えない。
  const reconnectingViewer = await openAs(browser, viewer)
  contexts.push(reconnectingViewer.context)
  const liveSockets: WebSocketRoute[] = []
  let disconnected = false
  await reconnectingViewer.page.routeWebSocket(
    url => url.host === new URL(API).host && url.pathname === '/ws/websocket',
    async socket => {
      if (disconnected) {
        await socket.close({ code: 1013 })
      } else {
        socket.connectToServer()
        liveSockets.push(socket)
      }
    },
  )
  await gotoAndHydrate(reconnectingViewer.page, `/teams/${team.slug}/chat`)
  const reconnectingRow = reconnectingViewer.page.getByTestId(`chat-channel-${channelId}`)
  const reconnectingBadge = reconnectingRow.getByTestId('chat-channel-unread')
  await expect(reconnectingRow).toBeVisible()
  await expect.poll(() => liveSockets.length).toBeGreaterThan(0)
  const missedBody = `再接続中に削除する未読投稿 ${RUN}`
  await input.fill(missedBody)
  await input.press('Enter')
  await expect(reconnectingBadge).toHaveText('1')

  disconnected = true
  const connectionsBeforeDelete = liveSockets.length
  await Promise.all(liveSockets.map(socket => socket.close({ code: 1013 })))
  const missedMessage = senderSession.page.getByTestId('chat-message').filter({ hasText: missedBody })
  await missedMessage.hover()
  const [missedDeletion] = await Promise.all([
    senderSession.page.waitForResponse(response => response.request().method() === 'DELETE'
      && /^\/api\/v1\/chat\/messages\/\d+$/.test(new URL(response.url()).pathname)),
    missedMessage.getByTestId('chat-message-delete').click(),
  ])
  expect(missedDeletion.status()).toBe(204)
  await expect(missedMessage).toHaveCount(0)
  await expect(reconnectingBadge).toHaveText('1')
  disconnected = false
  await expect.poll(() => liveSockets.length, { timeout: 30_000 }).toBeGreaterThan(connectionsBeforeDelete)
  await expect(reconnectingBadge).toHaveCount(0)
  await expect(reconnectingViewer.page.getByTestId('team-chat-input')).toHaveCount(0)
  await reconnectingViewer.page.screenshot({ path: testInfo.outputPath('再接続後未読0件.png'), fullPage: true })
})
