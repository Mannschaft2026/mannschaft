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
import { useTeamShellContext } from '~/composables/useTeamShellContext'
import { useTeamMembers, type TeamPermissionGroup } from '~/composables/team/useTeamMembers'

definePageMeta({
  middleware: 'auth',
  layout: 'default',
})

const { t } = useI18n()
const route = useRoute()
const teamSlug = computed(() => String(route.params.slug))

const { canViewPermissionGroups, canManagePermissionGroups, canGrantAdminOnlyPermissions, team } = useTeamShellContext()

/** 作成・編集を出してよいか（チーム ADMIN 本人。SYSTEM_ADMIN 兼任者・副管理者は読み取り専用）。 */
const editable = computed(() => canManagePermissionGroups.value && canGrantAdminOnlyPermissions.value)
const { getPermissionGroups } = useTeamMembers()

const groups = ref<TeamPermissionGroup[]>([])
const showForm = ref(false)
const editingGroup = ref<TeamPermissionGroup | null>(null)

function openCreate() {
  if (!editable.value) return
  editingGroup.value = null
  showForm.value = true
}

function openEdit(group: { id: number }) {
  if (!editable.value) return
  editingGroup.value = groups.value.find(g => g.id === group.id) ?? null
  showForm.value = true
}
const loading = ref(false)
const loadFailed = ref(false)

/** 最後の要求の応答だけを反映する（チーム切替・再試行で古い応答が新しい表示を上書きしない）。 */
let requestSeq = 0

async function load() {
  if (!canViewPermissionGroups.value) return
  const seq = ++requestSeq
  loading.value = true
  loadFailed.value = false
  try {
    const res = await getPermissionGroups(teamSlug.value)
    if (seq !== requestSeq) return
    groups.value = res.data
  }
  catch {
    if (seq !== requestSeq) return
    // 取得失敗は「グループなし」に見せず、エラー表示にする（症状を隠さない）。
    groups.value = []
    loadFailed.value = true
  }
  if (seq === requestSeq) loading.value = false
}

onMounted(() => void load())
watch([canViewPermissionGroups, teamSlug], () => void load())
onBeforeUnmount(() => {
  requestSeq++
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
      <Message
        v-if="!editable"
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
      <OrgPermissionGroupList v-else :groups="groups" :editable="editable" @edit="openEdit" />
    </SectionCard>
    <TeamPermissionGroupFormDialog
      v-if="editable"
      v-model:visible="showForm"
      :team-slug="teamSlug"
      :team-id="team?.numericId ?? null"
      :group="editingGroup"
      :can-grant-admin-only="canGrantAdminOnlyPermissions"
      @saved="load"
    />
  </div>
</template>
