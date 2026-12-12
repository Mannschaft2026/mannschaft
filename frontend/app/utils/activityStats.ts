/**
 * 活動統計画面（F06.4 §15.6）の純関数。
 *
 * - 期間の日数は BE と同じ算定式（date_to − date_from + 1、両端含む暦日数。F06.4 §15.2）。
 *   暦日は UTC の年月日で数え、ローカル時刻の夏時間切替で日数がずれないようにする。
 * - 日付はローカル壁時計の年月日で扱う（toISOString は UTC に変換して 1 日ずれるため使わない。
 *   Date → 文字列は utils/localDate の toLocalDateString を使う）。
 * - 推移グラフは WEEK × 3 年で最大 157 本になるため、棒の最小幅を保って横スクロールさせ、
 *   軸ラベルだけを本数に応じて間引く（棒は間引かない）。
 */

/** 集計期間の上限日数（3 年。BE の ACTIVITY_025 と同じ） */
export const ACTIVITY_STATS_MAX_RANGE_DAYS = 1096

/** ラベルを間引き始める本数 */
const LABEL_THIN_THRESHOLD = 27
/** 間引くときの間隔（N 本おき） */
const LABEL_THIN_STEP = 4
/** 棒 1 本あたりの最小幅（px） */
const MIN_BAR_SLOT_PX = 16
/** 軸ラベル 1 文字あたりの幅の見積もり（px。数字・記号主体の既定フォント 12px を多めに見る） */
const LABEL_CHAR_PX = 8
/** 隣り合うラベルの間に空ける余白（px） */
const LABEL_GAP_PX = 8

const YMD = /^(\d{4})-(\d{2})-(\d{2})$/

function parseYmd(ymd: string): [number, number, number] | null {
  const m = YMD.exec(ymd)
  if (!m) return null
  const y = Number(m[1])
  const mo = Number(m[2])
  const d = Number(m[3])
  const probe = new Date(Date.UTC(y, mo - 1, d))
  if (probe.getUTCFullYear() !== y || probe.getUTCMonth() !== mo - 1 || probe.getUTCDate() !== d) return null
  return [y, mo, d]
}

/** `YYYY-MM-DD` をローカルの年月日の Date（0:00）にする。不正・空は null。 */
export function ymdToLocalDate(ymd: string | null | undefined): Date | null {
  if (!ymd) return null
  const parts = parseYmd(ymd)
  if (!parts) return null
  return new Date(parts[0], parts[1] - 1, parts[2])
}

/** 期間の日数（両端含む）。不正な日付は NaN。 */
export function activityStatsRangeDays(from: string, to: string): number {
  const a = parseYmd(from)
  const b = parseYmd(to)
  if (!a || !b) return Number.NaN
  const ms = Date.UTC(b[0], b[1] - 1, b[2]) - Date.UTC(a[0], a[1] - 1, a[2])
  return Math.round(ms / 86_400_000) + 1
}

/** 推移グラフの軸ラベルを何本おきに出すか（26 本までは全部、27 本以上は 4 本おき）。 */
export function periodLabelStep(count: number): number {
  return count >= LABEL_THIN_THRESHOLD ? LABEL_THIN_STEP : 1
}

/** 軸ラベル 1 つが重ならずに収まる幅の見積もり（px） */
export function periodLabelWidthPx(maxLabelChars: number): number {
  return maxLabelChars * LABEL_CHAR_PX + LABEL_GAP_PX
}

/**
 * 推移グラフの描画幅の下限（px）。棒 1 本あたり最小幅を保ち、さらに表示するラベル（step 本おき）の
 * 間隔がラベル幅以上になる幅を確保する。親より広くなれば横スクロールになる（狭い画面でもラベルが重ならない）。
 */
export function periodBarsMinWidthPx(count: number, maxLabelChars = 0): number {
  const step = periodLabelStep(count)
  const slot = Math.max(MIN_BAR_SLOT_PX, Math.ceil(periodLabelWidthPx(maxLabelChars) / step))
  return Math.max(count, 1) * slot
}
