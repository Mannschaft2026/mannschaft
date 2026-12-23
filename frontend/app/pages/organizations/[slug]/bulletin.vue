<script setup lang="ts">
import type { BulletinThreadResponse } from '~/types/bulletin'
import { parseAnnouncementRouteId } from '~/utils/announcementRoute'

definePageMeta({ middleware: 'auth' })

const { t } = useI18n()
const route = useRoute()
const orgSlug = String(route.params.slug)
const { isScopeAdmin, canManageScope, can, isMember, loadPermissions } = useRoleAccess('organization', orgSlug)
/**
 * 掲示板の管理（ピン・ロック・他人のスレッド削除・保管庫へ・保管庫の管理・他人の添付の削除）は、
 * ADMIN か MANAGE_CONTENT を権限グループで明示付与された DEPUTY_ADMIN だけ（BE の requireManageContent と同じ資格。
 * 権限グループの無い DEPUTY は BE が 403 で拒否する）。本人のスレッド・添付の削除は BulletinThreadDetail が本人判定で出す。
 */
const canManageContent = computed(() =>
  isScopeAdmin.value || (canManageScope.value && can('MANAGE_CONTENT')))

const selectedThread = ref<BulletinThreadResponse | null>(null)
const showCreateDialog = ref(false)
const listRef = ref<{ refresh: () => void } | null>(null)
const { getScopedThread } = useBulletinApi()
const { getOrganization } = useOrganizationApi()
const { handleApiError } = useErrorHandler()
const linkLoading = ref(false)
const linkError = shallowRef<unknown>(null)
let linkSequence = 0

/** 元リンクのthreadIdはこのscopeの詳細APIで認可してから開く。 */
async function loadLinkedThread(): Promise<void> {
  const request = ++linkSequence
  selectedThread.value = null
  linkError.value = null
  linkLoading.value = true
  try {
    const threadId = parseAnnouncementRouteId(route.query.threadId)
    if (threadId === undefined) return
    const scope = await getOrganization(orgSlug)
    const numericId = scope.data.numericId
    if (typeof numericId !== 'number' || !Number.isSafeInteger(numericId) || numericId <= 0) {
      throw new Error('Invalid organization scope identifier')
    }
    const result = await getScopedThread('organizations', String(numericId), threadId)
    if (result.data.id !== threadId || result.data.scopeType !== 'ORGANIZATION' || String(result.data.scopeId) !== String(numericId)) {
      throw new Error('Bulletin thread does not match its route scope')
    }
    if (request === linkSequence) selectedThread.value = result.data
  }
  catch (error) {
    if (request !== linkSequence) return
    linkError.value = error
    handleApiError(error)
  }
  finally {
    if (request === linkSequence) linkLoading.value = false
  }
}
watch(() => route.query.threadId, () => { void loadLinkedThread() })
onScopeDispose(() => { ++linkSequence })

/** タブ: 'threads'=通常一覧 / 'archive'=保管庫ビュー。 */
const activeTab = ref<'threads' | 'archive'>('threads')

function onSaved() { listRef.value?.refresh() }

function onSwitchTab(tab: 'threads' | 'archive') {
  activeTab.value = tab
  selectedThread.value = null
}

onMounted(async () => { await loadPermissions(); await loadLinkedThread() })
</script>

<template>
  <div>
    <PageHeader :title="t('bulletin.title')" />

    <PageLoading v-if="linkLoading" />
    <DashboardErrorState v-else-if="linkError" :error="linkError" @retry="loadLinkedThread" />
    <div v-else-if="selectedThread" class="mx-auto max-w-3xl">
      <BulletinThreadDetail :thread-id="selectedThread.id" :can-manage="canManageContent" :can-delete-others-attachments="canManageContent" @back="selectedThread = null" />
    </div>
    <template v-else>
      <!-- 一覧 / 保管庫 タブ切替 -->
      <div class="mb-4 flex gap-2 border-b border-surface-200 dark:border-surface-700">
        <button
          type="button"
          class="-mb-px border-b-2 px-3 py-2 text-sm font-medium transition-colors"
          :class="activeTab === 'threads' ? 'border-primary text-primary' : 'border-transparent text-surface-500 hover:text-surface-700'"
          @click="onSwitchTab('threads')"
        >
          <i class="pi pi-list mr-1" />{{ t('bulletin.tab.threads') }}
        </button>
        <button
          type="button"
          class="-mb-px border-b-2 px-3 py-2 text-sm font-medium transition-colors"
          :class="activeTab === 'archive' ? 'border-primary text-primary' : 'border-transparent text-surface-500 hover:text-surface-700'"
          @click="onSwitchTab('archive')"
        >
          <i class="pi pi-inbox mr-1" />{{ t('bulletin.tab.archive') }}
        </button>
      </div>

      <BulletinThreadList
        v-if="activeTab === 'threads'"
        ref="listRef"
        scope-type="ORGANIZATION"
        :scope-id="orgSlug"
        :can-manage="canManageContent"
        :can-create="isMember"
        @select="(t) => selectedThread = t"
        @create="showCreateDialog = true"
      />

      <BulletinArchiveView
        v-else
        scope-type="ORGANIZATION"
        :scope-id="orgSlug"
        :can-manage="canManageContent"
        @select="(t) => selectedThread = t"
      />
    </template>

    <BulletinThreadForm v-model:visible="showCreateDialog" scope-type="ORGANIZATION" :scope-id="orgSlug" @saved="onSaved" />
  </div>
</template>
