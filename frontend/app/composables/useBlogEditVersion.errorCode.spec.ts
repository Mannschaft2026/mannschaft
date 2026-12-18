import { describe, expect, it, vi } from 'vitest'
import { useBlogEditVersion } from './useBlogEditVersion'

// CMP-261008-1704: 保存（PUT）が 400 CMS_035（FOLLOWERS_ONLY は実名の個人ブログだけ）で失敗したとき、
// 画面が専用の文言を出せるよう、BE の業務エラーコードを保持する。

function apiError(status: number, code?: string) {
  return Object.assign(new Error(`HTTP ${status}`), {
    statusCode: status,
    data: code ? { error: { code } } : undefined,
  })
}

describe('useBlogEditVersion.lastErrorCode', () => {
  it('PUT が 400 CMS_035 なら lastErrorCode に残す', async () => {
    const update = vi.fn().mockRejectedValue(apiError(400, 'CMS_035'))
    const v = useBlogEditVersion({ update, autoSave: vi.fn(), onConflict: vi.fn() })
    v.adopt({ data: { audit: { version: 3 } } })
    expect(await v.save(1, { title: 't' })).toBe('error')
    expect(v.lastErrorStatus.value).toBe(400)
    expect(v.lastErrorCode.value).toBe('CMS_035')
  })

  it('成功した保存は lastErrorCode を消す', async () => {
    const update = vi.fn()
      .mockRejectedValueOnce(apiError(400, 'CMS_035'))
      .mockResolvedValueOnce({ data: { audit: { version: 4 } } })
    const v = useBlogEditVersion({ update, autoSave: vi.fn(), onConflict: vi.fn() })
    v.adopt({ data: { audit: { version: 3 } } })
    await v.save(1, { title: 't' })
    expect(await v.save(1, { title: 't' })).toBe('ok')
    expect(v.lastErrorCode.value).toBeUndefined()
  })
})
