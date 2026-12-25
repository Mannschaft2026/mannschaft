<script setup lang="ts">
import type { SwapRequestResponse } from '~/types/shift'
import { formatClockTime, formatNumericLocalDate } from '~/utils/localDate'

const props = defineProps<{
  /** 対象チームの数値ID。slug 文字列ではない（BEは `@RequestParam Long teamId` で受ける） */
  teamId: number
  /**
   * 当該チームの管理者（ADMIN / DEPUTY_ADMIN）か。
   * 承認・却下は BE で管理者に限定されているため、UI の出し分けもこれに揃える。
   */
  canManage?: boolean
}>()

const shiftApi = useShiftApi()
const authStore = useAuthStore()
const notification = useNotification()
const { t, locale } = useI18n()
const { conflictMessage } = useShiftOverlapMessage()

const swaps = ref<SwapRequestResponse[]>([])
const loading = ref(true)
/** 取得失敗を握りつぶさず保持する。空表示と失敗を利用者が区別できるようにする */
const loadFailed = ref(false)
const { markIfDenied } = useScopeNotFound()

const currentUserId = computed<number | null>(() => authStore.currentUser?.id ?? null)

const statusConfig: Record<string, { labelKey: string; severity: string }> = {
  PENDING: { labelKey: 'shift.swap.list.statusPending', severity: 'warn' },
  ACCEPTED: { labelKey: 'shift.swap.list.statusAccepted', severity: 'info' },
  APPROVED: { labelKey: 'shift.swap.list.statusApproved', severity: 'success' },
  REJECTED: { labelKey: 'shift.swap.list.statusRejected', severity: 'danger' },
  CANCELLED: { labelKey: 'shift.swap.list.statusCancelled', severity: 'secondary' },
}

function statusLabel(status: string): string {
  const key = statusConfig[status]?.labelKey
  return key ? t(key) : status
}

function requesterLabel(swap: SwapRequestResponse): string {
  const name = swap.requesterName?.trim()
  return name
    ? t('shift.swap.list.requester', { name })
    : t('shift.swap.list.requesterUnavailable')
}

function accepterLabel(swap: SwapRequestResponse): string {
  if (swap.status === 'PENDING' || swap.accepterId == null) {
    return t('shift.swap.list.accepterUndecided')
  }
  const name = swap.accepterName?.trim()
  return name
    ? t('shift.swap.list.accepter', { name })
    : t('shift.swap.list.accepterUnavailable')
}

function slotDetails(swap: SwapRequestResponse): { date: string; timeRange: string } | null {
  if (!swap.slotDate || !swap.startTime || !swap.endTime) return null
  const date = formatNumericLocalDate(swap.slotDate, locale.value)
  const startTime = formatClockTime(swap.startTime, locale.value)
  const endTime = formatClockTime(swap.endTime, locale.value)
  if (!date || !startTime || !endTime) return null
  const separator = locale.value.split('-')[0]?.toLowerCase() === 'ja' ? '〜' : ' – '
  return { date, timeRange: `${startTime}${separator}${endTime}` }
}

function slotLabel(swap: SwapRequestResponse): string {
  const details = slotDetails(swap)
  if (!details) return t('shift.swap.list.slotUnavailable')
  const nextDay = swap.endsNextDay === true ? ` ${t('shift.swap.list.endsNextDay')}` : ''
  return `${t('shift.swap.list.slotDetails', details)}${nextDay}`
}

/**
 * 承諾ボタンを出す条件（BE の承諾資格に揃える。CMP-261223-1753）。
 *
 * BE（`ShiftSwapFacade#acceptSwapRequest`）は「当該チームのメンバー（SUPPORTER 不可）で、PENDING かつ申請者本人でなく、
 * 全体募集（OPEN_CALL）か、相手を指名した依頼（SPECIFIC）なら指名に自分が含まれる」ときだけ承諾を受け付ける
 * （指名外は管理者でも拒否される）。`accepterId` は承諾した瞬間に初めて確定するので条件に使わない。
 * 募集モードは BE が正規化して返す（isOpenCall だけが立つ旧行も OPEN_CALL）。募集モードが分からない行と、
 * ログインユーザーが未確定のときはボタンを出さない（押しても通らないボタンを見せない）。
 */
function canAccept(swap: SwapRequestResponse): boolean {
  const me = currentUserId.value
  if (me == null || swap.status !== 'PENDING' || swap.requesterId === me) return false
  return isAddressedTo(swap, me)
}

/**
 * 依頼がそのユーザーに宛てられているか（全体募集なら誰にでも、指名なら宛先に含まれる人だけ）。
 * 承諾の資格（canAccept）と承認の可否（canApprove）で共用する。募集モードが分からない行は宛てられていない扱い。
 */
function isAddressedTo(swap: SwapRequestResponse, userId: number): boolean {
  if (swap.recipientMode === 'OPEN_CALL') return true
  if (swap.recipientMode === 'SPECIFIC') return swap.targetUserIds?.includes(userId) === true
  return false
}

/**
 * カードに出す宛先の文言。指名の依頼が全体募集と区別でき、指名された本人が自分宛てだと分かるようにする。
 * 指名された人の名前は応答に無いので出さない。募集モードが分からない行には何も出さない。
 */
function recipientLabel(swap: SwapRequestResponse): string | null {
  if (swap.recipientMode === 'OPEN_CALL') return t('shift.swap.list.recipientOpenCall')
  if (swap.recipientMode !== 'SPECIFIC') return null
  const me = currentUserId.value
  return me != null && isAddressedTo(swap, me)
    ? t('shift.swap.list.recipientMe')
    : t('shift.swap.list.recipientSpecific')
}

/** 承認・却下は管理者かつ ACCEPTED のみ（BE は ACCEPTED 以外を受け付けない）。却下ボタンはこの条件で出す。 */
function canResolve(swap: SwapRequestResponse): boolean {
  return props.canManage === true && swap.status === 'ACCEPTED'
}

/**
 * 承認ボタンを出す条件（CMP-261223-1753）。BE（`ShiftSwapService#resolveSwapRequest`）は承認のときにも指名を確かめ、
 * 指名外の人が受諾した SPECIFIC の依頼（修正前に承諾されて残った依頼）の APPROVE を 403 COMMON_002 で拒む。
 * 押しても必ず通らない承認ボタンは出さない（却下はできる）。受諾者が未確定の行にも出さない。
 */
function canApprove(swap: SwapRequestResponse): boolean {
  return canResolve(swap) && swap.accepterId != null && isAddressedTo(swap, swap.accepterId)
}

/**
 * 承認ボタンが無い理由を出す条件。指名外の人が受諾した依頼に限る
 * （受諾者未確定・募集モード不明の行に「指名されていない人が引き受けた」と出すと事実と違うため）。
 */
function isAcceptedByUndesignated(swap: SwapRequestResponse): boolean {
  return (
    canResolve(swap) &&
    swap.recipientMode === 'SPECIFIC' &&
    swap.accepterId != null &&
    !isAddressedTo(swap, swap.accepterId)
  )
}

/** 申請者本人は PENDING の自分の依頼を取り下げられる。 */
function canCancel(swap: SwapRequestResponse): boolean {
  return swap.status === 'PENDING' && swap.requesterId === currentUserId.value
}

/**
 * 承諾・承認の失敗を通知する。時間が重なる割当（409 SHIFT_042）は、重なる枠の日時入りの理由を出す
 * （盤面・枠編集ダイアログと同じ作法）。それ以外は汎用文言。CMP-261125-2115
 */
function notifyResolveError(e: unknown): void {
  notification.error(conflictMessage(e, { context: 'swap' }) ?? t('shift.swap.list.actionFailed'))
}

async function load() {
  loading.value = true
  loadFailed.value = false
  try {
    swaps.value = await shiftApi.listSwapRequests(props.teamId)
  } catch (e) {
    // 握りつぶさない。「0件」と「取得失敗」を同じ空表示に潰すと不具合が恒久的に隠れる
    swaps.value = []
    // 非在籍・権限なし（403/404）は共通の「見つかりません」へ。トーストも再試行も出さない（CMP-261010-1814）
    if (markIfDenied(e)) return
    loadFailed.value = true
    notification.error(t('shift.swap.list.loadFailed'))
    console.error('[ShiftSwapList] 交換リクエスト取得に失敗', e)
  } finally {
    loading.value = false
  }
}

async function accept(id: number) {
  try {
    await shiftApi.acceptSwap(id)
    notification.success(t('shift.swap.list.acceptSucceeded'))
    await load()
  } catch (e) {
    notifyResolveError(e)
    console.error('[ShiftSwapList] 交代の承諾に失敗', e)
    // 重なりで拒否された依頼は状態が変わっていないが、他者の操作で古くなっている可能性があるため取り直す
    await load()
  }
}

async function approve(id: number) {
  try {
    // BE は大文字の APPROVE / REJECT を比較する（小文字を送ると必ず失敗する）
    await shiftApi.resolveSwap(id, { action: 'APPROVE' })
    notification.success(t('shift.swap.list.approveSucceeded'))
    await load()
  } catch (e) {
    notifyResolveError(e)
    console.error('[ShiftSwapList] 交代の承認に失敗', e)
    // 重なりで拒否された依頼は状態が変わっていないが、他者の操作で古くなっている可能性があるため取り直す
    await load()
  }
}

async function reject(id: number) {
  try {
    await shiftApi.resolveSwap(id, { action: 'REJECT' })
    notification.success(t('shift.swap.list.rejectSucceeded'))
    await load()
  } catch (e) {
    notification.error(t('shift.swap.list.actionFailed'))
    console.error('[ShiftSwapList] 交代の却下に失敗', e)
  }
}

async function cancel(id: number) {
  try {
    await shiftApi.deleteSwapRequest(id)
    notification.success(t('shift.swap.list.cancelSucceeded'))
    await load()
  } catch (e) {
    notification.error(t('shift.swap.list.actionFailed'))
    console.error('[ShiftSwapList] 交代の取り下げに失敗', e)
  }
}

onMounted(load)
</script>

<template>
  <div>
    <h3 class="mb-3 text-lg font-semibold">{{ t('shift.swap.list.title') }}</h3>
    <div v-if="loading"><Skeleton v-for="i in 3" :key="i" height="3rem" class="mb-2" /></div>
    <div v-else-if="swaps.length > 0" class="space-y-2">
      <div
        v-for="swap in swaps"
        :key="swap.id"
        :data-testid="`swap-row-${swap.id}`"
        class="flex flex-col gap-2 rounded-lg border border-surface-300 p-3 md:flex-row md:items-center md:gap-3 dark:border-surface-600"
      >
        <!-- md 未満は本文を全幅にし、ステータスとボタンを下へ回す（横並びだと本文列が潰れる） -->
        <div class="min-w-0 md:flex-1">
          <p class="text-sm">
            <span class="font-medium">{{ requesterLabel(swap) }}</span>
            <span class="text-surface-500"> → </span>
            <span class="font-medium">{{ accepterLabel(swap) }}</span>
          </p>
          <p class="text-xs text-surface-500">{{ slotLabel(swap) }}</p>
          <Tag
            v-if="recipientLabel(swap)"
            :data-testid="`swap-recipient-${swap.id}`"
            :value="recipientLabel(swap) ?? undefined"
            severity="secondary"
            class="max-w-full"
          />
          <p v-if="swap.reason" class="text-xs text-surface-400">
            {{ t('shift.swap.list.reason', { reason: swap.reason }) }}
          </p>
          <p
            v-if="isAcceptedByUndesignated(swap)"
            :data-testid="`swap-approve-blocked-${swap.id}`"
            class="text-xs text-red-600 dark:text-red-400"
          >
            {{ t('shift.swap.list.approveBlockedNotDesignated') }}
          </p>
        </div>
        <div class="flex flex-wrap items-center gap-2 md:shrink-0 md:flex-nowrap md:gap-3">
          <Tag
            :value="statusLabel(swap.status)"
            :severity="statusConfig[swap.status]?.severity ?? 'secondary'"
            rounded
            class="whitespace-nowrap"
          />
          <div class="ms-auto flex flex-wrap gap-1">
            <Button
              v-if="canAccept(swap)"
              :data-testid="`swap-accept-${swap.id}`"
              :label="t('shift.swap.accept')"
              icon="pi pi-check"
              severity="success"
              text
              rounded
              size="small"
              @click="accept(swap.id)"
            />
            <Button
              v-if="canApprove(swap)"
              :data-testid="`swap-approve-${swap.id}`"
              :label="t('shift.swap.approve')"
              icon="pi pi-verified"
              severity="success"
              text
              rounded
              size="small"
              @click="approve(swap.id)"
            />
            <Button
              v-if="canResolve(swap)"
              :data-testid="`swap-reject-${swap.id}`"
              :label="t('shift.swap.reject')"
              icon="pi pi-times"
              severity="danger"
              text
              rounded
              size="small"
              @click="reject(swap.id)"
            />
            <Button
              v-if="canCancel(swap)"
              :data-testid="`swap-cancel-${swap.id}`"
              :label="t('shift.swap.list.cancel')"
              icon="pi pi-undo"
              severity="secondary"
              text
              rounded
              size="small"
              @click="cancel(swap.id)"
            />
          </div>
        </div>
      </div>
    </div>
    <div
      v-else-if="loadFailed"
      class="rounded-lg border border-red-300 p-4 text-sm dark:border-red-700"
    >
      <p class="mb-2 text-red-600 dark:text-red-400">
        <i class="pi pi-exclamation-triangle mr-1" />{{ t('shift.swap.list.loadFailedBody') }}
      </p>
      <Button
        :label="t('shift.swap.list.reload')"
        icon="pi pi-refresh"
        size="small"
        outlined
        @click="load"
      />
    </div>
    <DashboardEmptyState
      v-else
      icon="pi pi-arrow-right-arrow-left"
      :message="t('shift.swap.list.empty')"
    />
  </div>
</template>
