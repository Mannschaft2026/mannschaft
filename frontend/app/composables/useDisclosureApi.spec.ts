import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { useDisclosureApi } from './useDisclosureApi'

const mocks = vi.hoisted(() => ({ api: vi.fn() }))
mockNuxtImport('useApi', () => () => mocks.api)

describe('CMP-261226-1810 useDisclosureApi: 様式の取得は組織を必ず指定する（BE の必須パラメータ。無いと 400）', () => {
  beforeEach(() => {
    mocks.api.mockReset().mockResolvedValue({ data: null })
  })

  it('getTemplate', async () => {
    await useDisclosureApi(7).getTemplate(17)
    expect(mocks.api).toHaveBeenCalledExactlyOnceWith('/api/v1/disclosure-templates/17?organizationId=7')
  })

  it('listTemplates', async () => {
    await useDisclosureApi(7).listTemplates('13')
    expect(mocks.api).toHaveBeenCalledExactlyOnceWith('/api/v1/disclosure-templates?organizationId=7&prefectureCode=13')
  })
})
