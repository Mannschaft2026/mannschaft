<script setup lang="ts">
/**
 * チーム詳細「権限グループ」タブ（永続シェル配下の子ルート）。F01.2.1 8-D（設計書 §3.2）。
 * ヘッダ・タブは親 `pages/teams/[slug].vue`（ScopePageShell）が常駐描画する。
 *
 * 権限グループの一覧を、組織側と同じ `OrgPermissionGroupList`（スコープ非依存）で表示する。
 * `MANAGE_ORG_AFFILIATION` を含むグループには印が付く。グループの割当は、メンバー一覧
 * （/teams/{slug}/members）の各メンバーの操作メニュー「権限グループ」から行う。
 *
 * 画面（一覧）を出すのはチーム ADMIN・DEPUTY_ADMIN・管理レンズ ON のとき。それ以外が直打ちした場合は親シェルの
 * 滞在ガードが `/teams/{slug}` へ戻し（AC-K03）、ガードが効く前も一覧 API は呼ばない。
 * 作成・編集（と割当）はチーム ADMIN 本人だけ（CMP-261211-1354。BE は権限名を問わず checkScopeAdminOnly）。
 * 副管理者・SYSTEM_ADMIN 兼任者には一覧を読み取り専用で出し、理由を注記する。
 */
import { useDialogDismissal } from '~/composables/useDialogDismissal'
import { useTeamShellContext } from '~/composables/useTeamShellContext'
import { useTeamMembers, type TeamPermissionGroup } from '~/composables/team/useTeamMembers'
import { fetchGroupsWithGrant, usePermissionGroupList, type ScopeGrant } from '~/composables/usePermissionGroupList'
import { useDialogRetention, useRetainedRow } from '~/composables/useDialogRetention'
import { groupListScopes, providePageFlight } from '~/composables/useViewWriteOperations'

definePageMeta({
  middleware: 'auth',
  layout: 'default',
})

const { t } = useI18n()
const route = useRoute()
const teamSlug = computed(() => String(route.params.slug))

const { permissionsLoading, canViewPermissionGroups, canManagePermissionGroups, canGrantAdminOnlyPermissions, team } = useTeamShellContext()

/** 画面の外枠が示す操作可否。一覧の取り直しでは更新されないので、下の `grant` と両方で判定する。 */
const shellEditable = computed(() => canManagePermissionGroups.value && canGrantAdminOnlyPermissions.value)
const api = useApi()
const { getPermissionGroupsWithView } = useTeamMembers()

const { groups, extra, view, loading, reloading, loadFailed, generation, loadError, losses, load, reloadSince } = usePermissionGroupList<TeamPermissionGroup, ScopeGrant>(
  (_, onLost) => fetchGroupsWithGrant(api, 'teams', teamSlug.value, () => getPermissionGroupsWithView(teamSlug.value), onLost),
  () => canViewPermissionGroups.value,
  () => groupListScopes('team', team.value?.numericId, teamSlug.value),
)

/** 主 API(一覧)の 403/404 は、ほかの子ページと同じく「見つかりません」に寄せる(操作可否の確認は補助取得なので対象外)。 */
const { markIfDenied } = useScopeNotFound()
watch(loadError, (error) => {
  if (error) markIfDenied(error)
})

/** 表示中の一覧と同じ取得で確かめた操作可否（確認前・別のチームの値は使わない）。 */
const grant = computed(() => extra.value?.slug === teamSlug.value ? extra.value.state : undefined)
/** 作成・編集を出してよいか（チーム ADMIN 本人。SYSTEM_ADMIN 兼任者・副管理者は読み取り専用）。 */
const editable = computed(() => shellEditable.value && grant.value === 'editable')

/** このページの単一進行（書き込むのは作成・編集ダイアログ）。 */
const flight = providePageFlight()
const showForm = ref(false)
const editingId = ref<number | null>(null)

function openCreate() {
  if (!editable.value || flight.busy) return
  editingId.value = null
  showForm.value = true
}

function openEdit(group: { id: number }) {
  if (!editable.value || flight.busy) return
  editingId.value = group.id
  showForm.value = true
}

function closeForm() {
  showForm.value = false
  editingId.value = null
}

const dismiss = useDialogDismissal()
// 閉じるのは、操作できなくなった・対象が削除されたと確定したときだけ。取得の一時的な失敗の間は、隠して入力を保つ。
const interrupted = useDialogRetention({
  loadFailed,
  loadError,
  losses,
  grant: () => grant.value,
  revoked: () => !shellEditable.value,
  generation,
  onLost: (explained) => {
    if (explained) closeForm()
    else dismiss('forbidden', showForm.value, closeForm)
  },
  onConfirmed: () => {
    if (editingId.value !== null && !groups.value.some(row => row.id === editingId.value)) dismiss('gone', showForm.value, closeForm)
  },
})
const editingGroup = useRetainedRow(() => groups.value, editingId, interrupted)

onMounted(() => void load())
// 別のチームへの移動は利用者の操作なので、知らせずに閉じる(下の操作可否の監視より先に閉じる)。
watch(teamSlug, () => closeForm(), { flush: 'sync' })
watch([canViewPermissionGroups, teamSlug], () => {
  dismiss('forbidden', showForm.value, closeForm)
  void load()
})
</script>

<template>
  <div v-if="canViewPermissionGroups" class="mt-4 space-y-4">
    <PageHeader
      :title="t('teamAffiliations.permission_groups.title')"
      size="sm"
      :back-to="`/teams/${teamSlug}`"
    />
    <SectionCard>
      <p class="mb-2 text-sm text-surface-500">
        {{ t('teamAffiliations.permission_groups.hint') }}
      </p>
      <div v-if="grant === 'failed'" class="mb-2 space-y-2">
        <Message severity="error" data-testid="permission-groups-editable-error">
          {{ t('adminConsole.permissionGroups.editableLoadError') }}
        </Message>
        <Button :label="t('adminConsole.permissionGroups.editableRetry')" size="small" outlined data-testid="permission-groups-editable-retry" @click="load" />
      </div>
      <Message
        v-else-if="!shellEditable || grant === 'readonly'"
        severity="info"
        class="mb-2"
        data-testid="permission-groups-admin-only-notice"
      >
        {{ t('teamAffiliations.permission_groups.admin_only_notice') }}
      </Message>
      <div class="mb-2 flex flex-wrap items-center justify-between gap-2">
        <!-- 割当はメンバー一覧の「権限グループ」ボタン（ADMIN 本人だけに出る）で行う。副管理者には行き止まりになるので出さない -->
        <NuxtLink
          v-if="editable"
          :to="`/teams/${teamSlug}/members`"
          class="text-sm text-primary-600 hover:underline"
          data-testid="permission-groups-go-members"
        >
          {{ t('teamAffiliations.permission_groups.go_members') }}
        </NuxtLink>
        <Button
          v-if="editable"
          :label="t('teamAffiliations.permission_groups.create')"
          icon="pi pi-plus"
          size="small"
          :disabled="flight.busy"
          data-testid="permission-group-create"
          @click="openCreate"
        />
      </div>
      <div v-if="loading" class="flex justify-center py-8">
        <ProgressSpinner style="width: 2rem; height: 2rem" />
      </div>
      <div v-else-if="loadFailed" class="space-y-3" data-testid="permission-groups-load-error">
        <Message severity="error">
          {{ t('teamAffiliations.permission_groups.load_error') }}
        </Message>
        <Button
          :label="t('loadErrorState.retry')"
          icon="pi pi-refresh"
          size="small"
          outlined
          data-testid="permission-groups-retry"
          @click="load"
        />
      </div>
      <OrgPermissionGroupList v-else :groups="groups" :editable="editable" :busy="flight.busy" @edit="openEdit" />
    </SectionCard>
    <TeamPermissionGroupFormDialog
      v-if="editable || interrupted"
      v-model:visible="showForm"
      :interrupted="interrupted"
      :team-slug="teamSlug"
      :team-id="team?.numericId ?? null"
      :group="editingGroup"
      :groups="groups"
      :can-grant-admin-only="editable"
      :groups-view="view"
      :groups-loading="loading"
      :groups-reloading="!!(reloading || permissionsLoading)"
      :generation="generation"
      :reload-since="reloadSince"
      @saved="load"
      @reload="load"
    />
  </div>
</template>
