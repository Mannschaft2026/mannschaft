import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { useTournamentFolders } from './useTournamentFolders'

const api = vi.hoisted(() => vi.fn())
mockNuxtImport('useApi', () => () => api)

describe('useTournamentFolders', () => {
  beforeEach(() => {
    api.mockClear()
  })

  const destinations = [
    { location: 'ルート', parentId: undefined, expectedParentId: null },
    { location: '既存フォルダ配下', parentId: 42, expectedParentId: 42 },
  ]

  it.each(destinations)(
    '大会の$locationに大会スコープで作成する',
    async ({ parentId, expectedParentId }) => {
      const { createFolder } = useTournamentFolders()

      await createFolder(12, '大会要項', parentId)

      expect(api).toHaveBeenCalledExactlyOnceWith('/api/v1/tournaments/12/folders', {
        method: 'POST',
        body: { name: '大会要項', parentId: expectedParentId, scopeType: 'TOURNAMENT' },
      })
    },
  )

  it.each(destinations)(
    '部門の$locationに部門スコープで作成する',
    async ({ parentId, expectedParentId }) => {
      const { createDivisionFolder } = useTournamentFolders()

      await createDivisionFolder(12, 34, '対戦表', parentId)

      expect(api).toHaveBeenCalledExactlyOnceWith('/api/v1/tournaments/12/divisions/34/folders', {
        method: 'POST',
        body: { name: '対戦表', parentId: expectedParentId, scopeType: 'TOURNAMENT_DIVISION' },
      })
    },
  )
})
