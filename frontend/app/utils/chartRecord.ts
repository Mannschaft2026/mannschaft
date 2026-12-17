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

/** BE の ChartAccessAuthorizer が見る権限名（V288 で登録。ADMIN にだけ既定付与）。 */
export const MANAGE_CHARTS_PERMISSION = 'MANAGE_CHARTS'

export interface ChartManageInput {
  /** 対象チームの ADMIN 割当があるか（SYSTEM_ADMIN は含まない）。 */
  isScopeAdmin: boolean
  /** useRoleAccess の roleName（未取得・取得失敗は null）。 */
  roleName: string | null
  /** /me/permissions の permissions（ロール既定＋権限グループ）。 */
  permissions: readonly string[]
}

/**
 * チームのカルテを扱える（管理者）か（CMP-261205-2113。BE の ChartAccessAuthorizer と同じ判定）。
 *
 * カルテの読み書きはチームの ADMIN、または MANAGE_CHARTS を持つ DEPUTY_ADMIN だけ。
 * MEMBER に MANAGE_CHARTS が付いていても BE は 403 にする（権限グループの権限は DEPUTY_ADMIN のときだけ効く）ので、
 * permissions だけで判定しない。SYSTEM_ADMIN もチームの管理者でなければ扱えない（M-1）。
 * ここで行うのは「BE が必ず弾く画面を出さない」ことだけで、認可の代替ではない。
 */
export function resolveChartManage(input: ChartManageInput): boolean {
  return input.isScopeAdmin
    || (input.roleName === 'DEPUTY_ADMIN' && input.permissions.includes(MANAGE_CHARTS_PERMISSION))
}

/**
 * カルテ画面の管理操作（新規作成・編集・ピン・写真追加）を出すか。
 * ページ（pages/teams/[slug]/charts.vue）が resolveChartManage の結果を provide し、一覧部品が inject する。
 * 未提供のときは安全側（出さない）に倒す。
 */
export const CHART_CAN_MANAGE_KEY: InjectionKey<ComputedRef<boolean>> = Symbol('chartCanManage')

/**
 * ピン留めの送信中か（ALIC-1: 連打による二重送信の防止）。ページが provide し、一覧部品はその間ピンを押せなくする。
 */
export const CHART_PIN_BUSY_KEY: InjectionKey<ComputedRef<boolean>> = Symbol('chartPinBusy')
