import { buildNonEmptyApiQuerySuffix } from '~/utils/apiQuery'
import type {
  TranslationResponse,
  TranslationListResponse,
  TranslationStatus,
  CreateTranslationRequest,
  TranslationDashboard,
} from '~/types/translation'

export function useTranslationApi() {
  const api = useApi()

  async function listTranslations(
    orgId: string,
    params?: { status?: string; language?: string; sourceType?: string; page?: number; size?: number }
  ): Promise<TranslationListResponse> {
    const qs = buildNonEmptyApiQuerySuffix(params)
    return api<TranslationListResponse>(
      `/api/v1/organizations/${orgId}/translations${qs}`
    )
  }

  async function getTranslation(orgId: string, id: number) {
    return api<TranslationResponse>(`/api/v1/organizations/${orgId}/translations/${id}`)
  }

  async function createTranslation(orgId: string, body: CreateTranslationRequest) {
    return api<TranslationResponse>(`/api/v1/organizations/${orgId}/translations`, {
      method: 'POST',
      body,
    })
  }

  async function updateStatus(orgId: string, id: number, status: TranslationStatus) {
    return api<TranslationResponse>(`/api/v1/organizations/${orgId}/translations/${id}/status`, {
      method: 'PUT',
      body: { status },
    })
  }

  async function publishTranslation(orgId: string, id: number) {
    return api<TranslationResponse>(`/api/v1/organizations/${orgId}/translations/${id}/publish`, {
      method: 'POST',
    })
  }

  async function getDashboard(orgId: string) {
    return api<TranslationDashboard>(`/api/v1/organizations/${orgId}/translations/dashboard`)
  }

  return {
    listTranslations,
    getTranslation,
    createTranslation,
    updateStatus,
    publishTranslation,
    getDashboard,
  }
}
