/**
 * ストレージ容量の入力単位（1024 進）。
 *
 * バイト数を「値 + 単位」に直すときは、小数3桁以内の値から同じバイト数に戻せる最大の単位を選ぶ。
 * どの単位でも戻せなければ B のままにするので、往復してもバイト数は変わらない。
 */
export const CAPACITY_UNITS = ['B', 'KB', 'MB', 'GB', 'TB'] as const
export type CapacityUnit = (typeof CAPACITY_UNITS)[number]

export interface Capacity {
  value: number
  unit: CapacityUnit
}

/** BE（UpdateStoragePlanRequest）の上限と同じ 1 PiB。 */
export const MAX_INCLUDED_BYTES = 1024 ** 5

const unitBytes = (unit: CapacityUnit) => 1024 ** CAPACITY_UNITS.indexOf(unit)

export function toCapacity(bytes: number): Capacity {
  for (const unit of [...CAPACITY_UNITS].reverse()) {
    const value = Math.round((bytes / unitBytes(unit)) * 1000) / 1000
    if (value >= 1 && fromCapacity({ value, unit }) === bytes) return { value, unit }
  }
  return { value: bytes, unit: 'B' }
}

export function fromCapacity({ value, unit }: Capacity): number {
  return Math.round(value * unitBytes(unit))
}
