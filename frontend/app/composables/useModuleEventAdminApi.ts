import type { components } from '~/types/generated/index'

export type ModuleEventQuarantine = components['schemas']['ModuleEventQuarantineResponse']
export type ModuleEventQuarantinePage = components['schemas']['PagedResponseModuleEventQuarantineResponse']
type ResumeModuleEventRequest = components['schemas']['ResumeModuleEventRequest']

const BASE = '/api/v1/system-admin/module-events'

export function useModuleEventAdminApi() {
  const api = useApi()

  function fetchQuarantined(page: number, size: number): Promise<ModuleEventQuarantinePage> {
    return api<ModuleEventQuarantinePage>(BASE, {
      query: { status: 'QUARANTINED', page, size },
    })
  }

  async function resume(publicationId: string, reason: string): Promise<void> {
    const body: ResumeModuleEventRequest = { reason }
    // 通信不明時や401後も、共通クライアントによるPOSTの再送は行わない。
    const response = await api.raw(`${BASE}/${encodeURIComponent(publicationId)}/resume`, {
      method: 'POST', body, retry: 0,
    })
    if (response.status !== 204) throw new Error('再開受付の204応答を確認できませんでした')
  }

  return { fetchQuarantined, resume }
}
