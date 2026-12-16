import { describe, expect, it, vi } from 'vitest'
import { waiverOperationId } from './waiverAudit'
const uuid = '12345678-1234-1234-1234-123456789abc'
describe('免除監査参照', () => {
  it('wireのJSON文字列と既に解析済みのobjectからUUIDを取得する', () => {
    expect(waiverOperationId('RECRUITMENT_NO_SHOW_WAIVED', JSON.stringify({ operationId: uuid, outcome: 'CONTINUES' }))).toBe(uuid)
    expect(waiverOperationId('RECRUITMENT_NO_SHOW_WAIVED', { operationId: uuid })).toBe(uuid)
  })
  it('想定外のparser例外は握りつぶさない', () => {
    const spy = vi.spyOn(JSON, 'parse').mockImplementationOnce(() => { throw new Error('unexpected') })
    try { expect(() => waiverOperationId('RECRUITMENT_NO_SHOW_WAIVED', '{}')).toThrow('unexpected') }
    finally { spy.mockRestore() }
  })
  it('他イベント、null、不正JSON、配列、非UUIDはリンクにしない', () => {
    for (const metadata of [null, '{', '[]', 'null', '{"operationId":"/admin"}', { operationId: 3 }]) {
      expect(waiverOperationId('RECRUITMENT_NO_SHOW_WAIVED', metadata)).toBeNull()
    }
    expect(waiverOperationId('OTHER', { operationId: uuid })).toBeNull()
  })
})
