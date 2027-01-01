<script setup lang="ts">
// NuxtLink は #components から明示 import して `<component :is>` に **コンポーネント実体**を渡す。
//
// 【重要・実機で踏んだ罠】`:is="'NuxtLink'"`（文字列）は動かない。Vue は文字列を
// resolveDynamicComponent → ローカル/グローバル登録の解決に掛けるが、Nuxt の components
// 自動 import は「テンプレートに `<NuxtLink>` というタグが literal で現れる」ことを引き金に
// import を注入する仕組みのため、`:is` の文字列だけでは登録されない。解決に失敗した文字列は
// **そのままネイティブ要素名として描画される**ので、`<nuxtlink>` という未知要素（href 無し・
// クリックしても遷移しない死んだリンク）が静かに出来上がる。TypeScript も lint も検知しない。
import type { Component } from 'vue'
import { buildAdminScopeQuery } from '~/composables/useScopeAdminMenuItems'
import { NuxtLink } from '#components'

/**
 * F10.1.1 P2a — チーム管理コンソール L2 ハブ（骨格）。
 *
 * 設計書: docs/features/F10.1.1_team_org_admin_console/01_console_routes.md §2
 *
 * <p>アクセス制御は `admin-console` ミドルウェア（§5）で行う（取得失敗と権限不足を区別し、
 * 権限不足はスコープトップへリダイレクト＋トースト・取得失敗は再試行画面）。
 * ページ本体では二重防御として `useRoleAccess` の `isAdminOrDeputy` でカード表示を制御する。
 *
 * <p>各カードは該当する既存ルートへ導線を張る（P2a スコープ）。承認待ち（`/admin/approvals`）は
 * 未整備（P4）のため「近日公開」プレースホルダのままだが、P2b で横断集約 API
 * （`admin-action-required`・03）を消費して件数バッジを点火する。集計失敗（degraded）の
 * ドメインがある場合は 0 件と混同せず「一部集計できず」を明示し、API 自体の取得失敗は
 * 握りつぶさずバッジ非表示＋小さな注記で穏当に扱う（03 §4.3）。
 */
definePageMeta({
  layout: 'team',
  middleware: ['auth', 'admin-console'],
})

interface AdminConsoleCard {
  key: string
  titleKey: string
  descKey: string
  icon: string
  /** 既存ルートが整備済みのカードのみ to を持つ。未整備カードは to: null（プレースホルダ）。 */
  to: string | null
  /** 横断承認待ちバッジを点火するカードか（approvals のみ true）。 */
  showApprovalsBadge?: boolean
}

const route = useRoute()
const { t } = useI18n()

const teamSlug = computed(() => String(route.params.slug))
const { state: gateState, error: gateError, load: reloadGate, onOk: onGateOk } = useTeamAccessGate(teamSlug)
const { isAdminOrDeputy, loadPermissions } = useRoleAccess('team', teamSlug)
const { getAdminActionRequired } = useScopeTabApi()

// P2b: 横断承認待ち集約のバッジ状態。
// pending: total_pending（degraded ドメインは加算されない）。
// degraded: いずれかのドメインが集計失敗（0 件と区別して注記）。
// fetchFailed: API 自体の取得失敗（症状を隠さず非表示＋注記）。
const approvalsPending = ref<number | null>(null)
const approvalsDegraded = ref(false)
const approvalsFetchFailed = ref(false)

async function loadAdminActionRequired() {
  try {
    // バッジ用途のため preview_size=0（件数のみ・プレビュー不要）。
    const summary = await getAdminActionRequired('TEAM', teamSlug.value, 0)
    approvalsPending.value = summary.totalPending
    approvalsDegraded.value = summary.domains.some((d) => d.degraded)
    approvalsFetchFailed.value = false
  } catch {
    // 取得失敗は握りつぶさず、バッジ非表示＋注記で穏当に表示する（症状を隠さない）。
    approvalsPending.value = null
    approvalsDegraded.value = false
    approvalsFetchFailed.value = true
  }
}

// 二重防御用にページ本体でも権限を解決（ミドルウェアが本丸・ここは表示制御）。
onGateOk(() => {
  void loadPermissions()
  void loadAdminActionRequired()
  void ensureNumericScopeId()
})

// 管理者ダッシュボード（/admin/*）は現在スコープの数値 ID で動くため、ID が確定してからカードを出す。
const {
  alignedNumericScopeId,
  loadError: scopeListError,
  ensureLoaded: ensureNumericScopeId,
} = useAlignedScopeNumericId('team', teamSlug, () => isAdminOrDeputy.value)

const base = computed(() => `/teams/${teamSlug.value}`)

// 01 §2.3 表示カードと導線（team）。リンク先は実在ルートに合わせる（P2a）。
const { filterAvailable } = useRouteAvailability()
// 見出しの説明・承認待ちの説明は、開放中だけ範囲外の機能に触れる従来の文言を出す。閉鎖中・未取得・取得失敗は閉鎖用（陣 A4-7 T12）
const extendedScopeOpen = useExtendedScopeOpen()
const allCards = computed<AdminConsoleCard[]>(() => [
  { key: 'personReports', titleKey: 'adminConsole.personReports.title', descKey: 'adminConsole.personReports.description', icon: 'pi pi-flag', to: `${base.value}/admin/person-reports` },
  {
    key: 'reservations',
    titleKey: 'adminConsole.cards.reservations.title',
    descKey: 'adminConsole.cards.reservations.desc',
    icon: 'pi pi-calendar-clock',
    to: `${base.value}/admin/reservations`,
  },
  {
    key: 'budget',
    titleKey: 'adminConsole.cards.budget.title',
    descKey: 'adminConsole.cards.budget.desc',
    icon: 'pi pi-wallet',
    to: `${base.value}/budget`,
  },
  {
    key: 'paymentRequests',
    titleKey: 'payment.membership.paymentRequest.adminTitle',
    descKey: 'payment.membership.paymentRequest.adminDescription',
    icon: 'pi pi-file-edit',
    to: `${base.value}/payment-requests`,
  },
  {
    key: 'approvals',
    titleKey: 'adminConsole.cards.approvals.title',
    descKey: extendedScopeOpen.value ? 'adminConsole.cards.approvals.desc' : 'adminConsole.cards.approvals.desc_closed',
    icon: 'pi pi-inbox',
    // /admin/approvals は P4 で整備。P2b でも導線は未整備（リンクしない）だが件数バッジは点火する。
    to: null,
    showApprovalsBadge: true,
  },
  ...(alignedNumericScopeId.value === null
    ? []
    : [{
        key: 'dashboard',
        titleKey: 'adminConsole.cards.dashboard.title',
        descKey: 'adminConsole.cards.dashboard.desc',
        icon: 'pi pi-chart-bar',
        to: `/admin/dashboard?${buildAdminScopeQuery('team', alignedNumericScopeId.value)}`,
      }]),
  {
    key: 'members',
    titleKey: 'adminConsole.cards.members.title',
    descKey: 'adminConsole.cards.members.desc',
    icon: 'pi pi-users',
    to: `${base.value}/members`,
  },
  {
    key: 'member-cards',
    titleKey: 'memberCardAdmin.title',
    descKey: 'memberCardAdmin.description',
    icon: 'pi pi-id-card',
    to: `${base.value}/member-cards`,
  },
  {
    key: 'settings',
    titleKey: 'adminConsole.cards.settings.title',
    descKey: 'adminConsole.cards.settings.desc',
    icon: 'pi pi-cog',
    to: `${base.value}/admin/settings`,
  },
])

// 先行リリースの範囲外（予算・支払いなど）のカードは、閉鎖中・閉鎖状態が未取得のときは出さない（A4-2）。to が null のカードは対象外
const cards = computed<AdminConsoleCard[]>(() =>
  filterAvailable(allCards.value, (card) => card.to ?? '/'),
)

/**
 * カードを何で描画するか。
 * - 遷移先あり → NuxtLink（**文字列 'NuxtLink' ではなくコンポーネント実体**。上記 import の注参照）
 * - 遷移先なし（近日公開） → div
 */
function cardTag(card: AdminConsoleCard): Component | string {
  return card.to ? NuxtLink : 'div'
}
</script>

<template>
  <div>
    <ScopeDeniedEntry v-if="gateState === 'notFound'" scope-type="TEAM" :slug="teamSlug" />
    <div v-else-if="gateState === 'loading'" class="flex justify-center py-8">
      <LoadingBounce />
    </div>
    <DashboardErrorState v-else-if="gateState === 'error'" :error="gateError" @retry="reloadGate" />
    <template v-else>
        <div class="space-y-6 p-4 md:p-6">
          <template v-if="isAdminOrDeputy">
            <header>
              <h1 class="text-2xl font-bold">
                {{ t('adminConsole.team.title') }}
              </h1>
              <p class="mt-1 text-sm text-surface-600 dark:text-surface-400">
                {{ extendedScopeOpen ? t('adminConsole.team.subtitle') : t('adminConsole.team.subtitle_closed') }}
              </p>
            </header>

            <!-- 数値 ID を得られずダッシュボードのカードを出せないときは、黙って消さず理由を示す -->
            <DashboardErrorState
              v-if="scopeListError !== null"
              testid="admin-console-scope-list-error"
              :error="scopeListError"
              :title="t('adminConsole.sidebarAdminMenu.loadError.title')"
              :message="t('adminConsole.sidebarAdminMenu.loadError.message')"
              :show-retry="true"
              @retry="ensureNumericScopeId"
            />

            <section class="grid gap-4 sm:grid-cols-2 lg:grid-cols-3">
              <component
                :is="cardTag(card)"
                v-for="card in cards"
                :key="card.key"
                :to="card.to ?? undefined"
                :class="[
                  'relative flex flex-col rounded-xl border p-5 shadow-sm transition',
                  card.to
                    ? 'border-surface-200 bg-white hover:border-primary-400 hover:shadow-md dark:border-surface-700 dark:bg-surface-900'
                    : 'cursor-default border-dashed border-surface-300 bg-surface-50 dark:border-surface-600 dark:bg-surface-800/40',
                ]"
              >
                <!-- 横断承認待ちバッジ（P2b 点火・approvals カードのみ）。
                     件数 > 0 のとき赤バッジ。degraded のときは 0 件と区別する注記。
                     取得失敗は握りつぶさず注記で穏当に表示する（03 §4.3）。 -->
                <span
                  v-if="card.showApprovalsBadge && approvalsPending !== null && approvalsPending > 0"
                  class="absolute right-3 top-3 inline-flex min-w-[1.5rem] items-center justify-center rounded-full bg-red-500 px-1.5 py-0.5 text-xs font-semibold text-white"
                >
                  {{ approvalsPending }}
                </span>
                <span
                  v-else-if="card.showApprovalsBadge && approvalsDegraded"
                  class="absolute right-3 top-3 inline-flex items-center gap-1 rounded-full bg-amber-100 px-2 py-0.5 text-[0.7rem] font-medium text-amber-700 dark:bg-amber-900/40 dark:text-amber-300"
                >
                  <i class="pi pi-exclamation-triangle text-[0.7rem]" aria-hidden="true" />
                  {{ t('adminConsole.approvalsBadge.degraded') }}
                </span>
                <span
                  v-else-if="card.showApprovalsBadge && approvalsFetchFailed"
                  class="absolute right-3 top-3 text-[0.7rem] font-medium text-surface-400 dark:text-surface-500"
                >
                  {{ t('adminConsole.approvalsBadge.fetchFailed') }}
                </span>

                <div class="flex items-center gap-2">
                  <i :class="[card.icon, 'text-lg text-primary-600 dark:text-primary-400']" aria-hidden="true" />
                  <h2 class="text-base font-semibold">
                    {{ t(card.titleKey) }}
                  </h2>
                </div>
                <p class="mt-2 flex-1 text-sm text-surface-600 dark:text-surface-400">
                  {{ t(card.descKey) }}
                </p>
                <span
                  v-if="card.to"
                  class="mt-3 inline-block text-sm font-medium text-primary-600 dark:text-primary-400"
                >
                  &rarr;
                </span>
                <span
                  v-else
                  class="mt-3 inline-block text-xs font-medium text-surface-400 dark:text-surface-500"
                >
                  {{ t('adminConsole.comingSoon') }}
                </span>
              </component>
            </section>
          </template>
        </div>
    </template>
  </div>
</template>
