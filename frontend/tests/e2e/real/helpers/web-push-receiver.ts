/**
 * 実機E2E 用のローカル push サービス役（受け手）。CMP-261225-2113 AC-4。
 *
 * BE（WebPushService / web-push 5.1.1）が購読の endpoint へ送る push を受け、
 * - 本文を購読の鍵で復号する（RFC 8291・Content-Encoding: aes128gcm、レコード構造は RFC 8188）
 * - Authorization の VAPID JWT（RFC 8292・`vapid t=<JWT>, k=<公開鍵>`）を、期待する VAPID 公開鍵で ES256 検証する
 * ことを行い、結果をメモリに貯める。依存は `node:crypto` と `node:http` だけ。
 *
 * 外の push サービス（FCM 等）へは届かない環境で、購読の endpoint をこの受け手へ向けて使う。
 */
import {
  createECDH,
  createPublicKey,
  createDecipheriv,
  hkdfSync,
  randomBytes,
  verify,
  type ECDH,
  type KeyObject,
} from 'node:crypto'
import { createServer, type IncomingMessage, type Server } from 'node:http'
import type { AddressInfo } from 'node:net'

/** 受け手が1件の push について記録する内容。 */
export interface ReceivedPush {
  path: string
  contentEncoding: string | null
  ttl: string | null
  jwtOk: boolean
  jwtHeader?: { alg?: string; typ?: string }
  jwtClaims?: { aud?: string; exp?: number; sub?: string }
  jwtError?: string
  decryptOk: boolean
  plaintext?: string
  decryptError?: string
}

/** 購読の鍵（ブラウザの PushSubscription が持つ値の役）。 */
export interface UserAgentKeys {
  ecdh: ECDH
  /** 非圧縮点 65 バイトの base64url（PushSubscription の p256dh）。 */
  p256dh: string
  /** 16 バイトの base64url（PushSubscription の auth）。 */
  auth: string
}

export interface WebPushReceiver {
  /** 受け手の基底 URL（例 http://127.0.0.1:43123）。購読の endpoint はこの下の任意のパス。 */
  readonly baseUrl: string
  readonly keys: UserAgentKeys
  /** 指定パスに届いた push（届いた順）。 */
  received(path: string): ReceivedPush[]
  close(): Promise<void>
}

export interface StartWebPushReceiverOptions {
  /** BE に設定した VAPID 公開鍵（非圧縮点 65 バイトの base64url）。JWT の検証に使う。 */
  vapidPublicKey: string
  /** 待ち受けるアドレス。既定 127.0.0.1。 */
  bindHost?: string
  /** endpoint に載せるホスト名（BE から届く名前）。既定は bindHost。 */
  advertisedHost?: string
}

const P256_POINT_LENGTH = 65
const AES128GCM_HEADER_MIN = 16 + 4 + 1
const GCM_TAG_LENGTH = 16

/** 購読の鍵を新しく作る。 */
export function generateUserAgentKeys(): UserAgentKeys {
  const ecdh = createECDH('prime256v1')
  ecdh.generateKeys()
  return { ecdh, p256dh: ecdh.getPublicKey('base64url', 'uncompressed'), auth: randomBytes(16).toString('base64url') }
}

/**
 * RFC 8291 の aes128gcm 本文を購読の鍵で復号し、平文を返す。
 * 本文は RFC 8188 のヘッダ（salt 16・rs 4・idlen 1・keyid＝送り手の一時公開鍵）とレコード列。
 */
export function decryptAes128gcm(body: Buffer, keys: Pick<UserAgentKeys, 'ecdh' | 'auth'>): Buffer {
  if (body.length < AES128GCM_HEADER_MIN) throw new Error(`本文が短すぎる（${body.length} バイト）`)
  const salt = body.subarray(0, 16)
  const rs = body.readUInt32BE(16)
  const idlen = body[20]!
  if (idlen !== P256_POINT_LENGTH) throw new Error(`keyid の長さが P-256 の非圧縮点でない（${idlen}）`)
  if (rs <= GCM_TAG_LENGTH + 1) throw new Error(`レコード長 rs が小さすぎる（${rs}）`)
  const senderPublic = body.subarray(21, 21 + idlen)
  const records = body.subarray(21 + idlen)
  if (records.length === 0) throw new Error('レコードが無い')

  const uaPublic = keys.ecdh.getPublicKey(null, 'uncompressed')
  const sharedSecret = keys.ecdh.computeSecret(senderPublic)
  const authSecret = Buffer.from(keys.auth, 'base64url')
  // RFC 8291 §3.4: IKM = HKDF(auth_secret, ecdh_secret, "WebPush: info" || 0x00 || ua_public || as_public, 32)
  const keyInfo = Buffer.concat([Buffer.from('WebPush: info\0', 'latin1'), uaPublic, senderPublic])
  const ikm = Buffer.from(hkdfSync('sha256', sharedSecret, authSecret, keyInfo, 32))
  // RFC 8188 §2.2・§2.3
  const cek = Buffer.from(hkdfSync('sha256', ikm, salt, Buffer.from('Content-Encoding: aes128gcm\0', 'latin1'), 16))
  const baseNonce = Buffer.from(hkdfSync('sha256', ikm, salt, Buffer.from('Content-Encoding: nonce\0', 'latin1'), 12))

  const plaintexts: Buffer[] = []
  for (let offset = 0, seq = 0; offset < records.length; offset += rs, seq++) {
    const record = records.subarray(offset, Math.min(offset + rs, records.length))
    const isLast = offset + rs >= records.length
    if (record.length <= GCM_TAG_LENGTH) throw new Error(`レコード ${seq} が短すぎる`)
    const nonce = Buffer.from(baseNonce)
    // nonce = base_nonce XOR seq（seq は 96 ビットのビッグエンディアン。下位 32 ビットで足りる）
    nonce.writeUInt32BE((nonce.readUInt32BE(8) ^ seq) >>> 0, 8)
    const decipher = createDecipheriv('aes-128-gcm', cek, nonce)
    decipher.setAuthTag(record.subarray(record.length - GCM_TAG_LENGTH))
    const padded = Buffer.concat([decipher.update(record.subarray(0, record.length - GCM_TAG_LENGTH)), decipher.final()])
    let end = padded.length - 1
    while (end >= 0 && padded[end] === 0) end--
    const delimiter = isLast ? 0x02 : 0x01
    if (end < 0 || padded[end] !== delimiter) throw new Error(`レコード ${seq} の区切り（0x0${delimiter}）が無い`)
    plaintexts.push(padded.subarray(0, end))
  }
  return Buffer.concat(plaintexts)
}

/** 非圧縮点（base64url）の P-256 公開鍵を KeyObject にする。 */
export function p256PublicKeyFromRaw(raw: string): KeyObject {
  const point = Buffer.from(raw, 'base64url')
  if (point.length !== P256_POINT_LENGTH || point[0] !== 0x04) throw new Error('P-256 の非圧縮点でない')
  return createPublicKey({
    key: { kty: 'EC', crv: 'P-256', x: point.subarray(1, 33).toString('base64url'), y: point.subarray(33).toString('base64url') },
    format: 'jwk',
  })
}

/**
 * RFC 8292 の Authorization（`vapid t=<JWT>, k=<公開鍵>`）を検証し、JWT のヘッダとクレームを返す。
 * k が期待する VAPID 公開鍵と一致し、署名が ES256（r||s 64 バイト）で検証でき、exp が未来かつ 24 時間以内であること。
 */
export function verifyVapidAuthorization(
  authorization: string,
  expectedVapidPublicKey: string,
  nowSeconds: number = Math.floor(Date.now() / 1000),
): { header: { alg?: string; typ?: string }; claims: { aud?: string; exp?: number; sub?: string } } {
  const match = /^vapid\s+t=([^,\s]+)\s*,\s*k=([^,\s]+)\s*$/i.exec(authorization)
  if (!match) throw new Error(`Authorization が "vapid t=…, k=…" の形でない: ${authorization.slice(0, 40)}`)
  const [, jwt, k] = match as unknown as [string, string, string]
  if (k !== expectedVapidPublicKey) throw new Error('k が期待する VAPID 公開鍵と一致しない')
  const parts = jwt.split('.')
  if (parts.length !== 3) throw new Error('JWT が3つの部分から成らない')
  const [h, p, s] = parts as [string, string, string]
  const header = JSON.parse(Buffer.from(h, 'base64url').toString('utf8')) as { alg?: string; typ?: string }
  const claims = JSON.parse(Buffer.from(p, 'base64url').toString('utf8')) as { aud?: string; exp?: number; sub?: string }
  if (header.alg !== 'ES256') throw new Error(`alg が ES256 でない: ${header.alg}`)
  const signature = Buffer.from(s, 'base64url')
  if (signature.length !== 64) throw new Error(`ES256 の署名長が 64 でない（${signature.length}）`)
  const ok = verify(
    'sha256',
    Buffer.from(`${h}.${p}`, 'ascii'),
    { key: p256PublicKeyFromRaw(expectedVapidPublicKey), dsaEncoding: 'ieee-p1363' },
    signature,
  )
  if (!ok) throw new Error('VAPID JWT の署名が VAPID 公開鍵で検証できない')
  if (typeof claims.exp !== 'number' || claims.exp <= nowSeconds) throw new Error('exp が過去か無い')
  if (claims.exp > nowSeconds + 24 * 3600) throw new Error('exp が 24 時間より先（RFC 8292 §2）')
  return { header, claims }
}

function readBody(req: IncomingMessage): Promise<Buffer> {
  return new Promise((resolve, reject) => {
    const chunks: Buffer[] = []
    req.on('data', (chunk: Buffer) => chunks.push(chunk))
    req.on('end', () => resolve(Buffer.concat(chunks)))
    req.on('error', reject)
  })
}

function errorMessage(e: unknown): string {
  return e instanceof Error ? e.message : String(e)
}

/** 受け手を空きポートで起動する。 */
export async function startWebPushReceiver(options: StartWebPushReceiverOptions): Promise<WebPushReceiver> {
  const bindHost = options.bindHost ?? '127.0.0.1'
  const advertisedHost = options.advertisedHost ?? bindHost
  const keys = generateUserAgentKeys()
  const store: ReceivedPush[] = []

  const server: Server = createServer((req, res) => {
    void (async () => {
      if (req.method !== 'POST') {
        res.writeHead(405).end()
        return
      }
      const body = await readBody(req)
      const record: ReceivedPush = {
        path: req.url ?? '',
        contentEncoding: req.headers['content-encoding'] ?? null,
        ttl: typeof req.headers.ttl === 'string' ? req.headers.ttl : null,
        jwtOk: false,
        decryptOk: false,
      }
      try {
        const { header, claims } = verifyVapidAuthorization(req.headers.authorization ?? '', options.vapidPublicKey)
        Object.assign(record, { jwtOk: true, jwtHeader: header, jwtClaims: claims })
      } catch (e) {
        record.jwtError = errorMessage(e)
      }
      try {
        record.plaintext = decryptAes128gcm(body, keys).toString('utf8')
        record.decryptOk = true
      } catch (e) {
        record.decryptError = errorMessage(e)
      }
      store.push(record)
      // RFC 8030 §5: 受け付けたら 201 Created
      res.writeHead(201, { 'Content-Length': '0' }).end()
    })().catch((e: unknown) => {
      res.writeHead(500).end(errorMessage(e))
    })
  })

  await new Promise<void>((resolve, reject) => {
    server.once('error', reject)
    server.listen(0, bindHost, () => resolve())
  })
  const { port } = server.address() as AddressInfo

  return {
    baseUrl: `http://${advertisedHost}:${port}`,
    keys,
    received: (path) => store.filter((row) => row.path === path),
    close: () => new Promise<void>((resolve, reject) => server.close((err) => (err ? reject(err) : resolve()))),
  }
}
