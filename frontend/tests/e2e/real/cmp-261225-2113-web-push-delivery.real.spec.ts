/**
 * CMP-261225-2113 実機E2E: Web Push の実送信（AC-4）。
 *
 * 画面のログイン（新しい端末からのログイン）で BE が本人へ NEW_DEVICE_LOGIN 通知を作り、
 * NotificationDispatchService → WebPushService が登録済みの購読へ VAPID 署名付きの暗号化 push を送ることを、
 * spec 自身が立てるローカルの push サービス役（helpers/web-push-receiver.ts）で確かめる。受け手は本文を購読の鍵で
 * 復号し（RFC 8291 aes128gcm）、Authorization の VAPID JWT（RFC 8292・ES256）を BE の VAPID 公開鍵で検証する。
 *
 * - 外の push サービス（FCM 等）には届かない環境を前提に、購読の endpoint をローカルの受け手へ向ける。
 * - FE には購読導線（PushManager.subscribe）が無い（cmp-261029-0620-web-push.real.spec.ts 参照）ので、
 *   購読の登録は前提データとして API（POST /api/v1/push-subscriptions）で入れる。
 * - API を使うのは、前提（既知端末のセッションを1つ作るログイン・購読の登録）と後始末だけ。
 *   対象操作（ログイン画面での入力・送信）と結果の確認（通知一覧の表示）は画面で行う。
 *
 * 必要な環境変数（未設定なら理由を出して skip）:
 *   E2E_VAPID_PUBLIC_KEY（無ければ VAPID_PUBLIC_KEY）  BE を起動したときの VAPID_PUBLIC_KEY と同じ値。
 *     BE に VAPID 鍵が無いと WebPushService は送信しない（警告ログのみ）ので、この spec では確かめられない。
 *     鍵の組は例えば次で作り、BE に VAPID_PUBLIC_KEY / VAPID_PRIVATE_KEY として渡す:
 *     node -e "const e=require('node:crypto').createECDH('prime256v1');e.generateKeys();console.log('VAPID_PUBLIC_KEY='+e.getPublicKey('base64url','uncompressed')+' VAPID_PRIVATE_KEY='+e.getPrivateKey('base64url'))"
 *   E2E_MYSQL_USER / E2E_MYSQL_PASSWORD  後始末（今回作った通知・refresh token の削除）用
 * 任意:
 *   PUSH_RECEIVER_BIND_HOST  受け手が待ち受けるアドレス（既定 127.0.0.1）
 *   PUSH_RECEIVER_HOST       購読の endpoint に載せるホスト名（既定は PUSH_RECEIVER_BIND_HOST）。BE がコンテナ内なら
 *                            BE から届く名前（例 host.docker.internal）にし、BIND_HOST を 0.0.0.0 にする
 */
import { execSync } from 'node:child_process'
import { join } from 'node:path'
import { expect, test, type APIRequestContext } from '@playwright/test'
import { waitForHydration } from '../helpers/wait'
import { startWebPushReceiver, type WebPushReceiver } from './helpers/web-push-receiver'

const BE = process.env.API_BASE_URL ?? 'http://localhost:8080'
const VAPID_PUBLIC_KEY = process.env.E2E_VAPID_PUBLIC_KEY ?? process.env.VAPID_PUBLIC_KEY ?? ''
const RECEIVER_BIND_HOST = process.env.PUSH_RECEIVER_BIND_HOST ?? '127.0.0.1'
const RECEIVER_HOST = process.env.PUSH_RECEIVER_HOST ?? RECEIVER_BIND_HOST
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
  test.skip(
    !VAPID_PUBLIC_KEY,
    'E2E_VAPID_PUBLIC_KEY（または VAPID_PUBLIC_KEY）が未設定: BE の VAPID 鍵が設定されていない環境では WebPushService が送信しないため、' +
      '実送信を確かめられない。BE を VAPID_PUBLIC_KEY / VAPID_PRIVATE_KEY 付きで起動し、同じ公開鍵を渡すこと',
  )

  let receiver: WebPushReceiver

  test.beforeAll(async () => {
    receiver = await startWebPushReceiver({
      vapidPublicKey: VAPID_PUBLIC_KEY,
      bindHost: RECEIVER_BIND_HOST,
      advertisedHost: RECEIVER_HOST,
    })
  })

  test.afterAll(async () => {
    await receiver?.close()
  })

  test('画面から新しい端末でログインすると、暗号化された push が VAPID 署名付きで届き、復号した本文が画面の通知と一致する', async ({
    page,
    request,
  }) => {
    test.skip(!MYSQL_USER || !MYSQL_PASSWORD, '後始末用の E2E_MYSQL_USER / E2E_MYSQL_PASSWORD が未設定')
    const pushPath = `/push/${RUN_TAG}`
    const endpoint = `${receiver.baseUrl}${pushPath}`
    const receiverUrl = new URL(receiver.baseUrl)

    // 前提: 既知端末のセッションを1つ作り（新しい端末の判定は既存セッションがあるときだけ働く）、購読を登録する。
    const known = await apiLogin(request, KNOWN_FINGERPRINT)
    deleteNewDeviceRateKey(known.userId)
    const sub = await request.post(`${BE}/api/v1/push-subscriptions`, {
      headers: { Authorization: `Bearer ${known.token}` },
      data: { endpoint, p256dhKey: receiver.keys.p256dh, authKey: receiver.keys.auth, userAgent: `jikki ${RUN_TAG}` },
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
      await expect
        .poll(() => receiver.received(pushPath).length, { timeout: 60_000, intervals: [500, 1_000, 2_000] })
        .toBeGreaterThan(0)
      const [push] = receiver.received(pushPath)
      expect(push!.contentEncoding, 'RFC 8291 の aes128gcm').toBe('aes128gcm')
      expect(push!.jwtOk, `VAPID JWT が VAPID 公開鍵で検証できる: ${push!.jwtError ?? ''}`).toBe(true)
      expect(push!.jwtHeader?.alg).toBe('ES256')
      expect(push!.jwtClaims?.aud, 'aud は endpoint のオリジン（web-push はポートを含めない）').toBe(
        `${receiverUrl.protocol}//${receiverUrl.hostname}`,
      )
      expect(push!.decryptOk, `購読の鍵で本文を復号できる: ${push!.decryptError ?? ''}`).toBe(true)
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
