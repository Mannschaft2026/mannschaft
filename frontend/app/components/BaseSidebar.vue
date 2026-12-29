<script setup lang="ts">
import type { SidebarCategory, SidebarItem } from '~/types/sidebar'
import { canOpenScopeSidebar, isSidebarItemVisible } from '~/composables/useSidebarItemVisibility'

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

// ロールアクセス
const { roleName, isAdmin, isScopeAdmin, canManageScope, canManageConfirmable, can, isAdminOrDeputy, loadPermissions } = useRoleAccess(props.scopeType, toRef(props, 'scopeId'))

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

const loyaltyAccess = useLoyaltyStaffAccess(computed(() => props.scopeType === 'team' ? roleName.value : null), isScopeAdmin, can)

// メニューを出すロールか（枠と共通の判定。GUEST・未加入・未知の値は出さない）。
const canOpen = computed(() => canOpenScopeSidebar(roleName.value))
// サポーターには許可した項目（supporterAccess）だけを、分類の見出しなしで直接並べる（CMP-261226-0029）。
const isSupporter = computed(() => roleName.value === 'SUPPORTER')

// モジュール有効スラッグセット
const enabledSlugs = ref<Set<string>>(new Set())
const loadState = ref<'loading' | 'error' | 'loaded'>('loading')
const loadError = shallowRef<unknown>()

// モジュールAPI
const { getOrganizationModules } = useOrganizationModuleApi()
const { getTeamModules } = useModuleApi()

const { isRouteAvailable } = useRouteAvailability()
const extendedScopeOpen = useExtendedScopeOpen()
/** 項目名の i18n キー。閉鎖用の名前を持つ項目は、閉鎖中・未取得・取得失敗ではそちらを引く（陣 A4-7 T12）。 */
function itemLabelKey(item: SidebarItem): string {
  return item.closedLabelKey && !extendedScopeOpen.value ? item.closedLabelKey : item.labelKey
}

// 項目表示判定。判定本体は管理メニュー（設定ハブ）と共有する純関数 isSidebarItemVisible（CMP-260902-1016）。
// 運営の素通しは持たない（運営専用アカウントはテナントに所属しない。戦役 Z-A PR5、03_role_authority_model.md §3.6）。
function isItemVisible(item: SidebarItem): boolean {
  return isSidebarItemVisible(item, {
    scopeType: props.scopeType,
    roleName: roleName.value,
    isScopeAdmin: isScopeAdmin.value,
    isAdmin: isAdmin.value,
    isAdminOrDeputy: isAdminOrDeputy.value,
    canManageScope: canManageScope.value,
    canManageConfirmable: canManageConfirmable.value,
    can,
    enabledModuleSlugs: enabledSlugs.value,
    memberLensActive: !!props.memberLensActive,
    deputyHourlyRateViewEnabled: deputyHourlyRateViewEnabled.value,
    loyaltyAllowed: loyaltyAccess.allowed.value,
    isFeatureVisible: featureVisibility.isVisible,
    isRouteAvailable: to => isRouteAvailable(to),
    linkTo: item => itemLinkTo(item),
  })
}

// カテゴリ表示判定（全項目が非表示なら隠す）
function isCategoryVisible(category: SidebarCategory): boolean {
  return category.items.some(item => isItemVisible(item))
}

/** サポーターに出す項目（分類の開閉に関係なく並べる）。 */
const supporterItems = computed<SidebarItem[]>(() =>
  isSupporter.value ? props.categories.flatMap(category => category.items).filter(isItemVisible) : [],
)
/** 出せる項目が無いことが確定したか。表示設定の読み込み中・取得失敗でも項目は 0 件になるため、取得が済むまでは案内しない。 */
const showSupporterEmpty = computed(() =>
  isSupporter.value && featureVisibility.ready.value && supporterItems.value.length === 0,
)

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
    // メニューを出さない人（未所属・GUEST・運営アカウント）には、モジュールを取らない。
    // 在籍中のサポーターはモジュール一覧を取得できる。権限取得の失敗は上で従来どおりエラー面へ送る。
    if (!canOpen.value) {
      loadState.value = 'loaded'
      return
    }
    const modules = props.scopeType === 'organization'
      ? await getOrganizationModules(props.scopeId)
      : (await getTeamModules(props.scopeId)).data
    enabledSlugs.value = new Set(
      modules.filter(module => module.isEnabled).map(module => module.moduleSlug),
    )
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

function isItemActive(item: SidebarItem): boolean {
  // 管理メニューの /admin/* 項目は対象スコープをクエリで運ぶ（CMP-260902-1016 AC-7）。照合はパス部分で行う。
  const target = itemLinkTo(item).split('?')[0] ?? ''
  // スコープのトップ（ダッシュボード）は配下の全ページの接頭辞になるので、完全一致で照合する。
  // 末尾スラッシュ付き（`/teams/{slug}/`）も同じトップのルートに一致するので、落としてから比べる。
  return target === basePath.value ? route.path.replace(/\/+$/, '') === target : route.path.startsWith(target)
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
  <nav v-else-if="canOpen" class="flex flex-col gap-0.5 py-2 px-1">
    <PageLoading v-if="featureVisibility.loading.value" class="!min-h-0 py-4" />
    <DashboardErrorState v-if="featureVisibility.error.value" :error="featureVisibility.error.value" @retry="featureVisibility.refresh(true)" />
    <!-- 呼び出し元（Team/OrganizationSidebar）固有の取得失敗（例: /admin/* 項目用の所属一覧）を箇所ごとに出す枠。管理メニュー用なのでサポーターには出さない -->
    <slot v-if="!isSupporter" name="notices" />
    <template v-if="isSupporter">
      <NuxtLink
        v-for="item in supporterItems"
        :key="item.labelKey"
        :to="itemLinkTo(item)"
        class="flex min-h-11 items-center gap-2 rounded-lg px-3 py-1.5 text-sm transition-colors hover:bg-surface-100 dark:hover:bg-surface-700"
        :class="isItemActive(item) ? 'bg-primary/10 text-primary font-medium' : 'text-surface-600 dark:text-surface-300'"
      >
        <i :class="item.icon" class="text-sm w-4" />
        {{ $t(itemLabelKey(item)) }}
      </NuxtLink>
      <p v-if="showSupporterEmpty" class="px-3 py-4 text-sm text-surface-500 dark:text-surface-400" data-testid="scope-sidebar-empty">
        {{ $t('common.noAvailableMenu') }}
      </p>
    </template>
    <template v-for="category in categories" v-else :key="category.key">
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
              v-if="isItemVisible(item)"
              :to="itemLinkTo(item)"
              class="flex min-h-11 items-center gap-2 rounded-lg px-3 py-1.5 text-sm transition-colors hover:bg-surface-100 dark:hover:bg-surface-700"
              :class="isItemActive(item) ? 'bg-primary/10 text-primary font-medium' : 'text-surface-600 dark:text-surface-300'"
            >
              <i :class="item.icon" class="text-sm w-4" />
              {{ $t(itemLabelKey(item)) }}
            </NuxtLink>
          </template>
        </div>
      </div>
    </template>
  </nav>
</template>
