import type { MaybeRefOrGetter } from 'vue'
import type { components } from '~/types/generated'
import { getApiErrorCode, getLoadErrorHttpStatus, isScopeNotFound } from '~/utils/loadError'

export type SupporterEntryScopeType = 'TEAM' | 'ORGANIZATION'
/** 本人のサポーター申請の状態（BE `FollowStatusResponse.status`）。 */
export type SupporterFollowStatus = 'NONE' | 'PENDING' | 'APPROVED'
/** 入口判定の表示状態。idle は判定前。 */
export type SupporterEntryView = 'idle' | 'loading' | 'entry' | 'pendingCancel' | 'notFound' | 'error'

type EntryResponse = components['schemas']['ApiResponseSupporterEntryResponse']
type FollowStatusResponse = { data?: { status?: string } }
/** 入口と本人の状態から決まる表示（入口カードのときだけ名前を持つ）。 */
type Judgement = { view: 'entry' | 'pendingCancel' | 'notFound', name: string, followStatus: SupporterFollowStatus }

const MESSAGE = {
  alreadyApplied: 'common.supporterEntry.alreadyApplied',
  rateLimited: 'common.supporterEntry.rateLimited',
  applyFailed: 'common.supporterEntry.applyFailed',
  cancelFailed: 'common.supporterEntry.cancelFailed',
  loadFailed: 'common.supporterEntry.loadFailed',
} as const

function toFollowStatus(value: string | undefined): SupporterFollowStatus {
  return value === 'PENDING' || value === 'APPROVED' ? value : 'NONE'
}

/**
 * 詳細が拒否されたチーム・組織への入口判定（CMP-261010-1128 AC-1128-30〜33b）。
 *
 * - 未ログイン・先行リリースの範囲外（閉鎖・未取得・取得失敗）は API を一切呼ばず 'notFound'（fail-closed）。
 *   この除外は抽出スクリプトの `CLOSURE_GUARDED_SOURCES` に登録してあり、useSupporterEntry.closure.spec.ts が固定する。
 * - verifyDetail（親の childNotFound 経由）は先に詳細を 1 回取り、200 なら 'notFound'（閲覧できる所属者）。
 * - 入口 200 は 'entry'。入口 404 は本人の状態が PENDING なら 'pendingCancel'、それ以外は 'notFound'。
 * - 申請が 409 SUPPORTER_001（古いタブなどで申請済み）なら、入口と本人の状態を取り直して表示を合わせる。
 * - slug 等が変わった後に届く旧い応答は捨てる。
 */
export function useSupporterEntry(options: {
  scopeType: MaybeRefOrGetter<SupporterEntryScopeType>
  slug: MaybeRefOrGetter<string>
  verifyDetail?: boolean
}) {
  const authStore = useAuthStore()
  const extendedScopeOpen = useExtendedScopeOpen()
  // 要求を出すときにだけ取る（閉鎖中・未ログインでは API クライアントに触れない）
  let client: ReturnType<typeof useApi> | undefined
  const http = () => (client ??= useApi())

  const view = ref<SupporterEntryView>('idle')
  const name = ref('')
  const followStatus = ref<SupporterFollowStatus>('NONE')
  const submitting = ref(false)
  /** カード内に出す操作結果の文言キー。 */
  const messageKey = ref<string | null>(null)
  /** 判定そのものが失敗したとき（view='error'）の文言キー。 */
  const errorKey = ref<string | null>(null)
  let seq = 0

  const enabled = () => extendedScopeOpen.value && authStore.isAuthenticated
  /** 要求先（スコープの区分と slug）。要求を始めた時点の値を使い回す。 */
  const target = () => ({ base: toValue(options.scopeType) === 'TEAM' ? 'teams' : 'organizations', slug: toValue(options.slug) })

  function fail(error: unknown) {
    errorKey.value = getLoadErrorHttpStatus(error) === 429 ? MESSAGE.rateLimited : MESSAGE.loadFailed
    view.value = 'error'
  }

  async function fetchStatus(scope: string, slug: string): Promise<SupporterFollowStatus> {
    const base = scope === 'teams' ? 'teams' : 'organizations'
    const api = http()
    const res = await api<FollowStatusResponse>(`/api/v1/${base}/${slug}/follow/status`)
    return toFollowStatus(res.data?.status)
  }

  async function load(): Promise<void> {
    const mySeq = ++seq
    const current = () => mySeq === seq
    name.value = ''
    followStatus.value = 'NONE'
    submitting.value = false
    messageKey.value = null
    errorKey.value = null
    if (!enabled()) {
      view.value = 'notFound'
      return
    }
    view.value = 'loading'
    const { base, slug } = target()
    const api = http()

    if (options.verifyDetail) {
      try {
        await api(`/api/v1/${base}/${slug}`)
        if (current()) view.value = 'notFound'
        return
      }
      catch (e) {
        if (!current()) return
        if (!isScopeNotFound(e)) {
          fail(e)
          return
        }
      }
    }

    try {
      const judgement = await judge(base, slug, current)
      if (judgement) adopt(judgement)
    }
    catch (e) {
      if (current()) fail(e)
    }
  }

  /**
   * 入口 GET（404 なら本人の状態）から表示を決める。`load()` と 409 後の取り直しで共通。
   * 途中で `current()` が偽になったら以後の要求を出さず null を返す。判定できない失敗は投げる。
   *
   * @param confirmStatus 入口 200 でも状態 GET で本人の状態を確かめる（409 後の取り直し）
   */
  async function judge(base: string, slug: string, current: () => boolean, confirmStatus = false): Promise<Judgement | null> {
    let entry: EntryResponse | null = null
    try {
      entry = await http()<EntryResponse>(`/api/v1/${base}/${slug}/supporter-entry`)
    }
    catch (e) {
      if (!current()) return null
      const status = getLoadErrorHttpStatus(e)
      // 403（画面を開いた後の閉鎖など）も入口は出さない
      if (status === 403) return { view: 'notFound', name: '', followStatus: 'NONE' }
      if (status !== 404) throw e
    }
    if (!current()) return null

    if (entry) {
      const followStatus = confirmStatus ? await fetchStatus(base, slug) : toFollowStatus(entry.data?.followStatus)
      return current() ? { view: 'entry', name: entry.data?.name ?? '', followStatus } : null
    }

    // 入口の資格が無くても、本人の承認待ちは取り消せるようにする（受け入れ OFF の後など）
    try {
      const followStatus = await fetchStatus(base, slug)
      if (!current()) return null
      return { view: followStatus === 'PENDING' ? 'pendingCancel' : 'notFound', name: '', followStatus }
    }
    catch (e) {
      if (!current()) return null
      if (isScopeNotFound(e)) return { view: 'notFound', name: '', followStatus: 'NONE' }
      throw e
    }
  }

  function adopt(judgement: Judgement) {
    name.value = judgement.name
    followStatus.value = judgement.followStatus
    view.value = judgement.view
  }

  /**
   * 申請・取消の失敗のうち、利用者の操作では説明できないもの（5xx・通信断）はエラー報告にも回す。
   * 画面の文言はカードに出し、5xx のトーストは useApi が出すので、ここではトーストを足さない。
   */
  function reportUnexpected(error: unknown) {
    const status = getLoadErrorHttpStatus(error)
    if (status === undefined || status >= 500) useErrorReport().captureQuiet(error, { context: 'supporter-entry' })
  }

  /** 入口カードを出したまま、状態の取り直しに失敗した理由を出す。 */
  function showReloadFailure(error: unknown) {
    messageKey.value = getLoadErrorHttpStatus(error) === 429 ? MESSAGE.rateLimited : MESSAGE.loadFailed
    reportUnexpected(error)
  }

  /**
   * 申請が 409（申請済み）だったときに表示を実態へ合わせる。閉鎖・slug 切替の後は何も呼ばない。
   * 戻り値は承認済みだったか。
   */
  async function resyncAfterConflict(base: string, slug: string, mySeq: number): Promise<boolean> {
    const current = () => mySeq === seq && enabled()
    if (!current()) return false
    messageKey.value = MESSAGE.alreadyApplied
    try {
      const judgement = await judge(base, slug, current, true)
      if (!judgement) return false
      adopt(judgement)
      return judgement.followStatus === 'APPROVED'
    }
    catch (e) {
      if (current()) showReloadFailure(e)
      return false
    }
  }

  /** 申請する。戻り値は申請後に承認済みになったか（呼び出し側が詳細を取り直す）。 */
  async function apply(): Promise<boolean> {
    if (!enabled() || view.value !== 'entry' || followStatus.value !== 'NONE' || submitting.value) return false
    const mySeq = seq
    const { base, slug } = target()
    const api = http()
    submitting.value = true
    messageKey.value = null
    try {
      await api(`/api/v1/${base}/${slug}/follow`, { method: 'POST' })
      if (mySeq !== seq) return false
      let status: SupporterFollowStatus = 'PENDING'
      try {
        const latest = await fetchStatus(base, slug)
        if (latest === 'APPROVED') status = 'APPROVED'
      }
      catch (e) {
        // 申請は受け付けられている。状態の確認だけの失敗は承認待ちとして扱う（「状態を更新」で取り直せる）
        reportUnexpected(e)
      }
      if (mySeq !== seq) return false
      followStatus.value = status
      return status === 'APPROVED'
    }
    catch (e) {
      if (mySeq !== seq) return false
      if (getLoadErrorHttpStatus(e) === 429) messageKey.value = MESSAGE.rateLimited
      // 取り直しが終わるまで送信中のままにする（finally は await の後）
      else if (getApiErrorCode(e) === 'SUPPORTER_001') return await resyncAfterConflict(base, slug, mySeq)
      else messageKey.value = MESSAGE.applyFailed
      reportUnexpected(e)
      return false
    }
    finally {
      if (mySeq === seq) submitting.value = false
    }
  }

  async function cancel(): Promise<void> {
    const cancellable = view.value === 'pendingCancel' || (view.value === 'entry' && followStatus.value === 'PENDING')
    if (!enabled() || !cancellable || submitting.value) return
    const mySeq = seq
    const { base, slug } = target()
    const api = http()
    submitting.value = true
    messageKey.value = null
    try {
      await api(`/api/v1/${base}/${slug}/follow`, { method: 'DELETE' })
      if (mySeq !== seq) return
      followStatus.value = 'NONE'
      if (view.value === 'pendingCancel') view.value = 'notFound'
    }
    catch (e) {
      if (mySeq !== seq) return
      messageKey.value = getLoadErrorHttpStatus(e) === 429 ? MESSAGE.rateLimited : MESSAGE.cancelFailed
      reportUnexpected(e)
    }
    finally {
      if (mySeq === seq) submitting.value = false
    }
  }

  /** 状態を取り直す。戻り値は承認済みになったか（呼び出し側が詳細を取り直す）。 */
  async function refresh(): Promise<boolean> {
    if (!enabled() || view.value !== 'entry' || submitting.value) return false
    const mySeq = seq
    submitting.value = true
    messageKey.value = null
    try {
      const { base, slug } = target()
      const status = await fetchStatus(base, slug)
      if (mySeq !== seq) return false
      followStatus.value = status
      return status === 'APPROVED'
    }
    catch (e) {
      if (mySeq !== seq) return false
      showReloadFailure(e)
      return false
    }
    finally {
      if (mySeq === seq) submitting.value = false
    }
  }

  /** 今の判定の世代。閉鎖・slug 切替などで判定し直すと変わる（呼び出し側が、失効した操作を見分ける）。 */
  const generation = () => seq

  watch(
    [() => toValue(options.scopeType), () => toValue(options.slug), extendedScopeOpen, () => authStore.isAuthenticated],
    () => { void load() },
    { immediate: true },
  )
  onBeforeUnmount(() => { ++seq })

  return { view, name, followStatus, submitting, messageKey, errorKey, load, apply, cancel, refresh, generation }
}
