import { beforeAll, describe, it, expect, vi } from 'vitest'
import { ref } from '#imports'
import { useRelativeTime } from '~/composables/useRelativeTime'

describe('ERR-002: useRelativeTime バリデーション', () => {
  // 文言は現在ロケールのメッセージ（common.relativeTime.*）。テスト環境は既定で en に解決されるため ja を明示する。
  beforeAll(async () => {
    await useNuxtApp().$i18n.setLocale('ja')
  })

  it('引数なしで呼び出すと relativeTime 関数を返す', () => {
    const { relativeTime, formatRelative } = useRelativeTime()
    expect(typeof relativeTime).toBe('function')
    expect(typeof formatRelative).toBe('function')
  })

  it('たった今 - 30秒前はたった今と表示される', () => {
    const { relativeTime } = useRelativeTime()
    const thirtySecondsAgo = new Date(Date.now() - 30 * 1000).toISOString()
    expect(relativeTime(thirtySecondsAgo)).toBe('たった今')
  })

  it('5分前 - 5分前は正しく表示される', () => {
    const { relativeTime } = useRelativeTime()
    const fiveMinutesAgo = new Date(Date.now() - 5 * 60 * 1000).toISOString()
    expect(relativeTime(fiveMinutesAgo)).toBe('5分前')
  })

  it('2時間前 - 2時間前は正しく表示される', () => {
    const { relativeTime } = useRelativeTime()
    const twoHoursAgo = new Date(Date.now() - 2 * 60 * 60 * 1000).toISOString()
    expect(relativeTime(twoHoursAgo)).toBe('2時間前')
  })

  it('3日前 - 3日前は正しく表示される', () => {
    const { relativeTime } = useRelativeTime()
    const threeDaysAgo = new Date(Date.now() - 3 * 24 * 60 * 60 * 1000).toISOString()
    expect(relativeTime(threeDaysAgo)).toBe('3日前')
  })

  it('Ref 引数で ComputedRef を返す', () => {
    const dateRef = ref(new Date(Date.now() - 30 * 60 * 1000).toISOString())
    const result = useRelativeTime(dateRef)
    expect(result.value).toMatch(/\d+分前/)
  })

  it('string 引数で ComputedRef を返す', () => {
    const dateStr = new Date(Date.now() - 2 * 60 * 60 * 1000).toISOString()
    const result = useRelativeTime(dateStr)
    expect(result.value).toBe('2時間前')
  })

  it('固定時計で7日境界の直前は相対日、境界以降は絶対日を表示する', () => {
    vi.useFakeTimers()
    try {
      vi.setSystemTime(new Date('2026-10-10T12:00:00Z'))
      const { relativeTime } = useRelativeTime()
      expect(relativeTime('2026-10-03T12:00:01Z')).toBe('6日前')
      expect(relativeTime('2026-10-03T12:00:00Z')).toBe(new Date('2026-10-03T12:00:00Z').toLocaleDateString('ja'))
    }
    finally {
      vi.useRealTimers()
    }
  })

  it('7日以上前は日付形式で表示される', () => {
    const { relativeTime } = useRelativeTime()
    const tenDaysAgo = new Date(Date.now() - 10 * 24 * 60 * 60 * 1000).toISOString()
    // 7日以上前は toLocaleDateString('ja-JP') 形式（例: 2026/3/25）
    expect(relativeTime(tenDaysAgo)).toMatch(/\d{4}\/\d{1,2}\/\d{1,2}/)
  })
})
