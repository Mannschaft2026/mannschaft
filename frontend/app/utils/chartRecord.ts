import type { ComputedRef, InjectionKey } from 'vue'
import type { ChartSectionType } from '~/types/chart'

/**
 * カルテのセクションが有効か（CMP-261204-1816・M5 の軍議検分による修正）。
 *
 * BE の sectionsEnabled は「設定行があるセクションだけ」を返す Map で、空 `{}` もありうる。
 * 設定行を作る仕組みが現状 BE にも FE にも無く、設計書 F07.4 の既定は「全セクション有効」なので、
 * **キーが無ければ有効、明示的に false のときだけ無効**とする。
 */
export function isChartSectionEnabled(
  sectionsEnabled: Record<string, boolean> | null | undefined,
  section: ChartSectionType,
): boolean {
  return sectionsEnabled?.[section] !== false
}

/**
 * カルテ画面の管理操作（新規作成・編集・ピン・写真追加）を出すか。
 * ページ（pages/teams/[slug]/charts.vue）が useRoleAccess の isAdminOrDeputy を provide し、一覧部品が inject する。
 * 未提供のときは安全側（出さない）に倒す。
 */
export const CHART_CAN_MANAGE_KEY: InjectionKey<ComputedRef<boolean>> = Symbol('chartCanManage')

/**
 * ピン留めの送信中か（ALIC-1: 連打による二重送信の防止）。ページが provide し、一覧部品はその間ピンを押せなくする。
 */
export const CHART_PIN_BUSY_KEY: InjectionKey<ComputedRef<boolean>> = Symbol('chartPinBusy')
