import type {
  StoragePlanResponse,
  StorageUsageQuery,
  SystemStorageUsageResponse,
  UpdateStoragePlanRequest,
} from '~/types/storage-plan'

const BASE = '/api/v1/system-admin/storage-plans'

export function useStoragePlanApi() {
  const api = useApi()

  async function getStoragePlans() {
    return api<{ data: StoragePlanResponse[] }>(BASE)
  }

  async function updateStoragePlan(id: number, body: UpdateStoragePlanRequest) {
    return api<{ data: StoragePlanResponse }>(`${BASE}/${id}`, { method: 'PUT', body })
  }

  async function getStorageUsage(query: StorageUsageQuery) {
    return api<{
      data: SystemStorageUsageResponse[]
      meta: { total: number; page: number; size: number; totalPages: number }
    }>('/api/v1/system-admin/storage-usage', { query })
  }

  return { getStoragePlans, updateStoragePlan, getStorageUsage }
}
