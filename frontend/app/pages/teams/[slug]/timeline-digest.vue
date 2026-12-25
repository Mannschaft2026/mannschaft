<script setup lang="ts">
import type { DigestSummaryResponse } from '~/types/timeline-digest'

definePageMeta({ layout: 'team', middleware: 'auth' })

const route = useRoute()
const teamSlug = computed(() => String(route.params.slug))
const { team, state: gateState, error: gateError, load: reloadGate, onOk: onGateOk } = useTeamAccessGate(teamSlug)
// ダイジェスト API は slug ではなく内部の数値 ID を要求する。ゲートが 200 を返したチーム詳細の numericId を使う。
const numericScopeId = computed(() => {
  const id = team.value?.numericId
  return gateState.value === 'ok' && id != null && Number.isSafeInteger(id) && id > 0 ? id : null
})
const { listDigests, deleteDigest, publishDigest, regenerateDigest } = useTimelineDigestApi()
const notification = useNotification()
const { markIfDenied } = useScopeNotFound()
const { t } = useI18n()
const { formatDate } = useDatetime()
// ブログへの公開は ADMIN か、権限グループで MANAGE_CONTENT を委任された副管理者だけ（BE の判定と同じ。CMP-261224-1218）。
const { isScopeAdmin, roleName, can, loadPermissions } = useRoleAccess('team', teamSlug)
const canPublishToBlog = computed(
  () => isScopeAdmin.value || (roleName.value === 'DEPUTY_ADMIN' && can('MANAGE_CONTENT')),
)

const digests = ref<DigestSummaryResponse[]>([])
const loading = ref(true)
const loadFailed = ref(false)
let requestSeq = 0
const showGenerateDialog = ref(false)
const showConfigDialog = ref(false)

const styleLabels = computed(
  (): Record<string, string> => ({
    SUMMARY: t('timeline_digest.style_summary'),
    NARRATIVE: t('timeline_digest.style_narrative'),
    HIGHLIGHTS: t('timeline_digest.style_highlights'),
    TEMPLATE: t('timeline_digest.style_template'),
  }),
)

async function loadDigests() {
  const seq = ++requestSeq
  const scopeId = numericScopeId.value
  loading.value = true
  loadFailed.value = false
  if (scopeId == null) {
    loading.value = false
    loadFailed.value = true
    return
  }
  try {
    const res = await listDigests('TEAM', scopeId)
    if (seq !== requestSeq || numericScopeId.value !== scopeId) return
    digests.value = res.data
  } catch (e) {
    if (seq !== requestSeq || numericScopeId.value !== scopeId) return
    // 非所属・権限なし（403/404）は共通の「見つかりません」へ。トーストは出さない（CMP-261125-1108）
    if (markIfDenied(e)) return
    loadFailed.value = true
    notification.error(t('timeline_digest.error_load_list'))
  } finally {
    if (seq === requestSeq && numericScopeId.value === scopeId) loading.value = false
  }
}

async function onPublish(digest: DigestSummaryResponse) {
  try {
    await publishDigest(digest.id, {})
    notification.success(t('timeline_digest.success_publish'))
    await loadDigests()
  } catch {
    notification.error(t('timeline_digest.error_publish'))
  }
}

async function onRegenerate(digest: DigestSummaryResponse) {
  try {
    await regenerateDigest(digest.id)
    notification.success(t('timeline_digest.success_regenerate'))
    await loadDigests()
  } catch {
    notification.error(t('timeline_digest.error_regenerate'))
  }
}

async function onDelete(digest: DigestSummaryResponse) {
  try {
    await deleteDigest(digest.id)
    notification.success(t('timeline_digest.success_delete'))
    await loadDigests()
  } catch {
    notification.error(t('timeline_digest.error_delete'))
  }
}

function onGenerated() {
  loadDigests()
}

// slug が変わったら前スコープの一覧・ダイアログを捨てる（読み込みはゲートが ok に戻ったときに onOk で行う）。
watch(teamSlug, () => {
  digests.value = []
  showGenerateDialog.value = false
  showConfigDialog.value = false
  requestSeq++
})
// 権限の取得もゲートが ok になってから行う（403/404 のときに本文側の API を呼ばない）。
onGateOk(() => {
  void loadPermissions()
  return loadDigests()
})
onBeforeUnmount(() => {
  requestSeq++
})
</script>

<template>
  <ScopeDeniedEntry v-if="gateState === 'notFound'" scope-type="TEAM" :slug="teamSlug" />
  <div v-else-if="gateState === 'loading'" class="flex justify-center py-8">
    <LoadingBounce />
  </div>
  <DashboardErrorState v-else-if="gateState === 'error'" :error="gateError" @retry="reloadGate" />
  <div v-else class="min-w-0">
    <PageHeader
      :title="$t('timeline_digest.title')"
      :back="false"
      class="mb-6 items-center [&_h1]:text-2xl"
    >
      <template #actions>
        <Button
          class="shrink-0 whitespace-nowrap"
          :label="$t('timeline_digest.button_config')"
          icon="pi pi-cog"
          severity="secondary"
          outlined
          @click="showConfigDialog = true"
        />
        <Button
          class="shrink-0 whitespace-nowrap"
          :label="$t('timeline_digest.button_generate')"
          icon="pi pi-bolt"
          @click="showGenerateDialog = true"
        />
      </template>
    </PageHeader>

    <DashboardErrorState
      v-if="loadFailed"
      @retry="numericScopeId ? loadDigests() : reloadGate()"
    />
    <DataTable
      v-else
      :value="digests"
      :loading="loading"
      data-key="id"
      striped-rows
      :rows="20"
      table-style="min-width: 48rem"
    >
      <template #empty>
        <div class="py-8 text-left text-surface-500">{{ $t('timeline_digest.empty') }}</div>
      </template>

      <Column :header="$t('timeline_digest.column_period')">
        <template #body="{ data }">
          {{ formatDate(data.periodStart) }} 〜 {{ formatDate(data.periodEnd) }}
        </template>
      </Column>

      <Column :header="$t('timeline_digest.column_style')">
        <template #body="{ data }">
          {{ styleLabels[data.digestStyle] ?? data.digestStyle }}
        </template>
      </Column>

      <Column :header="$t('timeline_digest.column_status')">
        <template #body="{ data }">
          <DigestStatusBadge :status="data.status" />
        </template>
      </Column>

      <Column :header="$t('timeline_digest.column_post_count')">
        <template #body="{ data }">
          {{ data.postCount }}
        </template>
      </Column>

      <Column :header="$t('timeline_digest.column_created_at')">
        <template #body="{ data }">
          {{ formatDate(data.createdAt) }}
        </template>
      </Column>

      <Column :header="$t('timeline_digest.column_actions')" style="width: 180px">
        <template #body="{ data }">
          <div class="flex gap-1">
            <Button
              v-if="data.status === 'GENERATED' && canPublishToBlog"
              v-tooltip.top="$t('timeline_digest.tooltip_publish')"
              icon="pi pi-upload"
              size="small"
              severity="primary"
              text
              rounded
              @click="onPublish(data)"
            />
            <Button
              v-tooltip.top="$t('timeline_digest.tooltip_regenerate')"
              icon="pi pi-refresh"
              size="small"
              severity="secondary"
              text
              rounded
              @click="onRegenerate(data)"
            />
            <Button
              v-tooltip.top="$t('timeline_digest.tooltip_delete')"
              icon="pi pi-trash"
              size="small"
              severity="danger"
              text
              rounded
              @click="onDelete(data)"
            />
          </div>
        </template>
      </Column>
    </DataTable>

    <DigestGenerateDialog
      v-if="numericScopeId"
      :key="numericScopeId"
      v-model:visible="showGenerateDialog"
      scope-type="TEAM"
      :scope-id="numericScopeId"
      @generated="onGenerated"
    />

    <Dialog
      v-if="numericScopeId"
      v-model:visible="showConfigDialog"
      modal
      :header="$t('timeline_digest.dialog_config_title')"
      :style="{ width: '480px' }"
    >
      <DigestConfigForm :key="numericScopeId" scope-type="TEAM" :scope-id="numericScopeId" />
    </Dialog>
  </div>
</template>
