// @vitest-environment node
/**
 * CMP-261225-2113 AC-4: 実機E2E のローカル push 受け手（tests/e2e/real/helpers/web-push-receiver.ts）の試験。
 *
 * - RFC 8291 Appendix A の試験ベクトルを復号できる（独立した正解との照合）
 * - web-push（BE の WebPushService）と同じ手順で暗号化・VAPID 署名した push を HTTP で受け、復号と JWT 検証に通る
 * - 鍵違い・改ざん・期限切れを見逃さない
 */
import { createCipheriv, createECDH, generateKeyPairSync, hkdfSync, randomBytes, sign, type KeyObject } from 'node:crypto'
import { afterEach, describe, expect, it } from 'vitest'
import {
  decryptAes128gcm,
  startWebPushReceiver,
  verifyVapidAuthorization,
  type UserAgentKeys,
  type WebPushReceiver,
} from '../../e2e/real/helpers/web-push-receiver'

/** web-push と同じ形の VAPID 鍵（公開鍵＝非圧縮点の base64url、署名用の KeyObject）。 */
function generateVapidKeys(): { publicKey: string; privateKey: KeyObject } {
  const { publicKey, privateKey } = generateKeyPairSync('ec', { namedCurve: 'P-256' })
  const jwk = publicKey.export({ format: 'jwk' })
  const point = Buffer.concat([Buffer.from([0x04]), Buffer.from(jwk.x!, 'base64url'), Buffer.from(jwk.y!, 'base64url')])
  return { publicKey: point.toString('base64url'), privateKey }
}

/** web-push（Encrypter / aes128gcm）と同じ手順の暗号化。1レコード・区切り 0x02。 */
function encryptAes128gcm(plaintext: Buffer, p256dh: string, auth: string, rs = 4096): Buffer {
  const sender = createECDH('prime256v1')
  sender.generateKeys()
  const senderPublic = sender.getPublicKey(null, 'uncompressed')
  const uaPublic = Buffer.from(p256dh, 'base64url')
  const salt = randomBytes(16)
  const keyInfo = Buffer.concat([Buffer.from('WebPush: info\0', 'latin1'), uaPublic, senderPublic])
  const ikm = Buffer.from(hkdfSync('sha256', sender.computeSecret(uaPublic), Buffer.from(auth, 'base64url'), keyInfo, 32))
  const cek = Buffer.from(hkdfSync('sha256', ikm, salt, Buffer.from('Content-Encoding: aes128gcm\0', 'latin1'), 16))
  const nonce = Buffer.from(hkdfSync('sha256', ikm, salt, Buffer.from('Content-Encoding: nonce\0', 'latin1'), 12))
  const cipher = createCipheriv('aes-128-gcm', cek, nonce)
  const ciphertext = Buffer.concat([cipher.update(Buffer.concat([plaintext, Buffer.from([0x02])])), cipher.final(), cipher.getAuthTag()])
  const header = Buffer.alloc(21)
  salt.copy(header, 0)
  header.writeUInt32BE(rs, 16)
  header[20] = senderPublic.length
  return Buffer.concat([header, senderPublic, ciphertext])
}

/** RFC 8292 の Authorization（web-push の VAPID JWT と同じ ES256・r||s）。 */
function vapidAuthorization(audience: string, vapid: { publicKey: string; privateKey: KeyObject }, exp: number): string {
  const enc = (value: object) => Buffer.from(JSON.stringify(value)).toString('base64url')
  const signingInput = `${enc({ typ: 'JWT', alg: 'ES256' })}.${enc({ aud: audience, exp, sub: 'mailto:admin@example.com' })}`
  const signature = sign('sha256', Buffer.from(signingInput), { key: vapid.privateKey, dsaEncoding: 'ieee-p1363' })
  return `vapid t=${signingInput}.${signature.toString('base64url')}, k=${vapid.publicKey}`
}

const nowSeconds = () => Math.floor(Date.now() / 1000)

describe('decryptAes128gcm', () => {
  it('RFC 8291 Appendix A の試験ベクトルを復号できる', () => {
    const ecdh = createECDH('prime256v1')
    ecdh.setPrivateKey(Buffer.from('q1dXpw3UpT5VOmu_cf_v6ih07Aems3njxI-JWgLcM94', 'base64url'))
    expect(ecdh.getPublicKey('base64url', 'uncompressed')).toBe(
      'BCVxsr7N_eNgVRqvHtD0zTZsEc6-VV-JvLexhqUzORcxaOzi6-AYWXvTBHm4bjyPjs7Vd8pZGH6SRpkNtoIAiw4',
    )
    const body = Buffer.from(
      'DGv6ra1nlYgDCS1FRnbzlwAAEABBBP4z9KsN6nGRTbVYI_c7VJSPQTBtkgcy27mlmlMoZIIgDll6e3vCYLocInmYWAmS6TlzAC8wEqKK6PBru3jl7A_yl95bQpu6cVPTpK4Mqgkf1CXztLVBSt2Ks3oZwbuwXPXLWyouBWLVWGNWQexSgSxsj_Qulcy4a-fN',
      'base64url',
    )
    expect(decryptAes128gcm(body, { ecdh, auth: 'BTBZMqHH6r4Tts7J_aSIgg' }).toString('utf8')).toBe(
      'When I grow up, I want to be a watermelon',
    )
  })

  it('改ざんした本文は復号に失敗する', () => {
    const ecdh = createECDH('prime256v1')
    ecdh.generateKeys()
    const keys: Pick<UserAgentKeys, 'ecdh' | 'auth'> = { ecdh, auth: randomBytes(16).toString('base64url') }
    const body = encryptAes128gcm(Buffer.from('{"title":"x"}'), ecdh.getPublicKey('base64url', 'uncompressed'), keys.auth)
    body.writeUInt8(body.readUInt8(body.length - 1) ^ 0x01, body.length - 1)
    expect(() => decryptAes128gcm(body, keys)).toThrow()
  })
})

describe('verifyVapidAuthorization', () => {
  const vapid = generateVapidKeys()

  it('ES256 の署名と k と exp を検証して、ヘッダとクレームを返す', () => {
    const exp = nowSeconds() + 12 * 3600
    const result = verifyVapidAuthorization(vapidAuthorization('http://127.0.0.1', vapid, exp), vapid.publicKey)
    expect(result.header.alg).toBe('ES256')
    expect(result.claims).toMatchObject({ aud: 'http://127.0.0.1', exp })
  })

  it('別の VAPID 鍵で署名した JWT は通さない（k を書き換えても署名で落ちる）', () => {
    const other = generateVapidKeys()
    const forged = vapidAuthorization('http://127.0.0.1', other, nowSeconds() + 3600).replace(other.publicKey, vapid.publicKey)
    expect(() => verifyVapidAuthorization(forged, vapid.publicKey)).toThrow(/署名/)
    expect(() =>
      verifyVapidAuthorization(vapidAuthorization('http://127.0.0.1', other, nowSeconds() + 3600), vapid.publicKey),
    ).toThrow(/k が/)
  })

  it('期限切れと 24 時間より先の exp は通さない', () => {
    expect(() => verifyVapidAuthorization(vapidAuthorization('a', vapid, nowSeconds() - 1), vapid.publicKey)).toThrow(/exp/)
    expect(() =>
      verifyVapidAuthorization(vapidAuthorization('a', vapid, nowSeconds() + 25 * 3600), vapid.publicKey),
    ).toThrow(/24 時間/)
  })
})

describe('startWebPushReceiver', () => {
  let receiver: WebPushReceiver | undefined

  afterEach(async () => {
    await receiver?.close()
    receiver = undefined
  })

  it('web-push と同じ手順で送った push を受け、復号と VAPID 検証に通る', async () => {
    const vapid = generateVapidKeys()
    receiver = await startWebPushReceiver({ vapidPublicKey: vapid.publicKey })
    const payload = JSON.stringify({ title: '新しいデバイスからのログイン', body: 'b', data: { notification_id: 1 } })
    const origin = new URL(receiver.baseUrl)

    const res = await fetch(`${receiver.baseUrl}/push/abc`, {
      method: 'POST',
      headers: {
        'Content-Encoding': 'aes128gcm',
        TTL: '2419200',
        Authorization: vapidAuthorization(`${origin.protocol}//${origin.hostname}`, vapid, nowSeconds() + 12 * 3600),
      },
      body: new Uint8Array(encryptAes128gcm(Buffer.from(payload, 'utf8'), receiver.keys.p256dh, receiver.keys.auth)),
    })

    expect(res.status).toBe(201)
    const [push] = receiver.received('/push/abc')
    expect(push).toMatchObject({ contentEncoding: 'aes128gcm', ttl: '2419200', jwtOk: true, decryptOk: true, plaintext: payload })
    expect(push!.jwtClaims?.aud).toBe('http://127.0.0.1')
    expect(receiver.received('/push/other')).toEqual([])
  })

  it('VAPID 鍵が違う push は jwtOk=false として記録する（黙って通さない）', async () => {
    receiver = await startWebPushReceiver({ vapidPublicKey: generateVapidKeys().publicKey })
    const other = generateVapidKeys()
    await fetch(`${receiver.baseUrl}/push/x`, {
      method: 'POST',
      headers: { 'Content-Encoding': 'aes128gcm', Authorization: vapidAuthorization('a', other, nowSeconds() + 3600) },
      body: new Uint8Array(encryptAes128gcm(Buffer.from('p'), receiver.keys.p256dh, receiver.keys.auth)),
    })
    const [push] = receiver.received('/push/x')
    expect(push).toMatchObject({ jwtOk: false, decryptOk: true, plaintext: 'p' })
    expect(push!.jwtError).toMatch(/k が/)
  })
})
