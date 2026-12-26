import type { InjectionKey, MaybeRefOrGetter } from 'vue'
import type { TeamResponse } from '~/types/team'
import { resolveSlugRedirectPath } from '~/utils/slugRedirect'
import { getLoadErrorHttpStatus, isScopeNotFound } from '~/utils/loadError'
import { focusPageHeadingWhenReady } from '~/utils/focusHandover'

/** ゲートの状態。ok 以外のとき、呼び出し側は本文の API を呼んではならない。 */
export type TeamAccessGateState = 'loading' | 'ok' | 'notFound' | 'error'

/**
 * このゲートを通したページ配下の部品（入口判定の ScopeDeniedEntry）が、承認後にゲートを取り直すための口
 * （CMP-261010-1128 AC-1128-33）。
 */
export const TEAM_ACCESS_GATE_RELOAD: InjectionKey<() => Promise<void>> = Symbol('teamAccessGateReload')

/**
 * チーム配下の個別ページ（親シェル対象外の系統 2）が最初に通す、チーム詳細の可否判定
 * （CMP-261124-0159 PR-F1 / F00 §20.5.6）。
 * 403 の理由は表示しない（2026-11-27 マスター裁定で CMP-261125-1108 に統一。AC-0159-86・87 は取り下げ）。
 *
 * - 403 → 'notFound'（404 と同じ「見つかりません」。トーストなし。slug 移転の解決もしない）
 * - 404 → slug 移転を解決して遷移できればそれに従い、できなければ 'notFound'（トーストなし）
 * - その他 → 'error'（既存の handleApiError でトースト。再試行は load()）
 * - 200 → 'ok'（team を返す）。403/404 の間は team を保持しない＝本文 API を呼ぶ根拠が無い
 *
 * 呼び出し時に 1 回自動で取得する。ただし親ページ（祖先コンポーネント）が同じ slug で既に 'ok' と判定済みなら、
 * その判定結果とチーム詳細（numericId を含む）を再利用し、getTeam を再び呼ばない（親が ok でなければ子は描画されない前提。
 * シフトの shifts.vue → shifts/[scheduleId]/* のような親子ページで同じ詳細の直列取得を増やさない）。後発の要求・slug 変更で古い応答は破棄する。
 *
 * 本文の読み込み（onMounted で行っていた API 呼び出し・権限取得）は `onOk(fn)` に渡す。
 * 'ok' になった時点（再判定で ok に戻ったときも）でだけ fn を呼び、403/404/判定中/通信失敗の間は呼ばない。
 */
export function useTeamAccessGate(slug: MaybeRefOrGetter<string>) {
  const teamApi = useTeamApi()
  const { handleApiError } = useErrorHandler()

  const team = ref<TeamResponse | null>(null)
  const state = ref<TeamAccessGateState>('loading')
  const error = shallowRef<unknown>(null)
  let seq = 0
  let stopFocusHandover: (() => void) | undefined

  async function load(): Promise<void> {
    // 前の承認で始めた見出し待ちは、判定し直したら無効（次の世代の見出しへ移さない）
    stopFocusHandover?.()
    stopFocusHandover = undefined
    const mySeq = ++seq
    const requestedSlug = toValue(slug)
    const isCurrent = () => mySeq === seq && toValue(slug) === requestedSlug
    state.value = 'loading'
    error.value = null
    try {
      const result = await teamApi.getTeam(requestedSlug)
      if (!isCurrent()) return
      team.value = result.data
      state.value = 'ok'
    }
    catch (e) {
      if (!isCurrent()) return
      team.value = null
      if (isScopeNotFound(e)) {
        if (getLoadErrorHttpStatus(e) === 403) {
          state.value = 'notFound'
          return
        }
        const route = useRoute()
        const { resolveSlug } = useSlugRedirect()
        const target = await resolveSlugRedirectPath(route.path, resolveSlug)
        if (!isCurrent()) return
        if (target) {
          await navigateTo({ path: target, query: route.query, hash: route.hash }, { redirectCode: 301, replace: true })
          return
        }
        state.value = 'notFound'
        return
      }
      error.value = e
      state.value = 'error'
      handleApiError(e, 'チーム詳細取得')
    }
  }

  /** 'ok' になるたびに fn を呼ぶ。戻り値は無視する（Promise を返してよい）。本文 API は必ずここ（または state==='ok' の描画）から呼ぶこと。 */
  function onOk(fn: () => unknown): void {
    watch(state, (s) => { if (s === 'ok') void fn() }, { immediate: true })
  }

  /**
   * 承認をきっかけにした取り直し。ゲートの読み込み表示で入口部品が取り外されるので、
   * ok になって描いた後にページ本文の見出しへフォーカスを引き継ぐ（最初の表示・再試行では移さない）。
   */
  async function reloadAfterApproval(): Promise<void> {
    const loading = load()
    const mySeq = seq
    await loading
    if (mySeq !== seq || state.value !== 'ok') return
    await nextTick()
    if (mySeq !== seq) return
    stopFocusHandover = focusPageHeadingWhenReady()
  }

  if (getCurrentInstance()) provide(TEAM_ACCESS_GATE_RELOAD, reloadAfterApproval)

  watch(() => toValue(slug), () => { void load() })
  onBeforeUnmount(() => {
    ++seq
    stopFocusHandover?.()
  })
  void load()

  return { team, state, error, load, onOk }
}
