<script setup lang="ts">
import GuardianSchoolAttendanceCards from '~/components/school/GuardianSchoolAttendanceCards.vue'

definePageMeta({ middleware: 'auth' })

const onboardingApi = useOnboardingApi()
const { captureQuiet } = useErrorReport()
const { t } = useI18n()
const { filterAvailable, isRouteAvailable } = useRouteAvailability()
const extendedScopeOpen = useExtendedScopeOpen()

const onboardingActiveCount = ref(0)

interface MyPageCard {
  label: string
  description: string
  icon: string
  to: string
  badgeRef?: Ref<number>
}

/**
 * ハブに並べるカードの定義。
 *
 * ラベル・説明は i18n 必須（CLAUDE.md「UIに表示する文字列は直書き禁止」）。
 * 遷移先ページが独自のタイトル/サブタイトル文言を持つ場合はそのキーを再利用し、
 * 持たない場合のみ `myPage.cards.*` に専用キーを置く（文言の二重管理を避けるため）。
 *
 * `computed` にしているのはロケール切替へ追従させるため（setup 時に t() を1回だけ
 * 呼ぶ旧実装では、言語を切り替えてもラベルが元の言語のまま残る）。
 */
const cards = computed<MyPageCard[]>(() => [
  {
    // CMP-260910-1118: チーム・組織へ出した参加申請を一箇所で追う入口
    label: t('joinRequest.mine.title'),
    description: t('joinRequest.mine.description'),
    icon: 'pi pi-user-plus',
    to: '/my/join-requests',
  },
  {
    label: t('village.myJoinRequests.title'),
    description: t('village.myJoinRequests.description'),
    icon: 'pi pi-file',
    to: '/my/village-join-requests',
  },
  {
    label: t('myPage.cards.onboarding.label'),
    description: t('myPage.cards.onboarding.description'),
    icon: 'pi pi-check-circle',
    to: '/my/onboarding',
    badgeRef: onboardingActiveCount,
  },
  {
    label: t('myPage.cards.shift.label'),
    description: t('myPage.cards.shift.description'),
    icon: 'pi pi-calendar',
    to: '/my/shift',
  },
  {
    // CMP-260909-1141 Phase 2: 自分が提出したシフト希望とその審査状況（PENDING/CONFIRMED/REJECTED）。
    // 直上の `/my/shift`（確定した割当のカレンダー）とは別画面であり、重複ではない。
    label: t('shift.myShifts.title'),
    description: t('shift.myShifts.description'),
    icon: 'pi pi-clock',
    to: '/my/shifts',
  },
  {
    // CMP-260909-1141 Phase 2: 曜日別の既定シフト希望（希望提出フォームの初期値）。
    label: t('shift.page.availability'),
    description: t('shift.availabilityDescription'),
    icon: 'pi pi-sliders-h',
    to: '/my/shift-availability',
  },
  {
    label: t('myPage.cards.reservations.label'),
    description: t('myPage.cards.reservations.description'),
    icon: 'pi pi-bookmark',
    to: '/my/reservations',
  },
  {
    label: t('myPage.cards.charts.label'),
    description: t('myPage.cards.charts.description'),
    icon: 'pi pi-file',
    to: '/my/charts',
  },
  {
    label: t('myPage.cards.performance.label'),
    description: t('myPage.cards.performance.description'),
    icon: 'pi pi-chart-line',
    to: '/my/performance',
  },
  {
    // F08.10 個人分析の発見可能性（§G.9）。i18n 済みラベルで「試合分析」への入口を追加。
    label: t('match.analytics.my_title'),
    description: t('match.analytics.my_subtitle'),
    icon: 'pi pi-chart-bar',
    to: '/me/match-analytics',
  },
  {
    label: t('myPage.cards.projects.label'),
    description: t('myPage.cards.projects.description'),
    icon: 'pi pi-briefcase',
    to: '/my/projects',
  },
  {
    label: t('myPage.cards.serviceRecords.label'),
    description: t('myPage.cards.serviceRecords.description'),
    icon: 'pi pi-history',
    to: '/my/service-records',
  },
  {
    label: t('myPage.cards.noShows.label'),
    description: t('myPage.cards.noShows.description'),
    icon: 'pi pi-times-circle',
    to: '/my/no-shows',
  },
  {
    label: t('myPage.cards.resume.label'),
    description: t('myPage.cards.resume.description'),
    icon: 'pi pi-file-pdf',
    to: '/my/resume',
  },
  {
    // F22.1 謝礼の受け取り・返金管理（受取側 ADMIN/本人）。
    label: t('market.payment.received.pageTitle'),
    description: t('market.payment.received.pageSubtitle'),
    icon: 'pi pi-wallet',
    to: '/me/recruitment-payments',
  },
  {
    // F03.11.1 キャンセル料の免除（受取先側の精算管理者・受取先本人・SYSTEM_ADMIN）。
    // 受取側の金銭を扱う画面であるため、謝礼の受け取り（/me/recruitment-payments）の隣に置く。
    label: t('recruitment.cancellationFeeWaive.pageTitle'),
    description: t('recruitment.cancellationFeeWaive.pageDescription'),
    icon: 'pi pi-ban',
    to: '/me/recruitment-cancellation-fees',
  },
  {
    // CMP-260909-1141 Phase 1: 領収書一覧（自分向け）。実装済みだが導線が1本も無かった。
    label: t('payment.receipt.title'),
    description: t('myPage.cards.receipts.description'),
    icon: 'pi pi-receipt',
    to: '/me/payments/receipts',
  },
  {
    // CMP-260909-1141 Phase 1: 後見まとめ払い（管理する子どもの未払い会費の一括決済）。
    label: t('payment.guardianBulkPayment.title'),
    description: t('payment.guardianBulkPayment.subtitle'),
    icon: 'pi pi-credit-card',
    to: '/me/guardianship/bulk-payment',
  },
  {
    // CMP-260909-1141 Phase 1: 大会参加費の Connect 決済。
    label: t('tournamentFee.pageTitle'),
    description: t('myPage.cards.tournamentFees.description'),
    icon: 'pi pi-trophy',
    to: '/me/tournament-fees',
  },
])

/**
 * 機能フラグで閉じられている・先行リリースで閉鎖中のカードを落とす。
 *
 * ## なぜ必要か
 * ここに並ぶカードのうち複数は `GATE_ROUTE_MAP` のガード対象や範囲外の閉鎖表の配下にある。
 * フラグを閉じた瞬間、カードは見えるのにクリックすると `middleware/feature-gate.global.ts` に弾かれて
 * `/dashboard` へ戻される（閉鎖中なら閉鎖表示になる）、という壊れ方をする。
 * ナビ層（ここ）と route 層（middleware）で同じ判定を使い、見えるものは必ず踏める状態を保つ。
 *
 * ## 判定を複製しない
 * 判定は共通部品 `useRouteAvailability().filterAvailable`（先行リリース A4-2。CMP-261201-2347）に委ねる。
 * ここに gate_key や閉鎖先を手書きすると片方だけ直される事故が起きる。
 *
 * ## 未取得時は隠す（fail-closed）
 * 公開フラグ・閉鎖状態のどちらも、取得前・取得失敗のときは「ガード対象カードが出ない」側に倒れる。
 * route 層と同じく fail-open（踏めないカードを見せる）にはしない。
 * どちらの対象でもないカードはフラグ状態に一切依存せず常に出る。
 */
const visibleCards = computed<MyPageCard[]>(() => filterAvailable(cards.value, (card) => card.to))

const schoolAttendancePath = '/my/school-attendance'
// 児童カードはリンク先が動的なので、取得開始前に公開範囲と機能別キーを確認する。
const schoolAttendanceAvailable = computed(() =>
  extendedScopeOpen.value && isRouteAvailable(schoolAttendancePath),
)

/**
 * オンボーディング進捗の件数を取る。オンボーディングは範囲外なので、閉鎖中（未取得・取得失敗を含む）は
 * カードを出さず、この API も呼ばない（A4-2。マスター裁可 2026-12-11）。
 */
async function loadOnboardingCount() {
  try {
    const progresses = await onboardingApi.listMyProgresses()
    onboardingActiveCount.value = progresses.filter((p) => p.status === 'IN_PROGRESS').length
  } catch (error) {
    captureQuiet(error, { context: 'MyPageHub: オンボーディング件数取得' })
  }
}

// 閉鎖状態はハイドレーション後に確定し得る（SSR では取らない）ので、開放と分かったときに 1 回だけ取得する
onMounted(() => {
  let requested = false
  watch(
    extendedScopeOpen,
    (open) => {
      if (!open || requested) return
      requested = true
      void loadOnboardingCount()
    },
    { immediate: true },
  )
})
</script>

<template>
  <div class="mx-auto max-w-5xl">
    <PageHeader :title="t('myPage.pageTitle')" />

    <div class="grid grid-cols-2 gap-3 md:grid-cols-3 lg:grid-cols-4">
      <NuxtLink
        v-for="card in visibleCards"
        :key="card.to"
        :to="card.to"
        class="relative flex flex-col items-center gap-2 rounded-xl border border-surface-200 bg-surface-0 p-4 transition-shadow hover:shadow-md dark:border-surface-700 dark:bg-surface-900"
      >
        <i :class="card.icon" class="text-3xl text-primary" />
        <p class="text-center text-sm font-semibold text-surface-800 dark:text-surface-100">
          {{ card.label }}
        </p>
        <p class="line-clamp-2 text-center text-xs text-surface-500">
          {{ card.description }}
        </p>
        <span
          v-if="card.badgeRef && card.badgeRef.value > 0"
          class="absolute -top-1 -right-1 flex h-5 min-w-5 items-center justify-center rounded-full bg-red-500 px-1.5 text-[10px] font-bold text-white"
        >
          {{ card.badgeRef.value }}
        </span>
      </NuxtLink>
    </div>
    <GuardianSchoolAttendanceCards
      v-if="schoolAttendanceAvailable"
      :attendance-path="schoolAttendancePath"
    />
  </div>
</template>
