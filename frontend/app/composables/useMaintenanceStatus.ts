import { parseMaintenanceStatus, type MaintenanceStatus } from '~/utils/maintenance'

/**
 * メンテナンスの状態（画面全体で1つ）と、その定期的な見直し（F10.1。CMP-261224-2207）。
 *
 * - 状態は useState で共有する（SSR で取れた値は `plugins/maintenance-status.server.ts` が入れる）。
 * - ポーリングは使う部品が何個あっても1本。すべて外れたら止める。
 * - 取得に失敗した・応答が壊れているときは直前の状態を保つ。
 */

export const MAINTENANCE_STATUS_STATE_KEY = 'maintenance-status'
export const MAINTENANCE_POLL_INTERVAL_MS = 60_000
/** 503 を受けた取り直しの最短間隔（公開 API のレート制限に当てない）。 */
export const MAINTENANCE_REFRESH_MIN_INTERVAL_MS = 5_000

// 以下はクライアントだけで書き換える（onMounted 以降）。SSR の要求間で共有されない。
let subscribers = 0
let pollTimer: ReturnType<typeof setInterval> | null = null
let trailingTimer: ReturnType<typeof setTimeout> | null = null
let inFlight: Promise<void> | null = null
let lastStartedAt = 0
/** 全部品が外れた後に届いた応答を捨てるための世代。 */
let generation = 0
let refresh: (() => Promise<void>) | null = null

function stop(): void {
  generation++
  if (pollTimer !== null) clearInterval(pollTimer)
  if (trailingTimer !== null) clearTimeout(trailingTimer)
  pollTimer = null
  trailingTimer = null
  inFlight = null
  lastStartedAt = 0
  refresh = null
}

/**
 * API が 503 の ADMIN_010・ADMIN_011 を返したときに、次の見直しを待たず状態を取り直す。
 * 取得中ならそれに任せ、直前の取得から間がなければ1回だけ後ろへまとめる。
 */
export function requestMaintenanceStatusRefresh(): void {
  if (refresh === null || inFlight !== null || trailingTimer !== null) return
  const wait = lastStartedAt + MAINTENANCE_REFRESH_MIN_INTERVAL_MS - Date.now()
  if (wait <= 0) {
    void refresh()
    return
  }
  trailingTimer = setTimeout(() => {
    trailingTimer = null
    void refresh?.()
  }, wait)
}

export function useMaintenanceStatus() {
  const status = useState<MaintenanceStatus | null>(MAINTENANCE_STATUS_STATE_KEY, () => null)
  const { fetchStatus } = useMaintenanceStatusApi()

  function load(): Promise<void> {
    if (inFlight !== null) return inFlight
    const started = generation
    lastStartedAt = Date.now()
    async function run(): Promise<void> {
      try {
        const response = await fetchStatus()
        const next = parseMaintenanceStatus(response?.data)
        if (started !== generation) return
        if (next) status.value = next
        else console.warn('[maintenance-status] 応答を解釈できないため、直前の状態を保ちます')
      } catch (error) {
        // 公開 API の失敗で画面の状態を解除しない（次の見直しで取り直す）。
        console.warn('[maintenance-status] 状態を取得できないため、直前の状態を保ちます', error)
      }
    }
    const request: Promise<void> = run().finally(() => {
      if (inFlight === request) inFlight = null
    })
    inFlight = request
    return request
  }

  onMounted(() => {
    subscribers++
    if (subscribers > 1) return
    refresh = load
    void load()
    pollTimer = setInterval(() => void load(), MAINTENANCE_POLL_INTERVAL_MS)
  })
  onBeforeUnmount(() => {
    subscribers--
    if (subscribers === 0) stop()
  })

  return { status: readonly(status) }
}
