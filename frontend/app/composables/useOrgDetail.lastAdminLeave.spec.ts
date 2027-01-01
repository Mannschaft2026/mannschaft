import { beforeEach, describe, expect, it, vi } from 'vitest'
import { defineComponent, h, ref } from 'vue'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { useOrgDetail } from '~/composables/useOrgDetail'

/**
 * CMP-261004-1940（2026-12-28 マスター御裁可②）: 組織の退会（useOrgDetail.leaveOrganization）が 409 ROLE_004 で断られたら、
 * BE の日本語 message ではなく、裁可した案内（error.ROLE_004）を出し、画面は移動しない。
 *
 *   AC-8  ADMIN が 2 人いて退会が通れば /dashboard へ移る（従来どおり）
 *   AC-9  唯一の ADMIN の退会は、利用中の言語の案内（error.ROLE_004）を出し、/dashboard へ移らない
 *
 * 実物の useErrorHandler・resolveApiErrorMessage・i18n を通す。API 境界・通知・報告・遷移だけをモックする。
 * 案内の文言そのもの（ja は裁可した文言、6 言語）は utils/resolveApiErrorMessage.lastAdmin.spec.ts が固定する。
 */

/** BE の既定の日本語 message（RoleErrorCode.ROLE_004）。 */
const BE_MESSAGE = '最後の管理者を除名・変更できません'

const mocks = vi.hoisted(() => ({
  leaveOrganization: vi.fn(),
  navigate: vi.fn(),
  success: vi.fn(),
  error: vi.fn(),
}))
mockNuxtImport('useOrganizationApi', () => () => ({ leaveOrganization: mocks.leaveOrganization }))
mockNuxtImport('useNotification', () => () => ({ success: mocks.success, error: mocks.error, warn: vi.fn(), info: vi.fn() }))
mockNuxtImport('useErrorReport', () => () => ({ captureQuiet: vi.fn(), capture: vi.fn() }))
mockNuxtImport('navigateTo', () => mocks.navigate)

let translate: (key: string) => string = key => key

async function setup() {
  let api!: ReturnType<typeof useOrgDetail>
  await mountSuspended(defineComponent({
    setup() {
      api = useOrgDetail(ref('org-a'))
      translate = useI18n().t
      return () => h('div')
    },
  }))
  return api
}

function lastAdminError() {
  return Object.assign(new Error('HTTP 409'), {
    statusCode: 409, status: 409, response: { status: 409 },
    data: { error: { code: 'ROLE_004', message: BE_MESSAGE } },
  })
}

describe('useOrgDetail.leaveOrganization — 最後の管理者（CMP-261004-1940）', () => {
  beforeEach(() => {
    Object.values(mocks).forEach(mock => mock.mockReset())
  })

  it('AC-8: 退会が通れば /dashboard へ移る', async () => {
    mocks.leaveOrganization.mockResolvedValue(undefined)
    const api = await setup()
    api.showLeaveConfirm.value = true
    await api.leaveOrganization()
    await flushPromises()
    expect(mocks.leaveOrganization).toHaveBeenCalledWith('org-a')
    expect(mocks.navigate).toHaveBeenCalledWith('/dashboard')
    expect(api.showLeaveConfirm.value).toBe(false)
  })

  it('AC-9: 409 ROLE_004 は BE の日本語 message ではなく利用中の言語の案内（error.ROLE_004）を出し、/dashboard へ移らない', async () => {
    mocks.leaveOrganization.mockRejectedValue(lastAdminError())
    const api = await setup()
    api.showLeaveConfirm.value = true
    await api.leaveOrganization()
    await flushPromises()
    expect(mocks.error).toHaveBeenCalledTimes(1)
    const guidance = translate('error.ROLE_004')
    expect(guidance, 'error.ROLE_004 が登録されている').not.toBe('error.ROLE_004')
    const [, message] = mocks.error.mock.calls[0]!
    expect(message).toBe(guidance)
    expect(message).not.toBe(BE_MESSAGE)
    expect(mocks.success).not.toHaveBeenCalled()
    expect(mocks.navigate).not.toHaveBeenCalledWith('/dashboard')
    expect(api.showLeaveConfirm.value).toBe(false)
  })
})
