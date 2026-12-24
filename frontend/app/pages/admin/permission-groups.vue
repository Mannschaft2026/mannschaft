<script setup lang="ts">
import {
  useAdminPermissionGroupApi,
  type AdminPermissionGroup,
  type AdminPermissionGroupBody,
} from '~/composables/useAdminPermissionGroupApi'
import type { ExtendedScopeView } from '~/composables/useExtendedScopeView'
import { usePermissionGroupList } from '~/composables/usePermissionGroupList'
import { groupListScopes, useInputRegistration, useViewWriteOperations } from '~/composables/useViewWriteOperations'

definePageMeta({ middleware: 'auth' })

const groupApi = useAdminPermissionGroupApi()
const scopeStore = useScopeStore()
const teamStore = useTeamStore()
const organizationStore = useOrganizationStore()
const { t } = useI18n()
const { success, error: showError } = useNotification()
const featureFlags = useFeatureFlagStore()
const { formatDate } = useDatetime()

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
/** hasValidScope のときだけ使う。 */
const apiScope = computed(() => ({ scopeType: apiScopeType.value!, scopeId: apiScopeId.value! }))

// 入口ガード: 対象スコープの ADMIN / DEPUTY_ADMIN（BE の checkAdminOrAbove と同じ。CMP-261121-2127）。
const { ready } = useAdminScopeGuard('DEPUTY_ADMIN')

/** ADMIN 専用権限を含むグループを扱えるのは、対象スコープの ADMIN 本人だけ（BE が 403 にする）。 */
const canGrantAdminOnly = computed(() => {
  const list = apiScopeType.value === 'ORGANIZATION' ? organizationStore.myOrganizations : teamStore.myTeams
  return list.find(item => item.id === apiScopeId.value)?.role === 'ADMIN'
})

function listScopes(): string[] {
  if (!apiScopeType.value) return []
  return groupListScopes(apiScopeType.value === 'TEAM' ? 'team' : 'organization', apiScopeId.value)
}

const {
  groups,
  view,
  loading,
  loadFailed,
  loadError,
  generation,
  load,
  reloadSince,
} = usePermissionGroupList<AdminPermissionGroup>(
  () => groupApi.getPermissionGroupsWithView(apiScope.value),
  // 入口ガードの判定が通るまで admin API を呼ばない。
  () => ready.value && hasValidScope.value,
  () => listScopes(),
)

/** ファイル共有は範囲外。閉鎖中・開閉が未取得や取得失敗のときは選択肢を出さない。 */
const fileOptionsAvailable = computed(() => featureFlags.closureState === 'open' && view.value === 'OPEN')

const showForm = ref(false)
const editingId = ref<number | null>(null)
const editingGroup = computed(() => {
  const group = groups.value.find(g => g.id === editingId.value)
  return group ? { ...group, permissions: group.permissions ?? [] } : null
})

function closeForm() {
  showForm.value = false
  editingId.value = null
}
function openCreate() {
  editingId.value = null
  showForm.value = true
}
function openEdit(group: { id: number }) {
  editingId.value = group.id
  if (editingGroup.value) showForm.value = true
}
function submitForm(groupId: number | null, body: AdminPermissionGroupBody, formView: ExtendedScopeView | null) {
  return groupId === null
    ? groupApi.createPermissionGroup(apiScope.value, body, formView)
    : groupApi.updatePermissionGroup(groupId, body, formView)
}
// 取り直しに失敗した・編集中のグループが消えたときは、ダイアログを閉じる（新規作成に化けさせない）。
watch([loadFailed, generation], () => {
  if (loadFailed.value || (editingId.value !== null && !editingGroup.value)) closeForm()
})

const showAssignDialog = ref(false)
const selectedGroup = ref<AdminPermissionGroup | null>(null)
const assignUserId = ref<number | null>(null)
const saving = ref(false)

function openAssign(group: AdminPermissionGroup) {
  selectedGroup.value = group
  assignUserId.value = null
  showAssignDialog.value = true
}

/** 一覧を取り直すときは、割当の対象と入力を捨てる（古い内容を保存させない）。 */
let closingForReload = false
watch(loading, (now) => {
  if (!now) return
  closingForReload = true
  showAssignDialog.value = false
  selectedGroup.value = null
  assignUserId.value = null
  closingForReload = false
})

const writes = useViewWriteOperations({
  reloadSince,
  scopeKey: () => scopeKey(),
  listScopes,
})
/** 同一対象ロックのキーの先頭（作成・編集ダイアログと同じ形）。 */
const scopeKey = () => `${apiScopeType.value?.toLowerCase()}:${apiScopeId.value}`
const groupKey = (groupId: number) => `${scopeKey()}:group:${groupId}`
const duplicateKey = (groupId: number) => `${scopeKey()}:duplicate:${groupId}`
const assignKey = (groupId: number, userId: number) => `${scopeKey()}:assign:${groupId}:${userId}`
/** 同じグループ・ユーザーの割当の応答を待っているか。 */
const assignWriting = computed(() =>
  !!selectedGroup.value && !!assignUserId.value && writes.isWriting(assignKey(selectedGroup.value.id, assignUserId.value)))
// 作成・編集ダイアログは自分で登録する。割当ダイアログは画面が持つので、ここで登録する。
useInputRegistration(() => showAssignDialog.value)
// ダイアログの開閉・対象の切替で、それより前の書き込みは今の画面の操作ではなくなる。
// 取り直しのために割当を閉じるのは利用者の操作ではないので、数えない（拒否を知らせられるようにする）。
watch([showForm, editingId, showAssignDialog, selectedGroup, assignUserId, apiScopeType, apiScopeId], () => {
  if (closingForReload) return
  saving.value = false
  writes.invalidate()
}, { flush: 'sync' })

async function duplicateGroup(group: AdminPermissionGroup) {
  const formView = view.value
  await writes.run({
    target: duplicateKey(group.id),
    hold: 'write',
    write: () => groupApi.duplicatePermissionGroup(group.id, formView),
    onSuccess: () => success('権限グループを複製しました'),
    onFailure: () => showError('複製に失敗しました'),
  })
}

async function deleteGroup(group: AdminPermissionGroup) {
  if (!confirm(`「${group.name}」を削除しますか？`)) return
  await writes.run({
    target: groupKey(group.id),
    hold: 'refetch',
    write: () => groupApi.deletePermissionGroup(group.id),
    onSuccess: () => success('権限グループを削除しました'),
    onFailure: () => showError('削除に失敗しました'),
  })
}

async function assignToUser() {
  if (!selectedGroup.value || !assignUserId.value) return
  const groupId = selectedGroup.value.id
  const userId = assignUserId.value
  const scope = apiScope.value
  const formView = view.value
  saving.value = true
  await writes.run({
    target: assignKey(groupId, userId),
    hold: 'write',
    write: () => groupApi.assignPermissionGroup(scope, groupId, userId, formView),
    onSuccess: (current) => {
      success('ユーザーに権限グループを割り当てました')
      if (current) showAssignDialog.value = false
    },
    onFailure: () => showError('割り当てに失敗しました'),
    onFinish: () => {
      saving.value = false
    },
  })
}

watch([apiScopeType, apiScopeId], () => {
  closeForm()
  void load()
})
whenAdminGuardReady(ready, load)
</script>

<template>
  <div v-if="ready" class="mx-auto max-w-6xl">
    <div class="mb-6 flex items-center justify-between">
      <PageHeader title="権限グループ管理" />
      <Button label="新規作成" icon="pi pi-plus" :disabled="!hasValidScope || loadFailed" data-testid="permission-group-create" @click="openCreate" />
    </div>

    <PersonalScopeUnsupportedNotice v-if="!hasValidScope" />

    <PageLoading v-else-if="loading" />

    <DashboardErrorState
      v-else-if="loadFailed"
      :error="loadError"
      testid="permission-groups-load-error"
      @retry="load"
    />

    <DataTable v-else :value="groups" striped-rows data-key="id">
      <template #empty>
        <div class="py-8 text-center text-surface-500">権限グループがありません</div>
      </template>
      <Column field="name" header="グループ名">
        <template #body="{ data }">
          <span>{{ data.name }}</span>
          <span
            v-if="data.restrictedByExtendedScope"
            class="block text-xs text-amber-600"
            :data-testid="`group-restricted-${data.id}`"
          >{{ t('teamAffiliations.group_form.extended_scope_restricted') }}</span>
        </template>
      </Column>
      <Column header="パーミッション数" style="width: 140px">
        <template #body="{ data }">
          <Tag :value="`${data.permissions?.length ?? 0}件`" severity="info" />
        </template>
      </Column>
      <Column header="割り当て人数" style="width: 120px">
        <template #body="{ data }">
          {{ data.memberCount ?? 0 }}人
        </template>
      </Column>
      <Column header="作成日" style="width: 140px">
        <template #body="{ data }">
          <span class="text-sm">{{ formatDate(data.createdAt) }}</span>
        </template>
      </Column>
      <Column header="操作" style="width: 220px">
        <template #body="{ data }">
          <div class="flex gap-1">
            <Button label="編集" size="small" severity="info" text @click="openEdit(data)" />
            <Button label="複製" size="small" severity="secondary" text :disabled="data.restrictedByExtendedScope || writes.isWriting(duplicateKey(data.id))" :data-testid="`group-duplicate-${data.id}`" @click="duplicateGroup(data)" />
            <Button label="割り当て" size="small" severity="success" text :disabled="data.restrictedByExtendedScope" :data-testid="`group-assign-${data.id}`" @click="openAssign(data)" />
            <Button label="削除" size="small" severity="danger" text :disabled="writes.isWriting(groupKey(data.id))" :data-testid="`group-delete-${data.id}`" @click="deleteGroup(data)" />
          </div>
        </template>
      </Column>
    </DataTable>

    <!-- 作成・編集ダイアログ（チーム・組織の画面と共通） -->
    <TeamPermissionGroupFormDialog
      v-model:visible="showForm"
      :scope-type="apiScopeType === 'ORGANIZATION' ? 'organization' : 'team'"
      team-slug=""
      :team-id="apiScopeId"
      :group="editingGroup"
      :can-grant-admin-only="canGrantAdminOnly"
      :groups-view="view"
      :groups-loading="loading"
      :generation="generation"
      :reload-since="reloadSince"
      :submit="submitForm"
      :hide-file-options="!fileOptionsAvailable"
      @saved="load"
      @reload="load"
    />

    <!-- ユーザー割り当てダイアログ -->
    <Dialog
      v-model:visible="showAssignDialog"
      :header="`ユーザー割り当て: ${selectedGroup?.name}`"
      :style="{ width: '400px' }"
      modal
    >
      <div class="flex flex-col gap-4">
        <div>
          <label class="mb-1 block text-sm font-medium">ユーザーID</label>
          <InputNumber v-model="assignUserId" class="w-full" placeholder="ユーザーIDを入力" />
        </div>
        <div class="flex justify-end gap-2">
          <Button label="キャンセル" severity="secondary" text @click="showAssignDialog = false" />
          <Button label="割り当て" :loading="saving" :disabled="!assignUserId || assignWriting" data-testid="assign-submit" @click="assignToUser" />
        </div>
      </div>
    </Dialog>
  </div>
</template>
