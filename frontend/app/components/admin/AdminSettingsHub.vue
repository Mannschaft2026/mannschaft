<script setup lang="ts">
import { getLoadErrorHttpStatus } from '~/utils/loadError'
import { getScopeAdminMenuItems, resolveScopeAdminMenuLink, type ScopeAdminMenuItem } from '~/composables/useScopeAdminMenuItems'
import { isSidebarItemVisible } from '~/composables/useSidebarItemVisibility'
import type { SidebarItem } from '~/types/sidebar'
import type { AdminMenuCardItem } from '~/components/admin/AdminMenuCardGroups.vue'
import { ScopeNumericIdUnresolvedError } from '~/composables/useMyScopeNumericId'

const props = defineProps<{
  scopeType: 'team' | 'organization'
  slug: string
}>()

const { t } = useI18n()
const slug = computed(() => props.slug)
const { roleName, isScopeAdmin: isAdmin, can, loadPermissions } = useRoleAccess(props.scopeType, slug)
const { getAdminActionRequired } = useScopeTabApi()
const flags = useFeatureFlagStore()
const { isRouteAvailable } = useRouteAvailability()
const loading = ref(true)
const loadError = shallowRef<unknown>(null)
const confirmedScopeManager = ref(false)
const scopeManagerAccess = computed(
  () => isAdmin.value || roleName.value === 'DEPUTY_ADMIN' || confirmedScopeManager.value,
)
// 運営（SYSTEM_ADMIN）にはテナントの設定を出さない（戦役 Z-A PR3）。兼任のスコープ管理者だけが対象。
const hubAccess = computed(() => scopeManagerAccess.value)

// 無断欠席・ペナルティ管理（/scopes/{TYPE}/{数値ID}/...）は共通定義（useScopeAdminMenuItems）の対象外の導線。
// 機能別キー（募集。GATE_ROUTE_MAP に登録済み）・閉鎖先の判定は共通部品（isRouteAvailable）に任せる。
const recruitmentScopeType = computed(() => (props.scopeType === 'team' ? 'TEAM' : 'ORGANIZATION'))

// /admin/* 画面は useScopeStore().current で動くため、current をハブのスコープへ揃える（AC-7）。
// 書き込みは権限取得が済んでスコープ管理者と確認できたときだけ。数値 ID が後から（別経路の所属一覧再取得でも）
// 確定・変化したら同期し、破棄後・別団体のルートへ移った後は書き込まない（useAlignedScopeNumericId）。
const {
  alignedNumericScopeId,
  loadError: scopeListError,
  ensureLoaded: ensureNumericScopeId,
} = useAlignedScopeNumericId(props.scopeType, slug, () => !loading.value && loadError.value === null && scopeManagerAccess.value)
const { getTeamModules } = useModuleApi()
const { getOrganizationModules } = useOrganizationModuleApi()
const enabledModuleSlugs = ref<ReadonlySet<string>>(new Set())
// モジュール・所属一覧の取得失敗は、権限取得の失敗（loadError）と違い、取得できた範囲の項目は出し続けて再試行を促す。
// 両者は箇所ごとに別々に表示し、どちらも状態コード（403・404 を含む）に関わらず再試行できる（AC-10 Codex7 P2-b）。
// - モジュール: このハブ自身の取得結果（古い応答は loadSequence で捨てる）。
// - 所属一覧: ストアの最新の取得成否（どの経路の取得でも更新される。Codex7 P2-a）。所属一覧に slug はあるのに
//   数値 ID が不正（取り直しても直らない）なら、/admin/* を黙って消さず理由を示す（AC-10 Codex再検分P2）。
const modulesError = shallowRef<unknown>(null)
const modulesErrorText = computed(() => ({
  title: t('adminConsole.settingsHub.modulesLoadError.title'),
  message: t('adminConsole.settingsHub.modulesLoadError.message'),
}))
const scopeListErrorText = computed(() => scopeListError.value instanceof ScopeNumericIdUnresolvedError
  ? {
      title: t('adminConsole.settingsHub.scopeIdUnresolved.title'),
      message: t('adminConsole.settingsHub.scopeIdUnresolved.message'),
    }
  : {
      title: t('adminConsole.sidebarAdminMenu.loadError.title'),
      message: t('adminConsole.sidebarAdminMenu.loadError.message'),
    })

/** 所属一覧だけを取り直す（モジュールの取得状態に関わらず、常に再取得できる）。成否は scopeListError に反映される。 */
async function retryScopeList(): Promise<void> {
  await ensureNumericScopeId()
}

// 戻り先は管理コンソール（ハブの親）の固定リンク。history.back だと、ブックマーク・新規タブで直接開いたときに
// アプリ外や無関係なページへ出てしまう。
const consolePath = computed(
  () => `${props.scopeType === 'organization' ? '/organizations' : '/teams'}/${props.slug}/admin`,
)

const menuScope = computed(() => ({
  scopeType: props.scopeType,
  slug: props.slug,
  // current がハブのスコープ（種別＋数値 ID）と一致していると確認できた間だけ数値 ID を渡す。
  // 未確認の間は null になり、共通定義が requiresNumericScopeId の項目（/admin/*）を返さない。
  numericScopeId: alignedNumericScopeId.value,
}))

// 項目の定義はサイドバーと共通（useScopeAdminMenuItems）、可視判定もサイドバーと同じ関数（isSidebarItemVisible）を通す
// （CMP-260902-1016）。運営（SYSTEM_ADMIN）の素通しは持たない（operatorBypass は常に false。
// docs/security/03_role_authority_model.md §3.6）。要求ロールは「スコープの ADMIN / DEPUTY_ADMIN」で判定する。
const menuItems = computed<AdminMenuCardItem[]>(() => {
  if (!scopeManagerAccess.value) return []
  const scope = menuScope.value
  const visibilityContext = {
    scopeType: props.scopeType,
    roleName: roleName.value,
    isScopeAdmin: isAdmin.value,
    isAdmin: isAdmin.value,
    isAdminOrDeputy: scopeManagerAccess.value,
    canManageScope: scopeManagerAccess.value,
    can,
    enabledModuleSlugs: enabledModuleSlugs.value,
    memberLensActive: false,
    operatorBypass: false,
    deputyHourlyRateViewEnabled: false,
    loyaltyAllowed: false,
    isFeatureVisible: () => true,
    // 閉鎖先・機能別キーが OFF の画面は案内しない（先行リリース A4-2。判定は共通部品に一本化）。
    isRouteAvailable: (to: string) => isRouteAvailable(to),
    linkTo: (item: SidebarItem) => resolveScopeAdminMenuLink(item as ScopeAdminMenuItem, scope),
  }
  return getScopeAdminMenuItems(scope, isRouteAvailable)
    .filter(item => isSidebarItemVisible(item, visibilityContext))
    .map(item => ({
      key: item.key,
      labelKey: item.labelKey,
      icon: item.icon,
      group: item.group,
      to: resolveScopeAdminMenuLink(item, scope),
      // チームの TODO ラベルは副管理者にも出すが、編集は ADMIN だけなので閲覧のみと明示する。
      readOnly: item.key === 'todo-status-labels' && props.scopeType === 'team' && !isAdmin.value,
    }))
})

// 無断欠席・ペナルティ管理は BE の checkAdminOrAbove（ADMIN/DEPUTY_ADMIN）に合わせ、システム管理者の例外では出さない。
// /scopes/{TYPE}/{id} の id には必ず数値 ID（確認済みの alignedNumericScopeId）を渡す
// （slug を渡すと ScopeSlugIdConverter が TEAM として解決し別スコープを誤照会しうる）。
const recruitmentItems = computed<AdminMenuCardItem[]>(() => {
  const numericId = alignedNumericScopeId.value
  if (!scopeManagerAccess.value || numericId === null) return []
  // 公開フラグ未取得の間は募集の導線を出さない
  if (!flags.publicLoaded) return []
  // 注意: パスはテンプレートの先頭を `${...}` にしない（ページ棚卸し page_inventory.py が API の接尾辞リテラルと誤認し、範囲内外が混在して「要判断」になる）。
  const scopeType = recruitmentScopeType.value
  const entries: Array<{ key: AdminMenuCardItem['key'], labelKey: string, icon: string, to: string }> = [
    { key: 'no-shows', labelKey: 'recruitment.noShow.adminPageTitle', icon: 'pi pi-user-minus', to: `/scopes/${scopeType}/${numericId}/no-shows` },
    { key: 'penalty-settings', labelKey: 'recruitment.penalty.pageTitle', icon: 'pi pi-ban', to: `/scopes/${scopeType}/${numericId}/penalty-settings` },
  ]
  // 募集の機能別キー・閉鎖先が OFF の画面は案内しない（判定は共通部品に一本化）。
  return entries
    .filter(entry => isRouteAvailable(entry.to))
    .map(entry => ({ ...entry, group: 'members' as const }))
})

const allMenuItems = computed<AdminMenuCardItem[]>(() => [...menuItems.value, ...recruitmentItems.value])

type ModulesResult = { ok: true, slugs: ReadonlySet<string> } | { ok: false, error: unknown }

async function fetchEnabledModules(requestedSlug: string): Promise<ModulesResult> {
  try {
    const modules = props.scopeType === 'organization'
      ? await getOrganizationModules(requestedSlug)
      : (await getTeamModules(requestedSlug)).data
    return { ok: true, slugs: new Set(modules.filter(module => module.isEnabled).map(module => module.moduleSlug)) }
  }
  catch (error) {
    return { ok: false, error }
  }
}

let loadSequence = 0
async function loadPage() {
  const sequence = ++loadSequence
  const requestedSlug = props.slug
  const isCurrent = () => sequence === loadSequence && requestedSlug === props.slug
  loading.value = true
  loadError.value = null
  confirmedScopeManager.value = false
  enabledModuleSlugs.value = new Set()
  modulesError.value = null
  try {
    const result = await loadPermissions()
    if (!isCurrent()) return
    if (!result.ok) throw result.error
    if (roleName.value === 'SYSTEM_ADMIN' && !isAdmin.value) {
      // 表示用ロールから兼任DEPUTYを推測せず、既存API入口の正準スコープ認可で確認する。
      try {
        await getAdminActionRequired(
          props.scopeType === 'team' ? 'TEAM' : 'ORGANIZATION',
          requestedSlug,
          0,
        )
        if (!isCurrent()) return
        confirmedScopeManager.value = true
      } catch (error) {
        if (!isCurrent()) return
        if (getLoadErrorHttpStatus(error) !== 403) throw error
      }
    }
    if (scopeManagerAccess.value && !flags.publicLoaded) {
      await flags.loadPublicFlags()
      // 待機中に別スコープへ移った・破棄されたら、旧 slug のモジュール取得・現 slug の所属確認を始めない（AC-10 Codex6 P3）。
      if (!isCurrent()) return
    }
    if (scopeManagerAccess.value) {
      // モジュール有効状態と数値スコープ ID は各 1 回だけ取得する（項目数に比例させない）。
      // 所属一覧の成否はストア経由で scopeListError に反映されるため、ここでは結果を読まない。
      const [modulesResult] = await Promise.all([
        fetchEnabledModules(requestedSlug),
        ensureNumericScopeId(),
      ])
      if (!isCurrent()) return
      if (modulesResult.ok) enabledModuleSlugs.value = modulesResult.slugs
      else modulesError.value = modulesResult.error
    }
  } catch (error) {
    if (isCurrent()) loadError.value = error
  } finally {
    if (isCurrent()) loading.value = false
  }
}

onMounted(loadPage)
watch(slug, loadPage)
// 破棄後に届いた応答を無効化する（遅延応答が破棄済みハブの状態・現在スコープへ書き込まない）。
onBeforeUnmount(() => {
  loadSequence++
})
</script>

<template>
  <div class="space-y-6 p-4 md:p-6">
    <PageHeader :title="t('adminConsole.cards.settings.title')" :back-to="consolePath" />
    <PageLoading v-if="loading" />
    <DashboardErrorState v-else-if="loadError" :error="loadError" @retry="loadPage" />
    <DashboardEmptyState
      v-else-if="!hubAccess"
      icon="pi pi-lock"
      :message="t('adminConsole.middleware.accessDeniedBody')"
    />
    <template v-else>
      <div v-if="modulesError" data-testid="admin-settings-hub-modules-error">
        <DashboardErrorState :error="modulesError" v-bind="modulesErrorText" :show-retry="true" @retry="loadPage" />
      </div>
      <div v-if="scopeListError !== null" data-testid="admin-settings-hub-scope-list-error">
        <DashboardErrorState :error="scopeListError" v-bind="scopeListErrorText" :show-retry="true" @retry="retryScopeList" />
      </div>
      <AdminMenuCardGroups :items="allMenuItems" />
    </template>
  </div>
</template>
