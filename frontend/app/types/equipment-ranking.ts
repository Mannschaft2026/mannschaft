import type { components } from '~/types/generated'

type TrendingItemWire = components['schemas']['EquipmentTrendingItemResponse']
type TrendingWire = components['schemas']['EquipmentTrendingResponse']

export type EquipmentTrendingItem = Required<Omit<TrendingItemWire, 'category' | 'amazonAsin' | 'replenishUrl'>> & {
  category: string | null
  amazonAsin: string | null
  replenishUrl: string | null
}

export type EquipmentTrendingResponse = Required<Pick<TrendingWire, 'optOut' | 'totalTemplatesTeams'>> & {
  /** チームのテンプレート。未設定、または機能が無効のときは null */
  teamTemplate: string | null
  /** null = 全カテゴリ横断 */
  category: string | null
  ranking: EquipmentTrendingItem[]
  /** 最終集計日時。まだ集計していないときは null（teamTemplate があれば「準備中」） */
  calculatedAt: string | null
}

export interface EquipmentTrendingParams {
  category?: string
  limit?: number
  linkedOnly?: boolean
}

export interface EquipmentRankingOptOutResponse {
  teamId: number
  optOut: boolean
}
