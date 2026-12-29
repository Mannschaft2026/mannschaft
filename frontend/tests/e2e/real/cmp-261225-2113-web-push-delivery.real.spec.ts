/**
 * CMP-261225-2113 実機E2E: Web Push の実送信（AC-4）。
 *
 * 画面のログイン（新しい端末からのログイン）で BE が本人へ NEW_DEVICE_LOGIN 通知を作り、
 * NotificationDispatchService → WebPushService が登録済みの購読へ VAPID 署名付きの暗号化 push を送ることを、
 * ローカルの push サービス役（受け手）で確かめる。受け手は本文を購読の鍵で復号し（RFC 8291 aes128gcm）、
 * Authorization の VAPID JWT（RFC 8292・ES256）を VAPID 公開鍵で検証して、結果を received.jsonl に書く。
 *
 * - 外の push サービス（FCM 等）には届かない環境を前提に、購読の endpoint をローカルの受け手へ向ける。
 * - FE には購読導線（PushManager.subscribe）が無い（cmp-261029-0620-web-push.real.spec.ts 参照）ので、
 *   購読の登録は前提データとして API（POST /api/v1/push-subscriptions）で入れる。
 * - API を使うのは、前提（既知端末のセッションを1つ作るログイン・購読の登録）と後始末だけ。
 *   対象操作（ログイン画面での入力・送信）と結果の確認（通知一覧の表示）は画面で行う。
 *
 * 必要な環境変数（未設定なら skip）:
 *   PUSH_RECEIVER_URL  受け手の URL（例 http://127.0.0.1:18999）。BE から届くこと
 *   PUSH_RECEIVER_DIR  受け手の鍵（keys.json: ua_public / auth / vapid_public）と received.jsonl を置くディレクトリ
 *   E2E_MYSQL_USER / E2E_MYSQL_PASSWORD  後始末（今回作った通知・refresh token の削除）用
 *   BE は VAPID_PUBLIC_KEY / VAPID_PRIVATE_KEY に keys.json の vapid_public / vapid_private を設定して起動しておく。
 */
import { execSync } from 'node:child_process'
import { existsSync, readFileSync } from 'node:fs'
import { join } from 'node:path'
import { expect, test, type APIRequestContext } from '@playwright/test'
import { waitForHydration } from '../helpers/wait'

const BE = process.env.API_BASE_URL ?? 'http://localhost:8080'
const RECEIVER_URL = process.env.PUSH_RECEIVER_URL ?? ''
const RECEIVER_DIR = process.env.PUSH_RECEIVER_DIR ?? ''
const MYSQL_USER = process.env.E2E_MYSQL_USER ?? ''
const MYSQL_PASSWORD = process.env.E2E_MYSQL_PASSWORD ?? ''
const VALKEY_CONTAINER = process.env.E2E_VALKEY_CONTAINER ?? 'mannschaft-valkey'
/** 他の spec が使わない利用者（新しい端末の判定が他の spec のログインに左右されないように）。 */
const USER = {
  email: process.env.TEST_PUSH_USER_EMAIL ?? 'e2e-dummy-19@test.mannschaft.local',
  password: process.env.TEST_PUSH_USER_PASSWORD ?? 'TestPass2026!',
}
const RUN_TAG = `cmp2113_${Date.now().toString(36)}_${Math.random().toString(36).slice(2, 8)}`
const KNOWN_FINGERPRINT = `cmp2113-known-${RUN_TAG}`
const NEW_DEVICE_TITLE = '新しいデバイスからのログイン'

interface ReceivedPush {
  path: string
  content_encoding: string | null
  jwt_ok: boolean
  jwt_header?: { alg?: string }
  jwt_claims?: { aud?: string; exp?: number; sub?: string }
  jwt_error?: string
  decrypt_ok: boolean
  plaintext?: string
  decrypt_error?: string
}

interface PushPayload {
  title: string
  body: string
  data: { notification_id: number; action_url: string | null; priority: string }
}

function mysql(statement: string): void {
  const escaped = statement.replace(/"/g, '\\"')
  execSync(`docker exec mannschaft-mysql mysql -u${MYSQL_USER} -p${MYSQL_PASSWORD} mannschaft -e "${escaped}"`, {
    stdio: 'pipe',
  })
}

function deleteNewDeviceRateKey(userId: number): void {
  const windowStart = Math.floor(Date.now() / 1000 / 3600) * 3600
  execSync(`docker exec ${VALKEY_CONTAINER} redis-cli DEL mannschaft:rate:auth:new-device-login:u:${userId}:${windowStart}`, {
    stdio: 'pipe',
  })
}

function receivedFor(path: string): ReceivedPush[] {
  const file = join(RECEIVER_DIR, 'received.jsonl')
  if (!existsSync(file)) return []
  return readFileSync(file, 'utf8')
    .split('\n')
    .filter((line) => line.trim() !== '')
    .map((line) => JSON.parse(line) as ReceivedPush)
    .filter((row) => row.path === path)
}

async function apiLogin(request: APIRequestContext, deviceFingerprint: string): Promise<{ token: string; userId: number }> {
  const res = await request.post(`${BE}/api/v1/auth/login`, { data: { ...USER, deviceFingerprint } })
  expect(res.status(), '前提: 既知端末のログイン').toBe(200)
  const token = (await res.json())?.data?.accessToken as string
  const me = await request.get(`${BE}/api/v1/users/me`, { headers: { Authorization: `Bearer ${token}` } })
  expect(me.status()).toBe(200)
  return { token, userId: (await me.json())?.data?.id as number }
}

test.describe('CMP-261225-2113 AC-4: Web Push の実送信（ローカルの push サービス役で受ける）', () => {
  test.use({ storageState: { cookies: [], origins: [] } })
  test.setTimeout(180_000)

  test('画面から新しい端末でログインすると、暗号化された push が VAPID 署名付きで届き、復号した本文が画面の通知と一致する', async ({
    page,
    request,
  }) => {
    test.skip(!RECEIVER_URL || !RECEIVER_DIR, 'PUSH_RECEIVER_URL / PUSH_RECEIVER_DIR が未設定（ローカルの push 受け手が要る）')
    test.skip(!MYSQL_USER || !MYSQL_PASSWORD, '後始末用の E2E_MYSQL_USER / E2E_MYSQL_PASSWORD が未設定')
    const keys = JSON.parse(readFileSync(join(RECEIVER_DIR, 'keys.json'), 'utf8')) as {
      ua_public: string
      auth: string
      vapid_public: string
    }
    const pushPath = `/push/${RUN_TAG}`
    const endpoint = `${RECEIVER_URL}${pushPath}`

    // 前提: 既知端末のセッションを1つ作り（新しい端末の判定は既存セッションがあるときだけ働く）、購読を登録する。
    const known = await apiLogin(request, KNOWN_FINGERPRINT)
    deleteNewDeviceRateKey(known.userId)
    const sub = await request.post(`${BE}/api/v1/push-subscriptions`, {
      headers: { Authorization: `Bearer ${known.token}` },
      data: { endpoint, p256dhKey: keys.ua_public, authKey: keys.auth, userAgent: `jikki ${RUN_TAG}` },
    })
    expect(sub.status(), '前提: 購読の登録').toBeLessThan(300)

    try {
      // 対象操作: ログイン画面から入力・送信する（ブラウザの端末は既知端末と異なる）。
      await page.goto('/login')
      await waitForHydration(page)
      await page.locator('input#email').fill(USER.email)
      await page.locator('input[type="password"]').fill(USER.password)
      await page.getByRole('button', { name: 'ログイン', exact: true }).click()
      await page.waitForURL(/\/(my|dashboard)/, { timeout: 30_000 })

      // 受け手に届いた push を確かめる。
      await expect.poll(() => receivedFor(pushPath).length, { timeout: 60_000, intervals: [500, 1_000, 2_000] }).toBeGreaterThan(0)
      const [push] = receivedFor(pushPath)
      expect(push!.content_encoding, 'RFC 8291 の aes128gcm').toBe('aes128gcm')
      expect(push!.jwt_ok, `VAPID JWT が VAPID 公開鍵で検証できる: ${push!.jwt_error ?? ''}`).toBe(true)
      expect(push!.jwt_header?.alg).toBe('ES256')
      expect(push!.jwt_claims?.aud, 'aud は endpoint のオリジン（web-push はポートを含めない）').toBe(
        `${new URL(RECEIVER_URL).protocol}//${new URL(RECEIVER_URL).hostname}`,
      )
      expect(push!.decrypt_ok, `購読の鍵で本文を復号できる: ${push!.decrypt_error ?? ''}`).toBe(true)
      const payload = JSON.parse(push!.plaintext!) as PushPayload
      expect(payload.title).toBe(NEW_DEVICE_TITLE)
      expect(payload.data.action_url).toBe('/settings/security')
      expect(typeof payload.data.notification_id).toBe('number')

      // 画面: 通知一覧に、push と同じ題の通知が出ている。
      await page.goto('/notifications')
      await waitForHydration(page)
      await expect(page.getByText(NEW_DEVICE_TITLE).first()).toBeVisible({ timeout: 15_000 })
      if (process.env.E2E_SCREENSHOT_DIR) {
        await page.screenshot({ path: join(process.env.E2E_SCREENSHOT_DIR, 'ac4-web-push-notifications.png'), fullPage: true })
      }
    } finally {
      // 後始末: 購読・今回の通知・今回の refresh token・レート制限キーを消す（今回の利用者・今回の印に限る）。
      await request.delete(`${BE}/api/v1/push-subscriptions?endpoint=${encodeURIComponent(endpoint)}`, {
        headers: { Authorization: `Bearer ${known.token}` },
      })
      mysql(
        `DELETE FROM notifications WHERE user_id=${known.userId} AND notification_type='NEW_DEVICE_LOGIN'; ` +
          `DELETE FROM refresh_tokens WHERE user_id=${known.userId};`,
      )
      deleteNewDeviceRateKey(known.userId)
    }
  })
})
