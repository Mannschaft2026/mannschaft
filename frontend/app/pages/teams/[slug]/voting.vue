<script setup lang="ts">
import type { VoteSessionResponse } from '~/types/voting'

definePageMeta({ layout: 'team', middleware: 'auth' })
const route = useRoute()
const teamSlug = String(route.params.slug)
const { state: gateState, error: gateError, load: reloadGate, onOk: onGateOk } = useTeamAccessGate(teamSlug)

const { getSessions, createSession } = useVotingApi()
const notification = useNotification()
const { markIfDenied } = useScopeNotFound()
const { relativeTime } = useRelativeTime()

const sessions = ref<VoteSessionResponse[]>([])
const loading = ref(false)

async function load() {
  loading.value = true
  try {
    const res = await getSessions({ scope_type: 'TEAM', scope_id: teamSlug })
    sessions.value = res.data
  } catch (e) {
    // 非所属・権限なし（403/404）は共通の「見つかりません」へ。トーストは出さない（CMP-261125-1108）
    if (markIfDenied(e)) return
    notification.error('投票セッションの取得に失敗しました')
  } finally {
    loading.value = false
  }
}

function getStatusClass(s: string): string {
  switch (s) {
    case 'DRAFT':
      return 'bg-surface-100 text-surface-600'
    case 'OPEN':
      return 'bg-green-100 text-green-700'
    case 'CLOSED':
      return 'bg-yellow-100 text-yellow-700'
    case 'FINALIZED':
      return 'bg-blue-100 text-blue-700'
    default:
      return 'bg-surface-100'
  }
}

const showCreateDialog = ref(false)
const saving = ref(false)
const form = ref({
  title: '',
  description: '',
  votingMode: 'MEETING' as 'MEETING' | 'WRITTEN',
  isAnonymous: false,
})

function openCreateDialog() {
  form.value = { title: '', description: '', votingMode: 'MEETING', isAnonymous: false }
  showCreateDialog.value = true
}

async function handleCreate() {
  if (!form.value.title.trim()) return
  saving.value = true
  try {
    await createSession({
      scopeType: 'TEAM',
      scopeId: teamSlug,
      title: form.value.title,
      description: form.value.description || undefined,
      votingMode: form.value.votingMode,
      isAnonymous: form.value.isAnonymous,
    })
    notification.success('投票セッションを作成しました')
    showCreateDialog.value = false
    await load()
  } catch {
    notification.error('投票セッションの作成に失敗しました')
  } finally {
    saving.value = false
  }
}

onGateOk(() => load())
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
        <div class="mb-4 flex items-center justify-between">
          <PageHeader title="議決権行使" />
          <Button label="投票セッションを作成" icon="pi pi-plus" size="small" @click="openCreateDialog" />
        </div>
        <PageLoading v-if="loading" size="40px" />
        <div v-else class="flex flex-col gap-3">
          <SectionCard
            v-for="s in sessions"
            :key="s.id"
          >
            <div class="mb-2 flex items-center gap-2">
              <span :class="getStatusClass(s.status)" class="rounded px-2 py-0.5 text-xs font-medium">{{
                s.status
              }}</span>
              <span class="rounded bg-surface-100 px-1.5 py-0.5 text-xs">{{ s.votingMode }}</span>
              <span v-if="s.isAnonymous" class="text-xs text-surface-400"
                ><i class="pi pi-eye-slash" /> 無記名</span
              >
            </div>
            <h3 class="text-sm font-semibold">{{ s.title }}</h3>
            <div class="mt-1 flex items-center gap-3 text-xs text-surface-400">
              <span>{{ s.motions.length }}議案</span>
              <span>投票 {{ s.votedCount }}/{{ s.eligibleCount }}</span>
              <span>委任 {{ s.delegatedCount }}</span>
              <span>{{ relativeTime(s.createdAt) }}</span>
            </div>
          </SectionCard>
          <DashboardEmptyState
            v-if="sessions.length === 0"
            icon="pi pi-check-square"
            message="投票セッションがありません"
          />
        </div>

        <Dialog v-model:visible="showCreateDialog" modal header="投票セッション作成" :style="{ width: '28rem' }">
          <div class="flex flex-col gap-4 py-2">
            <div class="flex flex-col gap-1">
              <label class="text-sm font-medium">タイトル <span class="text-red-500">*</span></label>
              <InputText v-model="form.title" placeholder="例: 2026年度総会" class="w-full" />
            </div>
            <div class="flex flex-col gap-1">
              <label class="text-sm font-medium">説明</label>
              <Textarea v-model="form.description" rows="3" class="w-full" />
            </div>
            <div class="flex flex-col gap-1">
              <label class="text-sm font-medium">投票方式</label>
              <Select
                v-model="form.votingMode"
                :options="[
                  { label: '書面投票', value: 'WRITTEN' },
                  { label: '総会（対面）', value: 'MEETING' },
                ]"
                option-label="label"
                option-value="value"
                class="w-full"
              />
            </div>
            <div class="flex items-center gap-2">
              <Checkbox v-model="form.isAnonymous" :binary="true" input-id="anon" />
              <label for="anon" class="text-sm">無記名投票</label>
            </div>
          </div>
          <template #footer>
            <Button label="キャンセル" text :disabled="saving" @click="showCreateDialog = false" />
            <Button label="作成" icon="pi pi-check" :loading="saving" @click="handleCreate" />
          </template>
        </Dialog>
      </div>
    </template>
  </div>
</template>
