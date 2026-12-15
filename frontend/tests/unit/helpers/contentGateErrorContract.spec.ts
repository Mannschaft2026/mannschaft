// @vitest-environment node
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { describe, expect, it } from 'vitest'
import { tokenizeJava } from './beAbsenceReasons'
import { CONTENT_GATE_NOT_FOUND_CODE } from '~/utils/contentGateErrors'

/**
 * CMP-261205-0005: gate-check の 404 判定に使う FE の定数が、BE の PaymentErrorCode.CONTENT_NOT_FOUND の
 * ワイヤ上のコードと一致することを担保する（spec のモックが enum 名 'CONTENT_NOT_FOUND' を返していて、
 * 実 BE の 'PAYMENT_015' と食い違ったまま緑だった再発防止）。
 */
const enumPath = 'backend/src/main/java/com/mannschaft/app/payment/PaymentErrorCode.java'
const read = (path: string) =>
  readFileSync(resolve(process.cwd(), path), 'utf8').replace(/^\uFEFF/, '')

function parseCodes(source: string): Record<string, string> {
  const tokens = tokenizeJava(source)
  const codes: Record<string, string> = {}
  for (let index = 0; index < tokens.length - 2; index++) {
    const token = tokens[index]!
    if (token.kind === 'id' && tokens[index + 1]?.text === '(' && tokens[index + 2]?.kind === 'str') {
      codes[token.text] = JSON.parse(tokens[index + 2]!.text) as string
    }
  }
  if (Object.keys(codes).length === 0) throw new Error('BE enumのコード抽出が空です')
  return codes
}

describe('CMP-261205-0005 gate-check の不在コードの BE 契約', () => {
  it('FE の CONTENT_GATE_NOT_FOUND_CODE は BE の PaymentErrorCode.CONTENT_NOT_FOUND のコードと一致する', () => {
    const codes = parseCodes(read('../' + enumPath))
    expect(codes.CONTENT_NOT_FOUND).toBe(CONTENT_GATE_NOT_FOUND_CODE)
  })

  it.each(['pull_request', 'push'])('%s で BE enum 単独の変更も FE CI を起動する', (event) => {
    const workflow = read('../.github/workflows/frontend-ci.yml')
    const start = workflow.indexOf(`  ${event}:`)
    const rest = workflow.slice(start + 2)
    const end = rest.search(/\n(?: {2}[a-z_]+:|[a-z_]+:)/)
    expect(start).toBeGreaterThanOrEqual(0)
    expect(end < 0 ? rest : rest.slice(0, end)).toContain(enumPath)
  })
})
