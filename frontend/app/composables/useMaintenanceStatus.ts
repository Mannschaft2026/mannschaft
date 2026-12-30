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
/** 直近に取れたモード。 */
let lastMode: MaintenanceStatus['mode'] | null = null

function stop(): void {
  generation++
  if (pollTimer !== null) clearInterval(pollTimer)
  if (trailingTimer !== null) clearTimeout(trailingTimer)
  pollTimer = null
  trailingTimer = null
  inFlight = null
  lastStartedAt = 0
  refresh = null
  lastMode = null
}

/** 取り直した状態が、求めていたもの（省略時は通常以外）になったか。 */
function isSettled(expected?: MaintenanceStatus['mode']): boolean {
  return expected === undefined ? lastMode !== 'NORMAL' : lastMode === expected
}

/**
 * 直前の取得から最短間隔を空けて、1回だけ取り直す。待つ間に届いた依頼は、求める状態を新しいものに置き換える。
 * 取り直しても求める状態にならなければ、`retries` 回まで重ねて取り直す。
 */
function scheduleRefresh(expected: MaintenanceStatus['mode'] | undefined, retries: number): void {
  pending = { expected, retries }
  if (trailingTimer !== null) return
  const wait = Math.max(0, lastStartedAt + MAINTENANCE_REFRESH_MIN_INTERVAL_MS - Date.now())
  trailingTimer = setTimeout(() => {
    trailingTimer = null
    const current = pending
    void (inFlight ?? Promise.resolve()).then(() => refresh?.()).then(() => {
      if (refresh !== null && trailingTimer === null && current.retries > 0 && !isSettled(current.expected)) {
        scheduleRefresh(current.expected, current.retries - 1)
      }
    })
  }, wait)
}

/** 後ろへまとめた取り直しが求める状態。 */
let pending: { expected?: MaintenanceStatus['mode'], retries: number } = { retries: 0 }

/**
 * API が 503 の ADMIN_010・ADMIN_011 を返したときや運営の切替後に、次の見直しを待たず状態を取り直す。
 * 取得中・直前の取得から間がないときは後ろへまとめる。取り直しても `expected`（省略時は通常以外）に
 * ならなければ、サーバー側の反映待ちとみて、もう一度だけ取り直す。
 */
export function requestMaintenanceStatusRefresh(expected?: MaintenanceStatus['mode']): void {
  if (refresh === null) return
  if (trailingTimer !== null || inFlight !== null || lastStartedAt + MAINTENANCE_REFRESH_MIN_INTERVAL_MS > Date.now()) {
    scheduleRefresh(expected, 1)
    return
  }
  void refresh().then(() => {
    if (refresh !== null && trailingTimer === null && !isSettled(expected)) scheduleRefresh(expected, 0)
  })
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
        if (next) {
          status.value = next
          lastMode = next.mode
        } else {
          console.warn('[maintenance-status] 応答を解釈できないため、直前の状態を保ちます')
        }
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
