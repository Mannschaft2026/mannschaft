import { expect } from '@playwright/test'
import type { APIResponse, Locator, Page, Response } from '@playwright/test'

/**
 * パスキー登録・削除前の再認証（CMP-261021-1338）の E2E 共通手順。
 * 削除は用途 PASSKEY_MANAGE、登録は PASSKEY_REGISTER の再認証（5分以内・同一セッション・1回限り）が無いと 403 AUTH_087。
 * CDP 仮想認証器は hasUserVerification=true / isUserVerified=true で UV 必須の assertion を満たす。
 */

export interface ReauthOptions {
  /** BE のオリジン（例: http://localhost:8080）。 */
  apiBase: string
  /** E2E ユーザーの現在のパスワード（パスワード手段の再認証に使う。2FA 無効の前提）。 */
  password: string
}

/**
 * 用途 PASSKEY_MANAGE の再認証を API で行う（フラグは 5 分・同一セッション・1 回限り。削除で消費される）。
 * パスキー保有者はパスキー（UV 必須）、パスワードのみの利用者は /reauthenticate-factor。FE オリジンのページ上で呼ぶこと。
 */
export async function reauthenticateForPasskeyManage(page: Page, opts: ReauthOptions): Promise<void> {
  const { apiBase, password } = opts
  const methodRes = await page.request.get(`${apiBase}/api/v1/auth/webauthn/reauthenticate-method`)
  expect(methodRes.ok(), `reauthenticate-method 失敗: ${methodRes.status()}`).toBeTruthy()
  const method = (await methodRes.json()).data?.method as string

  if (method === 'PASSWORD') {
    const res = await page.request.post(`${apiBase}/api/v1/auth/webauthn/reauthenticate-factor`, {
      data: { currentPassword: password },
    })
    expect(res.ok(), `reauthenticate-factor 失敗: ${res.status()} ${await res.text()}`).toBeTruthy()
    return
  }
  if (method !== 'PASSKEY') {
    throw new Error(`E2E ユーザーの再認証手段 ${method} は未対応（2FA 無効・パスワードありのユーザーを使うこと）`)
  }

  const beginRes = await page.request.post(`${apiBase}/api/v1/auth/webauthn/reauthenticate-begin`, {
    data: { purpose: 'PASSKEY_MANAGE' },
  })
  expect(beginRes.ok(), `reauthenticate-begin 失敗: ${beginRes.status()} ${await beginRes.text()}`).toBeTruthy()
  const begin = (await beginRes.json()).data as { challenge: string; rpId: string; allowCredentials: string[]; timeout: number }

  const assertion = await page.evaluate(
    async (opts: { challenge: string; rpId: string; allowCredentials: string[]; timeout: number }) => {
      function b64urlToBuf(b64url: string): ArrayBuffer {
        const b64 = b64url.replace(/-/g, '+').replace(/_/g, '/')
        const binary = atob(b64)
        const bytes = new Uint8Array(binary.length)
        for (let i = 0; i < binary.length; i++) bytes[i] = binary.charCodeAt(i)
        return bytes.buffer
      }
      function bufToB64url(buffer: ArrayBuffer): string {
        const bytes = new Uint8Array(buffer)
        let binary = ''
        for (let i = 0; i < bytes.byteLength; i++) binary += String.fromCharCode(bytes[i]!)
        return btoa(binary).replace(/\+/g, '-').replace(/\//g, '_').replace(/=/g, '')
      }
      const cred = (await navigator.credentials.get({
        publicKey: {
          challenge: b64urlToBuf(opts.challenge),
          rpId: opts.rpId,
          timeout: opts.timeout || 300000,
          userVerification: 'required',
          allowCredentials: opts.allowCredentials.map((id) => ({ type: 'public-key' as const, id: b64urlToBuf(id) })),
        },
      })) as PublicKeyCredential
      const resp = cred.response as AuthenticatorAssertionResponse
      return {
        credentialId: bufToB64url(cred.rawId),
        authenticatorData: bufToB64url(resp.authenticatorData),
        clientDataJson: bufToB64url(resp.clientDataJSON),
        signature: bufToB64url(resp.signature),
        // rpIdHash(32) + flags(1) + signCount(4, big-endian)
        signCount: new DataView(resp.authenticatorData).getUint32(33, false),
      }
    },
    begin,
  )
  const completeRes = await page.request.post(`${apiBase}/api/v1/auth/webauthn/reauthenticate-complete`, { data: assertion })
  expect(completeRes.ok(), `reauthenticate-complete 失敗: ${completeRes.status()} ${await completeRes.text()}`).toBeTruthy()
}

/**
 * 登録済みの資格情報をすべて削除する（削除ごとに再認証が要る）。仮想認証器が生きているうちに呼ぶこと
 * （認証器を外した後は、残ったパスキーでの再認証ができず削除できない）。
 */
export async function deleteAllCredentials(page: Page, opts: ReauthOptions): Promise<void> {
  const { apiBase } = opts
  const credsRes = await page.request.get(`${apiBase}/api/v1/auth/webauthn/credentials`)
  expect(credsRes.ok(), `credentials 取得失敗: ${credsRes.status()}`).toBeTruthy()
  const creds: { id: number }[] = ((await credsRes.json()).data) ?? []
  for (const cred of creds) {
    await reauthenticateForPasskeyManage(page, opts)
    const del = await page.request.delete(`${apiBase}/api/v1/auth/webauthn/credentials/${cred.id}`)
    expect(del.ok(), `credentials 削除失敗: ${del.status()}`).toBeTruthy()
  }
}


/** 実機試験専用のメール受信箱から、今回の追加確認コードを読む。 */
export async function waitForPasskeyRegistrationCode(page: Page, email: string, sentAt: number): Promise<string> {
  const inboxUrl = process.env.MAIL_INBOX_URL ?? 'http://127.0.0.1:4599/inbox'
  let code = ''
  await expect.poll(async () => {
    const response = await page.request.get(inboxUrl)
    if (!response.ok()) return false
    const mail = (await response.json() as { to?: string[]; at: string; subject?: string; html?: string }[])
      .filter(item => item.to?.includes(email) && Date.parse(item.at) >= sentAt
        && item.subject?.includes('パスキー追加の確認コード'))
      .at(-1)
    code = mail?.html?.replace(/<[^>]+>/g, ' ').match(/\b\d{6}\b/)?.[0] ?? ''
    return Boolean(code)
  }, { timeout: 30_000, message: '試験用受信箱にパスキー追加のメールが届くこと' }).toBe(true)
  return code
}

async function sendRegistrationMail(send: () => Promise<APIResponse | Response>): Promise<number> {
  let sentAt = Date.now()
  let sent = await send()
  if (sent.status() === 429) {
    const retryAfter = Number((await sent.headers())['retry-after'])
    if (retryAfter > 0 && retryAfter <= 60) {
      await new Promise(resolve => setTimeout(resolve, retryAfter * 1000 + 500))
      sentAt = Date.now()
      sent = await send()
    }
  }
  expect(sent.ok(), `パスキー追加のメール送信: ${sent.status()}`).toBeTruthy()
  return sentAt
}

export async function fillPasskeyOtpFields(dialog: Locator, code: string): Promise<void> {
  const inputs = dialog.getByTestId('passkey-reauth-otp').locator('input')
  await expect(inputs).toHaveCount(6)
  for (const [index, digit] of [...code].entries()) {
    await inputs.nth(index).fill(digit)
  }
}

export async function fillPasskeyRegistrationCode(page: Page, dialog: Locator, email: string): Promise<void> {
  const sentAt = await sendRegistrationMail(async () => {
    const [response] = await Promise.all([
      page.waitForResponse(result => new URL(result.url()).pathname.endsWith('/reauthenticate-email-otp')),
      dialog.getByTestId('passkey-reauth-send-email').click(),
    ])
    return response
  })
  const code = await waitForPasskeyRegistrationCode(page, email, sentAt)
  await fillPasskeyOtpFields(dialog, code)
}

export async function reauthenticateForPasskeyRegistration(page: Page, opts: ReauthOptions & { email: string }): Promise<void> {
  const base = `${opts.apiBase}/api/v1/auth/webauthn`
  const sentAt = await sendRegistrationMail(() => page.request.post(`${base}/reauthenticate-email-otp?forRegistration=true`))
  const code = await waitForPasskeyRegistrationCode(page, opts.email, sentAt)
  const verified = await page.request.post(`${base}/reauthenticate-factor?forRegistration=true`, {
    data: { currentPassword: opts.password, method: 'EMAIL', code },
  })
  expect(verified.ok(), `パスキー追加の本人確認: ${verified.status()}`).toBeTruthy()
}
