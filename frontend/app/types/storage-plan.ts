export type StorageScopeType = 'TEAM' | 'ORGANIZATION' | 'PERSONAL'

/** 運営向けのストレージプラン。料金は購入機能ができるまで扱わない。 */
export interface StoragePlanResponse {
  id: number
  name: string
  scopeLevel: StorageScopeType
  includedBytes: number
  maxBytes: number | null
  isDefault: boolean
  sortOrder: number
}

export interface UpdateStoragePlanRequest {
  name: string
  includedBytes: number
  /** 編集を始めたときの値。今の値と違えば BE が 409 を返す。 */
  expectedName: string
  expectedIncludedBytes: number
}

export type StorageUsageSort = 'USAGE_RATE' | 'USED_BYTES'

export interface StorageUsageQuery {
  scopeType?: StorageScopeType
  overOnly: boolean
  sort: StorageUsageSort
  page: number
  size: number
}

export interface SystemStorageUsageResponse {
  scopeType: StorageScopeType
  scopeId: number
  /** チーム・組織の名前。個人と削除済みは null。 */
  scopeName: string | null
  planId: number
  planName: string | null
  usedBytes: number
  fileCount: number
  includedBytes: number
  usagePercent: number
}
