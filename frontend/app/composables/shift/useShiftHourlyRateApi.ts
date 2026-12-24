import type {
  CreateHourlyRateRequest,
  ShiftHourlyRateResponse,
} from '~/types/shift'

/** 時給の上限（円/時。ちょうどは可）。BE の `CreateHourlyRateRequest.hourlyRate` の上限と揃える（CMP-261223-1612）。 */
export const HOURLY_RATE_MAX = 100_000

/**
 * 時給として送信してよい値かを判定する（CMP-260910-1555）。
 *
 * BE の `CreateHourlyRateRequest.hourlyRate` は必須・正の数・上限 {@link HOURLY_RATE_MAX} なので、
 * 外れた値は必ず 400 になる。画面側で有効値として通すと、
 * 利用者には正しい入力に見えるのに保存時だけ汎用エラーになるため、
 * BE の契約と同じ条件（{@link validateHourlyRate}）で入口で弾く。
 *
 * @param rate 入力された時給（未入力は null）
 * @returns 送信してよければ true
 */
export function isValidHourlyRate(rate: number | null): rate is number {
  return validateHourlyRate(rate) === null
}

/** 時給入力の検証結果。null は「送信してよい」。値は i18n キーの末尾（validation.* 配下）。 */
export type HourlyRateValidationKey = 'rateRequired' | 'ratePositive' | 'rateMax'

/**
 * 時給入力を検証し、問題があれば表示すべきメッセージのキーを返す（CMP-260913-1250）。
 *
 * <h2>なぜ入力欄の min に検証を任せないか【重要】</h2>
 * 以前は `InputNumber :min="1"` でクランプしていたため、利用者が 0 を入力すると
 * フォーカスアウトの時点で欄の値が黙って ¥1 に化け、{@link isValidHourlyRate} を
 * 素通りして「時給 1 円」が新規登録されていた。弾かれたつもりの利用者に対して
 * 誤った値が無警告で保存される挙動であり、検証メッセージ `ratePositive` は
 * 到達不能なデッドコードだった。クランプを外し、入力値をそのまま保持したうえで
 * この関数で弾くことで、理由が画面に出る。
 *
 * @param rate 入力された時給（未入力は null）
 * @returns 問題が無ければ null、あれば検証メッセージのキー
 */
export function validateHourlyRate(rate: number | null): HourlyRateValidationKey | null {
  if (rate === null || !Number.isFinite(rate)) return 'rateRequired'
  if (rate <= 0) return 'ratePositive'
  if (rate > HOURLY_RATE_MAX) return 'rateMax'
  return null
}

export function useShiftHourlyRateApi() {
  const api = useApi()

  async function getHourlyRate(
    teamId: number,
    userId: number,
    date?: string,
  ): Promise<ShiftHourlyRateResponse[]> {
    const query = new URLSearchParams()
    query.set('teamId', String(teamId))
    query.set('userId', String(userId))
    if (date) query.set('date', date)
    const res = await api<{ data: ShiftHourlyRateResponse[] }>(
      `/api/v1/shifts/hourly-rate?${query.toString()}`,
    )
    return res.data
  }

  async function setHourlyRate(
    teamId: number,
    payload: CreateHourlyRateRequest,
  ): Promise<ShiftHourlyRateResponse> {
    const query = new URLSearchParams()
    query.set('teamId', String(teamId))
    const res = await api<{ data: ShiftHourlyRateResponse }>(
      `/api/v1/shifts/hourly-rate?${query.toString()}`,
      { method: 'POST', body: payload },
    )
    return res.data
  }

  /**
   * チーム全員ぶんの「基準日時点で有効な時給」を 1 リクエストで取得する（CMP-260912-1525）。
   *
   * メンバー 1 人ずつ {@link getHourlyRate} を引くと人数ぶんの往復になる。
   * 時給は金銭情報のため BE 側は ADMIN/DEPUTY_ADMIN（または SYSTEM_ADMIN）のみ許可し、
   * それ以外は 403 を返す。時給が未設定のメンバーは結果に含まれない。
   */
  async function getTeamEffectiveRates(
    teamId: number,
    date: string,
  ): Promise<ShiftHourlyRateResponse[]> {
    const query = new URLSearchParams()
    query.set('teamId', String(teamId))
    query.set('date', date)
    const res = await api<{ data: ShiftHourlyRateResponse[] }>(
      `/api/v1/shifts/hourly-rates?${query.toString()}`,
    )
    return res.data
  }

  /**
   * 基準日より後に適用が始まる時給を、在籍中メンバーごとに最も近い 1 件だけ取得する（CMP-261014-1426）。
   *
   * 現在有効な時給があるメンバーの行も返るため、使うのは {@link getTeamEffectiveRates} に
   * 含まれないメンバーだけ。認可は {@link getTeamEffectiveRates} と同じ。
   */
  async function getTeamUpcomingRates(
    teamId: number,
    date: string,
  ): Promise<ShiftHourlyRateResponse[]> {
    const query = new URLSearchParams()
    query.set('teamId', String(teamId))
    query.set('date', date)
    const res = await api<{ data: ShiftHourlyRateResponse[] }>(
      `/api/v1/shifts/hourly-rates/upcoming?${query.toString()}`,
    )
    return res.data
  }

  return {
    getHourlyRate,
    getTeamEffectiveRates,
    getTeamUpcomingRates,
    setHourlyRate,
  }
}
