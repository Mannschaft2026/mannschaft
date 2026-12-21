import type { GateCheckResponse } from '~/types/payment'
import type { AnnouncementScopeType } from '~/types/announcement'
import { onScopeDispose, ref, shallowRef } from 'vue'
import { useNuxtApp } from 'nuxt/app'
import { useContentGateApi } from '~/composables/useContentGateApi'
import { useErrorHandler } from '~/composables/useErrorHandler'
import { CONTENT_GATE_NOT_FOUND_CODE } from '~/utils/contentGateErrors'

/**
 * CMP-261205-0005: お知らせ一覧（チームのお知らせページ・ダッシュボードのウィジェット）のロック表示。
 *
 * <p>一覧の項目が LOCKED のとき、ペイウォール判定（gate-check）を呼んでロックのモーダル（PaywallLock）に渡す状態を持つ。
 * 判定に失敗したときは<b>遷移を許さない（fail-closed）</b>:</p>
 * <ul>
 *   <li>404 CONTENT_NOT_FOUND（コード PAYMENT_015。期限切れ・削除・権限喪失）: 一覧から外し、「このお知らせは表示できなくなりました」を出す。</li>
 *   <li>ただし {@code keepOnNotFound} が真の項目（チームのダッシュボードに出る組織の告知）は、404 が不在を意味するとは
 *       限らない。宛先チームの役割（委任資格 Qa）だけで一覧に出ていることがあり、gate-check は Qa を見ない（委任資格を
 *       通常の API に流用しない ALIC-1 の決まり）ため、実在していても 404 になる。この項目は一覧から外さず、ロック中で
 *       開けないことだけを知らせる（遷移はしない）。</li>
 *   <li>それ以外: handleApiError で知らせる。</li>
 * </ul>
 * <p>案内リンク（購入できない閲覧者向けのスコープのページ）の解決はロック表示の補助なので、失敗してもロック表示は保ち、
 * リンクだけ出さずにエラーを通知する。</p>
 */

/** 一覧の項目のうち、ロック表示に必要な情報だけ。 */
export interface AnnouncementGateTarget {
  id: number
  scopeType: AnnouncementScopeType
  scopeId: string | number
}

/** 購入できない閲覧者への案内に添えるスコープのページ（無ければ link/kind とも null）。 */
export interface PaywallScopeLink {
  link: string | null
  kind: AnnouncementScopeType | null
}

export const NO_PAYWALL_SCOPE_LINK: PaywallScopeLink = Object.freeze({ link: null, kind: null })

/**
 * 当該スコープ（このページ・このウィジェットのチーム/組織）のお知らせなら、そのページへの案内リンクを返す
 * （CMP-261203-1523 のチームお知らせページと同じ規則: scopeType と数値の scopeId が一致するときだけ）。
 */
export function paywallScopeLinkFor(
  item: Pick<AnnouncementGateTarget, 'scopeType' | 'scopeId'>,
  scope: { scopeType: AnnouncementScopeType; numericId: number | null; slug: string | null | undefined },
): PaywallScopeLink {
  if (item.scopeType !== scope.scopeType || scope.numericId == null || !scope.slug) return NO_PAYWALL_SCOPE_LINK
  if (Number(item.scopeId) !== scope.numericId) return NO_PAYWALL_SCOPE_LINK
  const base = scope.scopeType === 'TEAM' ? '/teams/' : '/organizations/'
  return { link: `${base}${encodeURIComponent(scope.slug)}`, kind: scope.scopeType }
}

/** gate-check の 404（不在・不可視・期限切れ・削除と同一の CONTENT_NOT_FOUND = PAYMENT_015）か。 */
export function isContentNotFound(error: unknown): boolean {
  const value = error as { data?: { error?: { code?: string } } }
  return value?.data?.error?.code === CONTENT_GATE_NOT_FOUND_CODE
}

/**
 * gate-check の結果。
 * - LOCKED: ロックのモーダルを開いた（遷移しない）
 * - ACCESSIBLE: 支払い済みなどで閲覧できる（呼び出し側が通常の導線へ進む）
 * - STOPPED: 判定に失敗した・別の判定に追い越された（遷移しない）
 */
export type AnnouncementGateOutcome = 'LOCKED' | 'ACCESSIBLE' | 'STOPPED'

interface PaywallGateOptions {
  /** ロック表示の案内リンクを解決する（失敗はロック表示を保ったまま通知する）。 */
  resolveScopeLink: (item: AnnouncementGateTarget) => PaywallScopeLink | Promise<PaywallScopeLink>
  /** 404 CONTENT_NOT_FOUND（PAYMENT_015）のとき、一覧から外す。 */
  onUnavailable: (item: AnnouncementGateTarget) => void
  /**
   * 404 が不在を意味するとは限らない項目か（真なら一覧から外さず、ロック中で開けないことだけを知らせる）。
   * チームのダッシュボードに出る組織の告知（宛先資格 Qa だけで出ていることがある）に使う。
   */
  keepOnNotFound?: (item: AnnouncementGateTarget) => boolean
}

export function useAnnouncementPaywallGate(options: PaywallGateOptions) {
  const { checkAccess } = useContentGateApi()
  const { handleApiError } = useErrorHandler()
  // トーストは useAnnouncementFeed と同じく構築時に掴んだ nuxtApp 経由で出す（useToast を setup で要求しない）
  const nuxtApp = useNuxtApp()
  function warnUnavailable(): void {
    const toast = nuxtApp.$toast as { add: (opts: Record<string, unknown>) => void } | undefined
    toast?.add({ severity: 'warn', summary: nuxtApp.$i18n.t('announcement.no_longer_available'), life: 5000 })
  }
  function infoLocked(): void {
    const toast = nuxtApp.$toast as { add: (opts: Record<string, unknown>) => void } | undefined
    toast?.add({ severity: 'info', summary: nuxtApp.$i18n.t('announcement.preview.locked'), life: 5000 })
  }

  const visible = ref(false)
  const loading = ref(false)
  const result = shallowRef<GateCheckResponse | null>(null)
  const scopeLink = shallowRef<PaywallScopeLink>(NO_PAYWALL_SCOPE_LINK)
  let sequence = 0

  async function check(item: AnnouncementGateTarget): Promise<AnnouncementGateOutcome> {
    const request = ++sequence
    loading.value = true
    result.value = null
    scopeLink.value = NO_PAYWALL_SCOPE_LINK
    let data: GateCheckResponse
    try {
      data = (await checkAccess('ANNOUNCEMENT', item.id)).data
    }
    catch (reason) {
      if (request !== sequence) return 'STOPPED'
      loading.value = false
      if (isContentNotFound(reason) && options.keepOnNotFound?.(item)) {
        infoLocked()
      }
      else if (isContentNotFound(reason)) {
        options.onUnavailable(item)
        warnUnavailable()
      }
      else {
        handleApiError(reason)
      }
      return 'STOPPED'
    }
    if (request !== sequence) return 'STOPPED'
    loading.value = false
    // 形の崩れた応答は閲覧可と見なさない（fail-closed）。accessible=true のときだけ通常の導線へ進む。
    if (data?.accessible === true) return 'ACCESSIBLE'
    result.value = data ?? { accessible: false, titleHidden: false, requiredItems: [] }
    visible.value = true
    try {
      const resolved = await options.resolveScopeLink(item)
      if (request === sequence) scopeLink.value = resolved
    }
    catch (reason) {
      if (request === sequence) {
        scopeLink.value = NO_PAYWALL_SCOPE_LINK
        handleApiError(reason)
      }
    }
    return 'LOCKED'
  }

  function close(): void {
    ++sequence
    visible.value = false
    loading.value = false
    result.value = null
    scopeLink.value = NO_PAYWALL_SCOPE_LINK
  }

  onScopeDispose(() => { ++sequence })
  return { visible, loading, result, scopeLink, check, close }
}
