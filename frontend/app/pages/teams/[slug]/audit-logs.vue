<script setup lang="ts">
import { waiverOperationId } from '~/utils/waiverAudit'
import type { AuditLog } from '~/types/audit-log'

definePageMeta({ layout: 'team', middleware: 'auth' })

const route = useRoute()
const teamSlug = computed(() => String(route.params.slug))
const { state: gateState, error: gateError, load: reloadGate, onOk: onGateOk } = useTeamAccessGate(teamSlug)
const waiverAuditAccess = useRoleAccess('team', teamSlug)
const canViewWaiverAudit = computed(() => waiverAuditAccess.roleResolved.value && !waiverAuditAccess.roleLoadFailed.value &&
  (waiverAuditAccess.roleName.value === 'SYSTEM_ADMIN' || waiverAuditAccess.isScopeAdmin.value ||
    (waiverAuditAccess.roleName.value === 'DEPUTY_ADMIN' && waiverAuditAccess.can('MANAGE_RECRUITMENT_PENALTIES'))))
const auditLogApi = useAuditLogApi()
const notification = useNotification()
const { markIfDenied } = useScopeNotFound()
const { formatDateTime } = useDatetime()
const { t } = useI18n()
// 免除監査（先行リリースの範囲外）へのリンクは、閉鎖中・閉鎖状態が未取得のときは出さず種別名だけを表示する（A4-2）
const { isRouteAvailable } = useRouteAvailability()

const PAGE_SIZE = 30

const logs = ref<AuditLog[]>([])
const loading = ref(true)
const loadingMore = ref(false)
const nextCursor = ref<string | null>(null)
const hasNext = ref(false)

/**
 * 監査ログを読み込む。
 *
 * BE（`/api/v1/teams/{teamId}/audit-logs`）は `CursorPagedResponse` を返すため総件数を持たない。
 * かつては総件数前提のページャーを置き、`meta.totalElements`（BE が送らない幽霊フィールド）を
 * 読んで常に 0 になっていたため、2ページ目に到達できなかった（CMP-260912-1823）。
 *
 * @param cursor 続きを読む場合の起点カーソル。未指定なら先頭から読み直す
 */
async function loadLogs(cursor?: string) {
  if (cursor) loadingMore.value = true
  else loading.value = true
  try {
    const res = await auditLogApi.listByTeam(teamSlug.value, { cursor, limit: PAGE_SIZE })
    logs.value = cursor ? [...logs.value, ...res.data] : res.data
    nextCursor.value = res.meta.nextCursor
    hasNext.value = res.meta.hasNext
  }
  catch (e) {
    // 非所属・権限なし（403/404）は共通の「見つかりません」へ。トーストは出さない（CMP-261125-1108）
    if (markIfDenied(e)) return
    notification.error(t('auditLog.loadFailed'))
  }
  finally {
    loading.value = false
    loadingMore.value = false
  }
}

/** 次のカーソルぶんを追記読み込みする。 */
function loadMore() {
  if (nextCursor.value) loadLogs(nextCursor.value)
}

onGateOk(() => {
  void waiverAuditAccess.loadPermissions()
  loadLogs()
})
</script>

<template>
  <div>
    <ScopeDeniedEntry v-if="gateState === 'notFound'" scope-type="TEAM" :slug="teamSlug" />
    <div v-else-if="gateState === 'loading'" class="flex justify-center py-8">
      <LoadingBounce />
    </div>
    <DashboardErrorState v-else-if="gateState === 'error'" :error="gateError" @retry="reloadGate" />
    <template v-else>
      <div>
        <PageHeader :title="t('auditLog.title')" class="mb-6" />
        <DataTable :value="logs" :loading="loading" data-key="id" striped-rows>
          <template #empty>
            <div class="py-8 text-center text-surface-500">
              {{ t('auditLog.empty') }}
            </div>
          </template>
          <Column :header="t('auditLog.column.datetime')" style="width: 160px">
            <template #body="{ data }">
              {{ formatDateTime(data.createdAt) }}
            </template>
          </Column>
          <Column field="userName" :header="t('auditLog.column.user')" />
          <Column :header="t('auditLog.column.category')">
            <template #body="{ data }">
              <Badge :value="data.eventCategory" severity="secondary" />
            </template>
          </Column>
          <Column :header="t('auditLog.column.event')"><template #body="{ data }">
            <NuxtLink v-if="canViewWaiverAudit && data.teamId != null && waiverOperationId(data.eventType, data.metadata) && isRouteAvailable(`/scopes/TEAM/${data.teamId}/waiver-audit/${encodeURIComponent(waiverOperationId(data.eventType, data.metadata) ?? '')}`)" :to="`/scopes/TEAM/${data.teamId}/waiver-audit/${encodeURIComponent(waiverOperationId(data.eventType, data.metadata) ?? '')}`">{{ data.eventType }}</NuxtLink><span v-else>{{ data.eventType }}</span>
          </template></Column>
        </DataTable>
        <div v-if="hasNext" class="flex justify-center py-4">
          <Button :label="t('label.loadMore')" text :loading="loadingMore" @click="loadMore" />
        </div>
      </div>
    </template>
  </div>
</template>
