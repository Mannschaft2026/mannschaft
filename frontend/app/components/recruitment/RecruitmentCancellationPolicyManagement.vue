<script setup lang="ts">
import type { CancellationPolicyResponse, UpdateCancellationPolicyRequest } from '~/types/recruitment'

const props = defineProps<{ scopeId: string }>()
const { t } = useI18n()
const api = useRecruitmentApi()
const confirm = useConfirm()
const { handleApiError } = useErrorHandler()
const { success, error } = useNotification()

const policies = ref<CancellationPolicyResponse[]>([])
const loading = ref(true)
const saving = ref(false)
const loadError = shallowRef<unknown>(null)
const editing = ref(false)
const selected = ref<CancellationPolicyResponse | null>(null)
const selectedInUse = computed(() => selected.value != null
  && policies.value.some(policy => policy.id === selected.value?.id && policy.isInUse),
)

async function load() {
  loading.value = true
  loadError.value = null
  try {
    const result = await api.listTeamCancellationPolicies(props.scopeId)
    policies.value = result.data.filter(policy =>
      policy.isTemplatePolicy && policy.scopeType === 'TEAM' && String(policy.scopeId) === props.scopeId,
    )
  } catch (e) {
    loadError.value = e
  } finally {
    loading.value = false
  }
}

function open(policy: CancellationPolicyResponse | null) {
  if (saving.value || policy?.isInUse) return
  selected.value = policy
  editing.value = true
}

function mutationError(cause: unknown) {
  const code = (cause as { data?: { error?: { code?: string } } })?.data?.error?.code
  if (code === 'RECRUITMENT_320') {
    error(t('recruitment.management.policyInUse'))
    void load()
  } else {
    handleApiError(cause)
  }
}

async function save(body: UpdateCancellationPolicyRequest) {
  if (saving.value || !editing.value || selectedInUse.value) return
  saving.value = true
  try {
    if (selected.value) {
      await api.updateCancellationPolicy(selected.value.id, body)
    } else if (body.freeUntilHoursBefore != null) {
      await api.createCancellationPolicy(props.scopeId, {
        ...body,
        freeUntilHoursBefore: body.freeUntilHoursBefore,
        isTemplatePolicy: true,
      })
    }
    editing.value = false
    success(t('recruitment.management.saved'))
    await load()
  } catch (e) {
    mutationError(e)
  } finally {
    saving.value = false
  }
}

function askArchive(policy: CancellationPolicyResponse) {
  if (saving.value || policy.isInUse) return
  confirm.require({
    message: t('recruitment.management.archivePolicy'),
    acceptLabel: t('recruitment.action.archive'),
    rejectLabel: t('recruitment.action.cancel'),
    accept: async () => {
      if (saving.value) return
      saving.value = true
      try {
        await api.archiveCancellationPolicy(policy.id)
        if (selected.value?.id === policy.id) editing.value = false
        success(t('recruitment.management.archived'))
        await load()
      } catch (e) {
        mutationError(e)
      } finally {
        saving.value = false
      }
    },
  })
}

onMounted(load)
</script>

<template>
  <div class="space-y-4">
    <PageLoading v-if="loading" />
    <DashboardErrorState v-else-if="loadError" :error="loadError" @retry="load" />
    <template v-else>
      <Button :label="t('recruitment.action.createPolicy')" :disabled="saving || editing" icon="pi pi-plus" @click="open(null)" />
      <DashboardEmptyState v-if="!policies.length" icon="pi pi-list" :message="t('recruitment.management.noPolicies')" />
      <ul v-else class="space-y-2">
        <li v-for="policy in policies" :key="policy.id">
          <SectionCard>
            <div class="flex flex-wrap items-start justify-between gap-3">
              <div class="min-w-0">
                <p class="break-words font-semibold">{{ policy.policyName || t('recruitment.management.unnamedPolicy') }}</p>
                <p v-if="policy.isInUse" class="text-sm text-surface-600 dark:text-surface-300">{{ t('recruitment.management.policyInUse') }}</p>
              </div>
              <div class="flex flex-wrap gap-2">
                <Button :label="t('recruitment.action.edit')" outlined :disabled="saving || editing || policy.isInUse" @click="open(policy)" />
                <Button :label="t('recruitment.action.archive')" severity="danger" outlined :disabled="saving || editing || policy.isInUse" @click="askArchive(policy)" />
              </div>
            </div>
          </SectionCard>
        </li>
      </ul>
    </template>

    <SectionCard v-if="editing">
      <RecruitmentCancellationPolicyEditor :policy="selected" :saving="saving" :blocked="selectedInUse" @save="save" @cancel="editing = false" />
    </SectionCard>
  </div>
</template>
