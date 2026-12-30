/**
 * 送信 Webhook の実機 E2E 用の HTTPS 受信先（CMP-261225-1649）。
 *
 * 受けたヘッダーと本文の生バイト（Base64）を JSON Lines のファイルへ1件1行で残し、応答は宛先のパスごとに外から切り替える。
 * 操作の口は 127.0.0.1 だけで待つ。
 *   GET  /records?path=/x   記録（配列）
 *   PUT  /mode              {"path":"/x","status":500,"delayMs":0,"location":"https://..."}（path を省くと既定の応答）
 *
 * 環境変数: RECEIVER_HOST・RECEIVER_PORT（HTTPS）、RECEIVER_CONTROL_PORT、RECEIVER_CERT・RECEIVER_KEY、RECEIVER_LOG
 */
import { appendFileSync, existsSync, readFileSync } from 'node:fs'
import http from 'node:http'
import https from 'node:https'

const { RECEIVER_HOST, RECEIVER_PORT, RECEIVER_CONTROL_PORT, RECEIVER_CERT, RECEIVER_KEY, RECEIVER_LOG } = process.env
const modes = new Map([['', { status: 200 }]])

const readBody = async (req) => {
  const chunks = []
  for await (const chunk of req) chunks.push(chunk)
  return Buffer.concat(chunks)
}

https.createServer({ cert: readFileSync(RECEIVER_CERT), key: readFileSync(RECEIVER_KEY) }, async (req, res) => {
  const body = await readBody(req)
  const mode = modes.get(req.url) ?? modes.get('')
  appendFileSync(RECEIVER_LOG, `${JSON.stringify({
    at: new Date().toISOString(), method: req.method, path: req.url, headers: req.headers,
    bodyBase64: body.toString('base64'), answered: mode.status,
  })}\n`)
  if (mode.delayMs) await new Promise((resolve) => setTimeout(resolve, mode.delayMs))
  res.writeHead(mode.status, mode.location ? { Location: mode.location } : {})
  res.end('receiver-response-body')
}).listen(Number(RECEIVER_PORT), RECEIVER_HOST)

http.createServer(async (req, res) => {
  const url = new URL(req.url, 'http://127.0.0.1')
  if (req.method === 'PUT' && url.pathname === '/mode') {
    const { path = '', ...mode } = JSON.parse((await readBody(req)).toString('utf8'))
    modes.set(path, mode)
    res.end('{}')
    return
  }
  const path = url.searchParams.get('path')
  const records = existsSync(RECEIVER_LOG)
    ? readFileSync(RECEIVER_LOG, 'utf8').split('\n').filter(Boolean).map((line) => JSON.parse(line))
    : []
  res.setHeader('Content-Type', 'application/json')
  res.end(JSON.stringify(path ? records.filter((r) => r.path === path) : records))
}).listen(Number(RECEIVER_CONTROL_PORT), '127.0.0.1')
