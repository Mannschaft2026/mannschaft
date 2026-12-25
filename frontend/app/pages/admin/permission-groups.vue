<script setup lang="ts">
import { usePermissionCatalogApi, type PermissionCatalogItem } from '~/composables/usePermissionCatalogApi'
import { permissionLabel } from '~/utils/permissionLabel'
import { getLoadErrorHttpStatus } from '~/utils/loadError'

/**
 * 管理画面「権限グループ管理」（/admin/permission-groups）。対象はスコープ切替で選んだチーム／組織。
 *
 * 一覧は ADMIN・DEPUTY_ADMIN が閲覧できる（BE の GET は checkAdminOrAbove）。作成・編集・複製・割当・削除は、
 * 権限名を問わずスコープの ADMIN 本人（SYSTEM_ADMIN 不可）だけ（CMP-261211-1354。BE は checkScopeAdminOnly）。
 * 判定は BE の /me/permissions の canGrantAdminOnlyPermissions を使う。未所属・403/404（権限なし）は閲覧専用。
 * 確認の取得が通信断・5xx 等で失敗したときは権限なしに倒さず、取得失敗として理由と再試行を出し、確認できるまで操作は出さない。
 * 一覧の取得に失敗したときは空表示や切替前の一覧を出さず、表の代わりに取得失敗と再試行を出す。
 * 入口ガードが所属一覧を取得できなかったとき（通信断・5xx。スコープ切替後を含む）も本文を空白にせず、取得失敗と
 * 再試行（ガードの判定のやり直し）を出す。取れれば一覧を読み込む（ブラウザの再読み込みなしで回復する。CMP-261225-0902）。
 * スコープを切り替えたら、編集・割当ダイアログ・入力・対象・一覧を捨て、切替前に始めたカタログ取得の応答も捨てる
 * （切替前のグループへ保存したり、古い入力のまま切替先へ作成したりしない）。保存・割当・複製・削除の応答が切替後に
 * 届いても、切替先のダイアログ・一覧・通知には触れない。
 * 選べる権限は権限カタログ API（GET /api/v1/permissions）由来で、保存は BE の PermissionGroupRequest
 * （name・targetRole・permissionIds）で送る。
 */
definePageMeta({ middleware: 'auth' })

const api = useApi()
const scopeStore = useScopeStore()
const { success, error: showError } = useNotification()
const { formatDate } = useDatetime()
const { t } = useI18n()
const { findMyAffiliation } = useMyAffiliationLookup()
const { listPermissionCatalog } = usePermissionCatalogApi()

interface PermissionGroup {
  id: number
  name: string
  targetRole: string
  permissions: string[]
  createdAt: string
}

/** BE の PermissionGroupResponse。 */
interface PermissionGroupWire {
  id: number
  name: string
  targetRole?: string
  permissions?: string[]
  createdAt: string
}

// admin API は scopeType・scopeId が必須（欠落は 400）。チーム／組織スコープのときだけ呼ぶ（CMP-261123-2129）。
const apiScopeType = computed<'TEAM' | 'ORGANIZATION' | null>(() => {
  if (scopeStore.current.type === 'team') return 'TEAM'
  if (scopeStore.current.type === 'organization') return 'ORGANIZATION'
  return null
})
const apiScopeId = computed(() => {
  const value = Number(scopeStore.current.id)
  return Number.isSafeInteger(value) && value > 0 ? value : null
})
const hasValidScope = computed(() => apiScopeType.value !== null && apiScopeId.value !== null)
/** どのチーム／組織のグループを表示しているか（直前に開いたスコープで変わるため見出しに出す）。 */
const scopeLabel = computed(() => {
  if (!hasValidScope.value) return ''
  const key = apiScopeType.value === 'TEAM' ? 'adminConsole.permissionGroups.scopeTeam' : 'adminConsole.permissionGroups.scopeOrganization'
  return t(key, { name: scopeStore.current.name })
})
const scopeQuery = computed(() => ({ scopeType: apiScopeType.value, scopeId: apiScopeId.value }))

// 入口ガード: 対象スコープの ADMIN / DEPUTY_ADMIN（BE の checkAdminOrAbove と同じ。CMP-261121-2127）。
// 所属一覧の取得失敗はページ内に失敗と再試行を出すので、ガードのトーストは重ねない（CMP-261225-0902）。
const { ready, loadError: guardLoadError, retry: retryGuard } = useAdminScopeGuard('DEPUTY_ADMIN', undefined, { silentLoadError: true })
const retryingGuard = ref(false)

/**
 * 入口ガードの判定をやり直す（所属一覧の取得失敗の表示の再試行ボタン）。通れば whenAdminGuardReady で一覧を読み込む。
 * 応答待ちにスコープを切り替えたら、再試行中の表示は resetScopedState で解き、切替前の再試行の完了では触れない
 * （切替先の一覧を失敗の表示で隠したり、切替先の再試行ボタンを読み込み中のまま止めたりしない）。
 * ガード側は古い判定の結果を通し番号で捨てるため、切替前の再試行が切替先の ready・loadError を書き換えることはない。
 */
async function retryGuardCheck() {
  const gen = scopeGen
  retryingGuard.value = true
  try {
    await retryGuard()
  }
  finally {
    if (gen === scopeGen) retryingGuard.value = false
  }
}

const groups = ref<PermissionGroup[]>([])
const loading = ref(false)
/** 一覧の取得に失敗したか（表の代わりに取得失敗と再試行を出す）。 */
const listFailed = ref(false)
/**
 * 操作可否の確認状態。editable: スコープの ADMIN 本人／readonly: 未所属・権限なし／failed: 確認の取得に失敗／
 * checking: 確認中。操作は editable のときだけ出す。
 */
type EditableState = 'checking' | 'editable' | 'readonly' | 'failed'
const editableState = ref<EditableState>('checking')
/** 作成・編集・複製・割当・削除を出してよいか（スコープの ADMIN 本人と確認できたときだけ true）。 */
const editable = computed(() => editableState.value === 'editable')
const retryingEditable = ref(false)

const showForm = ref(false)
const editingGroup = ref<PermissionGroup | null>(null)
const formName = ref('')
const formTargetRole = ref<'DEPUTY_ADMIN' | 'MEMBER'>('MEMBER')
const selected = ref<Set<number>>(new Set())
const catalog = ref<PermissionCatalogItem[]>([])
const catalogLoading = ref(false)
const catalogFailed = ref(false)
const showAssignDialog = ref(false)
const assignTarget = ref<PermissionGroup | null>(null)
const assignUserId = ref<number | null>(null)
const saving = ref(false)

const roleOptions = computed(() => [
  { value: 'DEPUTY_ADMIN', label: t('teamAffiliations.group_form.target_role_deputy') },
  { value: 'MEMBER', label: t('teamAffiliations.group_form.target_role_member') },
])

let loadSeq = 0
/** カタログ取得の世代。スコープ切替・取り直しで進め、古い取得の応答を捨てる。 */
let catalogSeq = 0
/**
 * スコープの世代。切替で進める。保存・割当・複製・削除は開始時の世代を持ち、切替後に届いた応答では
 * 切替先のダイアログ・一覧・通知に触れない（切替前の操作の結果で切替先の状態を変えない）。
 */
let scopeGen = 0

/**
 * 操作者が権限グループを操作できるかを BE に問い合わせる。未所属・403/404 は閲覧専用（readonly）。
 * 所属一覧・/me/permissions の取得が通信断・5xx 等で失敗したときは権限なしと区別して failed にする（握りつぶさない）。
 */
async function resolveEditable(): Promise<Exclude<EditableState, 'checking'>> {
  const type = apiScopeType.value === 'TEAM' ? 'team' : 'organization'
  try {
    const affiliation = await findMyAffiliation(type, String(apiScopeId.value))
    if (!affiliation) return 'readonly'
    const base = type === 'team' ? 'teams' : 'organizations'
    const res = await api<{ data: { canGrantAdminOnlyPermissions?: boolean } }>(
      `/api/v1/${base}/${affiliation.slug}/me/permissions`,
    )
    return res.data.canGrantAdminOnlyPermissions === true ? 'editable' : 'readonly'
  }
  catch (e: unknown) {
    const status = getLoadErrorHttpStatus(e)
    if (status === 403 || status === 404) return 'readonly'
    return 'failed'
  }
}

/** 操作可否の確認だけを取り直す（取得失敗の表示の再試行ボタン）。 */
async function retryEditable() {
  if (!hasValidScope.value) return
  const seq = loadSeq
  // 再試行中も取得失敗の表示（と再試行ボタンの読み込み中表示）を残し、確認できるまで操作は出さない。
  retryingEditable.value = true
  try {
    const state = await resolveEditable()
    if (seq === loadSeq) editableState.value = state
  }
  finally {
    retryingEditable.value = false
  }
}

async function load() {
  // 入口ガードの判定が通るまで admin API を呼ばない。
  if (!ready.value || !hasValidScope.value) return
  const seq = ++loadSeq
  loading.value = true
  listFailed.value = false
  editableState.value = 'checking'
  try {
    const [res, state] = await Promise.all([
      api<{ data: PermissionGroupWire[] }>('/api/v1/admin/permission-groups', { query: scopeQuery.value }),
      resolveEditable(),
    ])
    if (seq !== loadSeq) return
    groups.value = res.data.map(g => ({
      id: g.id,
      name: g.name,
      targetRole: g.targetRole ?? 'MEMBER',
      permissions: g.permissions ?? [],
      createdAt: g.createdAt,
    }))
    editableState.value = state
  }
  catch {
    // 取得失敗は空の一覧と区別する（前のスコープの一覧も残さない）。表の代わりに理由と再試行を出す。
    if (seq === loadSeq) {
      groups.value = []
      listFailed.value = true
    }
  }
  finally {
    if (seq === loadSeq) loading.value = false
  }
}

async function loadCatalog() {
  if (apiScopeType.value === null || apiScopeId.value === null) return
  const seq = ++catalogSeq
  catalogLoading.value = true
  catalogFailed.value = false
  try {
    const items = await listPermissionCatalog(apiScopeType.value, apiScopeId.value)
    if (seq !== catalogSeq) return
    catalog.value = items
    const names = new Set(editingGroup.value?.permissions ?? [])
    selected.value = new Set(catalog.value.filter(i => names.has(i.name)).map(i => i.id))
  }
  catch {
    if (seq !== catalogSeq) return
    catalog.value = []
    catalogFailed.value = true
  }
  finally {
    if (seq === catalogSeq) catalogLoading.value = false
  }
}

/** スコープ切替時に、切替前のスコープに結びついた編集・割当の状態と一覧を捨てる。 */
function resetScopedState() {
  scopeGen++
  catalogSeq++
  // 切替前に始めた一覧・操作可否の取得の応答も捨てる（切替先のガードが通るまで load は走らないため、ここで世代を進める）。
  loadSeq++
  loading.value = false
  editableState.value = 'checking'
  retryingGuard.value = false
  saving.value = false
  showForm.value = false
  editingGroup.value = null
  formName.value = ''
  formTargetRole.value = 'MEMBER'
  selected.value = new Set()
  catalog.value = []
  catalogLoading.value = false
  catalogFailed.value = false
  showAssignDialog.value = false
  assignTarget.value = null
  assignUserId.value = null
  groups.value = []
  listFailed.value = false
}

function openForm(group: PermissionGroup | null) {
  if (!editable.value) return
  editingGroup.value = group
  formName.value = group?.name ?? ''
  formTargetRole.value = group?.targetRole === 'DEPUTY_ADMIN' ? 'DEPUTY_ADMIN' : 'MEMBER'
  selected.value = new Set()
  showForm.value = true
  void loadCatalog()
}

function openAssign(group: PermissionGroup) {
  if (!editable.value) return
  assignTarget.value = group
  assignUserId.value = null
  showAssignDialog.value = true
}

/** 選択中の対象ロールに付与できる権限か（課金権限は DEPUTY_ADMIN 向けのみ等。BE が 400 にする組合せ）。 */
const roleAllows = (item: PermissionCatalogItem) =>
  item.assignableTargetRoles === undefined || item.assignableTargetRoles.includes(formTargetRole.value)

function toggle(id: number, checked: boolean) {
  const next = new Set(selected.value)
  if (checked) next.add(id)
  else next.delete(id)
  selected.value = next
}

/** 選択中でカタログにある権限（BE の permissionIds は @NotEmpty のため 1 件以上必要）。 */
const selectedCatalogItems = computed(() => catalog.value.filter(i => selected.value.has(i.id)))

const canSave = computed(() => formName.value.trim().length > 0 && formName.value.length <= 100
  && !catalogFailed.value && !catalogLoading.value
  && selected.value.size > 0
  && selectedCatalogItems.value.length > 0
  && selectedCatalogItems.value.every(roleAllows))

async function save() {
  if (!editable.value || !canSave.value) return
  saving.value = true
  const gen = scopeGen
  const body = { name: formName.value.trim(), targetRole: formTargetRole.value, permissionIds: [...selected.value] }
  try {
    if (editingGroup.value) {
      await api(`/api/v1/admin/permission-groups/${editingGroup.value.id}`, { method: 'PUT', body })
    }
    else {
      await api('/api/v1/admin/permission-groups', { method: 'POST', query: scopeQuery.value, body })
    }
    if (gen !== scopeGen) return
    success(t('adminConsole.permissionGroups.saved'))
    showForm.value = false
    await load()
  }
  catch {
    if (gen === scopeGen) showError(t('adminConsole.permissionGroups.saveError'))
  }
  finally {
    if (gen === scopeGen) saving.value = false
  }
}

async function duplicateGroup(group: PermissionGroup) {
  if (!editable.value) return
  const gen = scopeGen
  try {
    await api(`/api/v1/admin/permission-groups/${group.id}/duplicate`, { method: 'POST' })
    if (gen !== scopeGen) return
    success(t('adminConsole.permissionGroups.duplicated'))
    await load()
  }
  catch {
    if (gen === scopeGen) showError(t('adminConsole.permissionGroups.duplicateError'))
  }
}

async function deleteGroup(group: PermissionGroup) {
  if (!editable.value) return
  if (!confirm(t('adminConsole.permissionGroups.deleteConfirm', { name: group.name }))) return
  const gen = scopeGen
  try {
    await api(`/api/v1/admin/permission-groups/${group.id}`, { method: 'DELETE' })
    if (gen !== scopeGen) return
    success(t('adminConsole.permissionGroups.deleted'))
    await load()
  }
  catch {
    if (gen === scopeGen) showError(t('adminConsole.permissionGroups.deleteError'))
  }
}

async function assignToUser() {
  if (!editable.value || !assignTarget.value || !assignUserId.value) return
  saving.value = true
  const gen = scopeGen
  try {
    await api(
      `/api/v1/admin/permission-groups/${assignTarget.value.id}/assign/${assignUserId.value}`,
      { method: 'PATCH', query: scopeQuery.value },
    )
    if (gen !== scopeGen) return
    success(t('adminConsole.permissionGroups.assigned'))
    showAssignDialog.value = false
  }
  catch {
    if (gen === scopeGen) showError(t('adminConsole.permissionGroups.assignError'))
  }
  finally {
    if (gen === scopeGen) saving.value = false
  }
}

watch([apiScopeType, apiScopeId], () => {
  resetScopedState()
  void load()
})
whenAdminGuardReady(ready, load)
</script>

<template>
  <div v-if="ready || guardLoadError || retryingGuard" class="mx-auto max-w-6xl">
    <div class="mb-6 flex items-center justify-between">
      <PageHeader :title="t('adminConsole.permissionGroups.title')">
        <template v-if="scopeLabel" #subtitle>
          <span data-testid="permission-groups-scope-name">{{ scopeLabel }}</span>
        </template>
      </PageHeader>
      <Button
        v-if="editable"
        :label="t('adminConsole.permissionGroups.create')"
        icon="pi pi-plus"
        :disabled="!hasValidScope"
        data-testid="permission-group-create"
        @click="openForm(null)"
      />
    </div>

    <PersonalScopeUnsupportedNotice v-if="!hasValidScope" />

    <Message
      v-else-if="guardLoadError || retryingGuard"
      severity="error"
      class="mb-4"
      data-testid="permission-groups-guard-error"
    >
      <div class="flex flex-wrap items-center justify-between gap-2">
        <span>{{ t('adminConsole.permissionGroups.guardLoadError') }}</span>
        <Button
          :label="t('adminConsole.permissionGroups.editableRetry')"
          icon="pi pi-refresh"
          size="small"
          severity="secondary"
          class="shrink-0 whitespace-nowrap"
          :loading="retryingGuard"
          data-testid="permission-groups-guard-retry"
          @click="retryGuardCheck"
        />
      </div>
    </Message>

    <PageLoading v-else-if="loading" />

    <Message
      v-else-if="listFailed"
      severity="error"
      class="mb-4"
      data-testid="permission-groups-load-error"
    >
      <div class="flex flex-wrap items-center justify-between gap-2">
        <span>{{ t('adminConsole.permissionGroups.loadError') }}</span>
        <Button
          :label="t('adminConsole.permissionGroups.listRetry')"
          icon="pi pi-refresh"
          size="small"
          severity="secondary"
          class="shrink-0 whitespace-nowrap"
          data-testid="permission-groups-load-retry"
          @click="load"
        />
      </div>
    </Message>

    <template v-else>
      <Message
        v-if="editableState === 'failed'"
        severity="error"
        class="mb-4"
        data-testid="permission-groups-editable-error"
      >
        <div class="flex flex-wrap items-center justify-between gap-2">
          <span>{{ t('adminConsole.permissionGroups.editableLoadError') }}</span>
          <Button
            :label="t('adminConsole.permissionGroups.editableRetry')"
            icon="pi pi-refresh"
            size="small"
            severity="secondary"
            class="shrink-0 whitespace-nowrap"
            :loading="retryingEditable"
            data-testid="permission-groups-editable-retry"
            @click="retryEditable"
          />
        </div>
      </Message>
      <Message
        v-else-if="editableState === 'readonly'"
        severity="info"
        class="mb-4"
        data-testid="permission-groups-admin-only-notice"
      >
        {{ t('adminConsole.permissionGroups.adminOnlyNotice') }}
      </Message>
      <DataTable :value="groups" striped-rows data-key="id">
        <template #empty>
          <div class="py-8 text-center text-surface-500">{{ t('adminConsole.permissionGroups.empty') }}</div>
        </template>
        <Column field="name" :header="t('adminConsole.permissionGroups.colName')" />
        <Column :header="t('adminConsole.permissionGroups.colPermissions')" style="width: 140px">
          <template #body="{ data }">
            <Tag :value="t('adminConsole.permissionGroups.permissionCount', { count: data.permissions.length })" severity="info" />
          </template>
        </Column>
        <Column :header="t('adminConsole.permissionGroups.colCreatedAt')" style="width: 140px">
          <template #body="{ data }">
            <span class="text-sm">{{ formatDate(data.createdAt) }}</span>
          </template>
        </Column>
        <Column v-if="editable" :header="t('adminConsole.permissionGroups.colActions')" style="width: 260px">
          <template #body="{ data }">
            <div class="flex flex-wrap gap-1">
              <Button :label="t('adminConsole.permissionGroups.edit')" size="small" class="shrink-0 whitespace-nowrap" severity="info" text :data-testid="`permission-group-edit-${data.id}`" @click="openForm(data)" />
              <Button :label="t('adminConsole.permissionGroups.duplicate')" size="small" class="shrink-0 whitespace-nowrap" severity="secondary" text :data-testid="`permission-group-duplicate-${data.id}`" @click="duplicateGroup(data)" />
              <Button :label="t('adminConsole.permissionGroups.assign')" size="small" class="shrink-0 whitespace-nowrap" severity="success" text :data-testid="`permission-group-assign-${data.id}`" @click="openAssign(data)" />
              <Button :label="t('adminConsole.permissionGroups.delete')" size="small" class="shrink-0 whitespace-nowrap" severity="danger" text :data-testid="`permission-group-delete-${data.id}`" @click="deleteGroup(data)" />
            </div>
          </template>
        </Column>
      </DataTable>
    </template>

    <!-- 作成・編集ダイアログ（スコープの ADMIN 本人だけ） -->
    <Dialog
      v-if="editable"
      v-model:visible="showForm"
      :header="editingGroup ? t('teamAffiliations.group_form.edit_title') : t('teamAffiliations.group_form.create_title')"
      :style="{ width: '560px' }"
      modal
    >
      <form class="flex flex-col gap-4" @submit.prevent="save">
        <div>
          <label for="admin-pg-name" class="mb-1 block text-sm font-medium">{{ t('teamAffiliations.group_form.name') }}</label>
          <InputText id="admin-pg-name" v-model="formName" class="w-full" maxlength="100" data-testid="admin-pg-name" />
        </div>
        <div>
          <label class="mb-1 block text-sm font-medium">{{ t('teamAffiliations.group_form.target_role') }}</label>
          <Select v-model="formTargetRole" :options="roleOptions" option-label="label" option-value="value" class="w-full" />
          <p class="mt-1 text-xs text-surface-500">{{ t('teamAffiliations.group_form.target_role_hint') }}</p>
        </div>
        <div>
          <span class="mb-2 block text-sm font-medium">{{ t('teamAffiliations.group_form.permissions') }}</span>
          <div v-if="catalogLoading" class="flex justify-center py-4">
            <ProgressSpinner style="width: 2rem; height: 2rem" />
          </div>
          <Message v-else-if="catalogFailed" severity="error">{{ t('teamAffiliations.group_form.load_error') }}</Message>
          <div v-else class="grid grid-cols-1 gap-2 rounded-lg border border-surface-300 p-3 sm:grid-cols-2">
            <label
              v-for="item in catalog"
              :key="item.id"
              class="flex items-center gap-2 text-sm"
              :data-testid="`permission-option-${item.id}`"
            >
              <Checkbox
                :model-value="selected.has(item.id)"
                :binary="true"
                :disabled="!selected.has(item.id) && !roleAllows(item)"
                @update:model-value="(v: boolean) => toggle(item.id, v)"
              />
              <span>{{ permissionLabel(t, item.name) }}</span>
              <span v-if="!roleAllows(item)" class="text-xs text-amber-600">{{ t('teamAffiliations.group_form.role_reason') }}</span>
            </label>
          </div>
        </div>
        <div class="flex justify-end gap-2">
          <Button :label="t('adminConsole.permissionGroups.cancel')" severity="secondary" text @click="showForm = false" />
          <Button :label="t('teamAffiliations.group_form.save')" type="submit" :loading="saving" :disabled="!canSave" />
        </div>
      </form>
    </Dialog>

    <!-- ユーザー割り当てダイアログ（スコープの ADMIN 本人だけ） -->
    <Dialog
      v-if="editable"
      v-model:visible="showAssignDialog"
      :header="t('adminConsole.permissionGroups.assignTitle', { name: assignTarget?.name ?? '' })"
      :style="{ width: '400px' }"
      modal
    >
      <div class="flex flex-col gap-4">
        <div>
          <label for="admin-pg-assign-user" class="mb-1 block text-sm font-medium">{{ t('adminConsole.permissionGroups.userId') }}</label>
          <InputNumber v-model="assignUserId" input-id="admin-pg-assign-user" class="w-full" />
        </div>
        <div class="flex justify-end gap-2">
          <Button :label="t('adminConsole.permissionGroups.cancel')" severity="secondary" text @click="showAssignDialog = false" />
          <Button :label="t('adminConsole.permissionGroups.assign')" :loading="saving" :disabled="!assignUserId" @click="assignToUser" />
        </div>
      </div>
    </Dialog>
  </div>
</template>
