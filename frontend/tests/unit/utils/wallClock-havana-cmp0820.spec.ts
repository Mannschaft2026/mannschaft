import { afterEach, describe, expect, it, vi } from 'vitest'
import '~/plugins/dayjs'
import { parseWallClockInTz } from '~/utils/wallClock'

describe('TODO 期限の暦日と秋の重複', () => {
  afterEach(() => vi.useRealTimers())

  it.each(['2026-10-15T12:00:00Z', '2026-11-15T12:00:00Z'])(
    'Havana の重複する午前0時は実行日 %s に依存せず早い側を採る',
    (current) => {
      vi.useFakeTimers()
      vi.setSystemTime(new Date(current))
      expect(parseWallClockInTz('2026-11-01', 'America/Havana').format()).toBe('2026-11-01T00:00:00-04:00')
    },
  )
})
