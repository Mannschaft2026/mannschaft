<script setup lang="ts">
import type { DigestSummaryResponse } from '~/types/timeline-digest'

definePageMeta({ layout: 'team', middleware: 'auth' })

const route = useRoute()
const teamSlug = computed(() => String(route.params.slug))
const { state: gateState, error: gateError, load: reloadGate, onOk: onGateOk } = useTeamAccessGate(teamSlug)
const { listDigests, deleteDigest, publishDigest, regenerateDigest } = useTimelineDigestApi()
const notification = useNotification()
const { markIfDenied } = useScopeNotFound()
const { t } = useI18n()
const { formatDate } = useDatetime()

const digests = ref<DigestSummaryResponse[]>([])
const loading = ref(false)
const showGenerateDialog = ref(false)
const showConfigDialog = ref(false)

const styleLabels = computed((): Record<string, string> => ({
  SUMMARY: t('timeline_digest.style_summary'),
  NARRATIVE: t('timeline_digest.style_narrative'),
  HIGHLIGHTS: t('timeline_digest.style_highlights'),
  TEMPLATE: t('timeline_digest.style_template'),
}))


async function loadDigests() {
  loading.value = true
  try {
    const res = await listDigests()
    digests.value = res.data
  } catch (e) {
    // 非所属・権限なし（403/404）は共通の「見つかりません」へ。トーストは出さない（CMP-261125-1108）
    if (markIfDenied(e)) return
    notification.error(t('timeline_digest.error_load_list'))
  } finally {
    loading.value = false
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

onGateOk(loadDigests)
</script>

<template>
  <div>
    <ScopeNotFound v-if="gateState === 'notFound'" />
    <div v-else-if="gateState === 'loading'" class="flex justify-center py-8">
      <LoadingBounce />
    </div>
    <DashboardErrorState v-else-if="gateState === 'error'" :error="gateError" @retry="reloadGate" />
    <template v-else>
      <div>
        <div class="mb-6 flex items-center justify-between">
          <h1 class="text-2xl font-bold">{{ $t('timeline_digest.title') }}</h1>
          <div class="flex gap-2">
            <Button
              :label="$t('timeline_digest.button_config')"
              icon="pi pi-cog"
              severity="secondary"
              outlined
              @click="showConfigDialog = true"
            />
            <Button
              :label="$t('timeline_digest.button_generate')"
              icon="pi pi-bolt"
              @click="showGenerateDialog = true"
            />
          </div>
        </div>

        <DataTable
          :value="digests"
          :loading="loading"
          data-key="id"
          striped-rows
          :rows="20"
        >
          <template #empty>
            <div class="py-8 text-center text-surface-500">{{ $t('timeline_digest.empty') }}</div>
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
                  v-if="data.status === 'GENERATED'"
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
          v-model:visible="showGenerateDialog"
          scope-type="TEAM"
          :scope-id="teamSlug"
          @generated="onGenerated"
        />

        <Dialog
          v-model:visible="showConfigDialog"
          modal
          :header="$t('timeline_digest.dialog_config_title')"
          :style="{ width: '480px' }"
        >
          <DigestConfigForm
            scope-type="TEAM"
            :scope-id="teamSlug"
          />
        </Dialog>
      </div>
    </template>
  </div>
</template>
