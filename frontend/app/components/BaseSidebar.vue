<script setup lang="ts">
import { featureForSidebar } from '~/constants/featureDisplay'
import type { SidebarCategory, SidebarItem } from '~/types/sidebar'
import { RECEIPT_MANAGE_PERMISSION, resolveReceiptManage } from '~/utils/receiptAccess'

const props = defineProps<{
  scopeType: 'team' | 'organization'
  scopeId: string
  categories: SidebarCategory[]
  /**
   * 管理者/メンバーレンズが「メンバー」プレビュー中か（true=メンバー項目のみに絞る）。
   * CMP-260917-1351 課題A: レンズはあくまで表示の絞り込み（プレビュー）であり、実ロールの
   * 昇格には使わない。ここでの判定は常に自前で取得した実ロール（roleName/isAdmin/
   * isAdminOrDeputy、下の useRoleAccess 参照）が土台であり、レンズは ADMIN/DEPUTY_ADMIN 項目を
   * 追加で隠す方向にしか働かない（実ロールが MEMBER のユーザーに、レンズを「管理者」にしても
   * 管理者項目が見えることは無い）。省略時（チーム等・レンズ機構を持たないスコープ）は
   * 従来どおり実ロールのみで判定する。
   */
  memberLensActive?: boolean
}>()

const emit = defineEmits<{
  tabNavigate: [item: SidebarItem]
}>()

// ロールアクセス
const { roleName, isAdmin, isScopeAdmin, can, isAdminOrDeputy, loadPermissions } = useRoleAccess(props.scopeType, toRef(props, 'scopeId'))

// 時給設定の導線（CMP-261125-2114）: MANAGE_SHIFTS 無しの副管理者は、チームのシフト設定の「他メンバーの時給の閲覧を許可」が
// ON のときだけ見られる。切替の値は副管理者のときだけ取得する（管理者・一般メンバーに無駄な要求を撃たない）。
const deputyHourlyRateViewEnabled = ref(false)
const { getShiftSettings } = useTeamShiftSettingsApi()
const { handleApiError } = useErrorHandler()

function shiftPermission(hourlyRateViewEnabled: boolean) {
  return resolveShiftPermission({
    roleName: roleName.value,
    isScopeAdmin: isScopeAdmin.value,
    permissions: can(MANAGE_SHIFTS_PERMISSION) ? [MANAGE_SHIFTS_PERMISSION] : [],
    deputyShiftViewEnabled: false,
    deputyHourlyRateViewEnabled: hourlyRateViewEnabled,
  })
}

const featureVisibility = useScopeFeatureVisibility(() => props.scopeType, () => props.scopeId, roleName, () => !!props.memberLensActive)

const loyaltyAccess = useLoyaltyStaffAccess(toRef(props, 'scopeId'), computed(() => props.scopeType === 'team' ? roleName.value : null), isScopeAdmin, can)

// MEMBER以上判定（SUPPORTER/GUEST/未加入は除外）
const isMember = computed(() =>
  roleName.value !== null
  && roleName.value !== 'SUPPORTER'
  && roleName.value !== 'GUEST',
)

// モジュール有効スラッグセット
const enabledSlugs = ref<Set<string>>(new Set())
const loadState = ref<'loading' | 'error' | 'loaded'>('loading')
const loadError = shallowRef<unknown>()

// モジュールAPI
const { getOrganizationModules } = useOrganizationModuleApi()
const { getTeamModules } = useModuleApi()

const { isRouteAvailable } = useRouteAvailability()

// 項目表示判定
function isItemVisible(item: SidebarItem): boolean {
  const feature = item.requiredRole === 'MEMBER' && !item.absolutePath ? featureForSidebar(item.path, props.scopeType) : undefined
  if (!featureVisibility.isVisible(feature)) return false
  // リンク先が閉鎖中（閉鎖状態が未取得を含む）・機能ゲートが閉じている（OFF・未取得）項目は SYSTEM_ADMIN にも出さない（fail-closed）。
  // route 層の middleware も同じ判定で弾くため、踏めない導線を作らない。判定はスコープの絶対パスを組み立てて共通部品に委ねる
  // （先行リリース A4-2。CMP-261201-2347）。access による個別判定（シフト設定等）より先に見る。先に access で確定させるとゲートが効かない（CMP-261014-1425）。
  if (isLinkItem(item) && !isRouteAvailable(itemLinkTo(item))) return false
  if (item.access === 'scope-admin') return !props.memberLensActive && isScopeAdmin.value
  // シフト管理（CMP-261125-2114）: ADMIN、または MANAGE_SHIFTS を持つ DEPUTY_ADMIN だけ（MEMBER に付いていても BE が 403 のため出さない）。SYSTEM_ADMIN は特別扱いしない。
  if (item.access === 'shift-manage') return !props.memberLensActive && (isScopeAdmin.value || (roleName.value === 'DEPUTY_ADMIN' && can('MANAGE_SHIFTS')))
  // ブログ設定（CMP-261207-0833）: ADMIN、または MANAGE_CONTENT を持つ DEPUTY_ADMIN だけ（BE の BlogScopeSettingsAccessGuard と同じ）。SYSTEM_ADMIN は特別扱いしない。
  if (item.access === 'content-manage') return !props.memberLensActive && (isScopeAdmin.value || (roleName.value === 'DEPUTY_ADMIN' && can('MANAGE_CONTENT')))
  // 時給設定（CMP-261125-2114）: ADMIN・MANAGE_SHIFTS 付き副管理者・時給閲覧切替が ON の副管理者だけ。見えない人に行き止まりの導線を出さない。
  if (item.access === 'shift-hourly-rate') return !props.memberLensActive && shiftPermission(deputyHourlyRateViewEnabled.value).canViewHourlyRate
  if (item.access === 'loyalty-operate') return !props.memberLensActive && loyaltyAccess.allowed.value
  // シフト予算の読取APIと同じ境界。BUDGET_ADMIN単独では読取を許可しない。
  if (item.access === 'shift-budget-view'
    && (props.scopeType !== 'organization' || props.memberLensActive
      || (roleName.value !== 'SYSTEM_ADMIN' && !can('BUDGET_VIEW')))) return false
  // 領収書（CMP-261208-1107）: ADMIN、または RECEIPT_MANAGE を委譲された DEPUTY_ADMIN だけ。BE（ReceiptManageAccessGuard）は
  // MEMBER に付いた RECEIPT_MANAGE も、スコープの管理者でない SYSTEM_ADMIN も 403 にするため出さない。モジュール判定は残す。
  if (item.access === 'receipt-manage') {
    if (props.memberLensActive) return false
    if (item.moduleSlug !== null && !enabledSlugs.value.has(item.moduleSlug)) return false
    return resolveReceiptManage({
      isScopeAdmin: isScopeAdmin.value,
      roleName: roleName.value,
      permissions: can(RECEIPT_MANAGE_PERMISSION) ? [RECEIPT_MANAGE_PERMISSION] : [],
    })
  }
  // レンズが「メンバー」プレビュー中は SYSTEM_ADMIN バイパスも効かせない（実ロールを問わず
  // メンバー項目のみに絞る＝プレビューとして機能させる）。
  if (roleName.value === 'SYSTEM_ADMIN' && !props.memberLensActive) return true
  if (!isMember.value) return false
  if (item.moduleSlug !== null && !enabledSlugs.value.has(item.moduleSlug)) return false
  if (props.memberLensActive) {
    // レンズ=メンバー: 実ロールに関わらず ADMIN/DEPUTY_ADMIN 項目は隠す（狭める方向のみ）。
    if (item.requiredRole === 'DEPUTY_ADMIN' || item.requiredRole === 'ADMIN') return false
    return true
  }
  if (item.requiredRole === 'DEPUTY_ADMIN' && !isAdminOrDeputy.value) return false
  if (item.requiredRole === 'ADMIN' && !isAdmin.value) return false
  return true
}

// カテゴリ表示判定（全項目が非表示なら隠す）
function isCategoryVisible(category: SidebarCategory): boolean {
  return category.items.some(item => isItemVisible(item))
}

// ベースパス
const basePath = computed(() =>
  props.scopeType === 'organization'
    ? `/organizations/${props.scopeId}`
    : `/teams/${props.scopeId}`,
)

// 時給閲覧切替の取得世代。アンマウントや再取得で古くなった応答の通知・反映を捨てるために使う。
let hourlyRateViewGeneration = 0
onUnmounted(() => { hourlyRateViewGeneration++ })

/** MANAGE_SHIFTS 無しの副管理者のときだけ、時給閲覧切替を取得する。 */
async function loadHourlyRateViewSwitch() {
  const generation = ++hourlyRateViewGeneration
  deputyHourlyRateViewEnabled.value = false
  if (props.scopeType !== 'team') return
  if (!shiftPermission(false).isDeputyWithoutManage) return
  try {
    const settings = await getShiftSettings(props.scopeId)
    if (generation !== hourlyRateViewGeneration) return
    deputyHourlyRateViewEnabled.value = settings.deputyHourlyRateViewEnabled === true
  }
  catch (error) {
    if (generation !== hourlyRateViewGeneration) return
    // サイドバーは導線の出し分けにしか使わない。403/404（退会済みで membership が無い等）は
    // 「閲覧不可」という正常な結果なので、通知せず OFF（導線を出さない）に倒す。
    // 5xx・ネットワークエラーだけを利用者へ通知する（導線は同じく OFF）。
    const status = (error as { statusCode?: number, status?: number, response?: { status?: number } } | null)
    const code = status?.statusCode ?? status?.status ?? status?.response?.status
    if (code === 403 || code === 404) return
    handleApiError(error)
  }
}

// 初回と再試行で権限を確認し、表示判定に必要なモジュールを取り直す。取得失敗は「権限なし」や
// 「モジュール未有効」と区別し、利用者が再試行できるエラー面へ送る。
async function loadSidebar() {
  loadState.value = 'loading'
  loadError.value = undefined
  enabledSlugs.value = new Set()
  try {
    const result = await loadPermissions()
    if (!result.ok) throw result.error
    // SYSTEM_ADMINの通常表示はモジュール有効状態を使わない。所属限定APIも取得しない。
    // メンバーレンズ中は通常どおりモジュール有効状態に従う。
    if (roleName.value !== 'SYSTEM_ADMIN' || props.memberLensActive) {
      const modules = props.scopeType === 'organization'
        ? await getOrganizationModules(props.scopeId)
        : (await getTeamModules(props.scopeId)).data
      enabledSlugs.value = new Set(
        modules.filter(module => module.isEnabled).map(module => module.moduleSlug),
      )
    }
    loadState.value = 'loaded'
    // 時給設定の導線の出し分け用。サイドバーの表示を待たせず、取得できるまでは出さない（安全側）。
    void loadHourlyRateViewSwitch()
  }
  catch (error) {
    loadError.value = error
    loadState.value = 'error'
  }
}

onMounted(loadSidebar)

// アコーディオン開閉状態（localStorage）
const STORAGE_KEY = computed(
  () => `mannschaft:${props.scopeType}Sidebar:${props.scopeId}:openCategories`,
)
const openCategories = ref<string[]>(['home', 'member'])

onMounted(() => {
  if (import.meta.client) {
    const saved = localStorage.getItem(STORAGE_KEY.value)
    if (saved) {
      try { openCategories.value = JSON.parse(saved) } catch { /* ignore */ }
    }
  }
})

function toggleCategory(key: string) {
  const idx = openCategories.value.indexOf(key)
  if (idx >= 0) openCategories.value.splice(idx, 1)
  else openCategories.value.push(key)
  if (import.meta.client) {
    localStorage.setItem(STORAGE_KEY.value, JSON.stringify(openCategories.value))
  }
}

// アクティブ状態
const route = useRoute()

/**
 * 項目のリンク先を解決する。`absolutePath` を持つ項目（スコープ配下に存在しない
 * 横断ルート・例: /admin/receipts）はスコープ基点を前置しない。
 */
function itemLinkTo(item: SidebarItem): string {
  return item.absolutePath ?? `${basePath.value}/${item.path}`
}

/** リンクとして描画する項目か（false ならタブ遷移ボタンとして描画する）。 */
function isLinkItem(item: SidebarItem): boolean {
  return item.absolutePath !== undefined || item.path !== ''
}

function isItemActive(item: SidebarItem): boolean {
  if (!isLinkItem(item)) return false
  return route.path.startsWith(itemLinkTo(item))
}
</script>

<template>
  <div v-if="loadState === 'loading'" role="status" :aria-label="$t('button.loading')">
    <PageLoading class="!min-h-0 !pb-0 py-8" />
  </div>
  <DashboardErrorState
    v-else-if="loadState === 'error'"
    :error="loadError"
    class="[&_button]:min-h-11 [&_button]:min-w-11"
    @retry="loadSidebar"
  />
  <nav v-else-if="isMember" class="flex flex-col gap-0.5 py-2 px-1">
    <PageLoading v-if="featureVisibility.loading.value" class="!min-h-0 py-4" />
    <DashboardErrorState v-if="featureVisibility.error.value" :error="featureVisibility.error.value" @retry="featureVisibility.refresh(true)" />
    <DashboardErrorState v-if="loyaltyAccess.error.value && scopeType === 'team'" :error="loyaltyAccess.error.value" @retry="loyaltyAccess.refresh" />
    <template v-for="category in categories" :key="category.key">
      <div v-if="isCategoryVisible(category)">
        <!-- カテゴリヘッダー（クリックで展開/折り畳み） -->
        <button
          class="flex min-h-11 w-full items-center gap-2 rounded-lg px-3 py-2 text-xs font-semibold uppercase tracking-wide text-surface-500 dark:text-surface-400 hover:bg-surface-100 dark:hover:bg-surface-700 transition-colors"
          @click="toggleCategory(category.key)"
        >
          <i :class="category.icon" class="text-sm" />
          <span class="flex-1 text-left">{{ $t(category.labelKey) }}</span>
          <i :class="openCategories.includes(category.key) ? 'pi pi-chevron-down' : 'pi pi-chevron-right'" class="text-xs" />
        </button>

        <!-- カテゴリ内アイテム -->
        <div v-show="openCategories.includes(category.key)" class="ml-2 flex flex-col gap-0.5">
          <template v-for="item in category.items" :key="item.labelKey">
            <NuxtLink
              v-if="isItemVisible(item) && isLinkItem(item)"
              :to="itemLinkTo(item)"
              class="flex min-h-11 items-center gap-2 rounded-lg px-3 py-1.5 text-sm transition-colors hover:bg-surface-100 dark:hover:bg-surface-700"
              :class="isItemActive(item) ? 'bg-primary/10 text-primary font-medium' : 'text-surface-600 dark:text-surface-300'"
            >
              <i :class="item.icon" class="text-sm w-4" />
              {{ $t(item.labelKey) }}
            </NuxtLink>
            <!-- タブ遷移アイテム（path === ''） -->
            <button
              v-else-if="isItemVisible(item) && !isLinkItem(item)"
              class="flex min-h-11 w-full items-center gap-2 rounded-lg px-3 py-1.5 text-sm text-surface-600 dark:text-surface-300 transition-colors hover:bg-surface-100 dark:hover:bg-surface-700 text-left"
              @click="emit('tabNavigate', item)"
            >
              <i :class="item.icon" class="text-sm w-4" />
              {{ $t(item.labelKey) }}
            </button>
          </template>
        </div>
      </div>
    </template>
  </nav>
</template>
