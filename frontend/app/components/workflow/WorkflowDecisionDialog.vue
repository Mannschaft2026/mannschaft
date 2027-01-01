<script setup lang="ts">
import type { ElectronicSeal } from '~/types/seal'
import { sanitizeHtml } from '~/utils/sanitizeHtml'

const visible = defineModel<boolean>('visible', { required: true })

const props = defineProps<{
  decisionType: 'APPROVED' | 'REJECTED'
  submitting: boolean
  isSealRequired?: boolean
  userId?: number
}>()

const emit = defineEmits<{
  submit: [comment: string, sealId: number | undefined]
}>()

const decisionComment = ref('')
const selectedSealId = ref<number | undefined>(undefined)
const seals = ref<ElectronicSeal[]>([])
const loadingSeals = ref(false)
const sealError = ref<unknown>(null)
const { handleApiError } = useErrorHandler()
const sealId = useId()
const commentId = useId()

const showSealSelector = computed(
  () => props.isSealRequired && props.decisionType === 'APPROVED',
)

async function loadSeals() {
  if (!showSealSelector.value || !props.userId) return
  loadingSeals.value = true
  sealError.value = null
  seals.value = []
  try {
    const { getSeals } = useSealApi()
    seals.value = await getSeals(props.userId)
    if (seals.value.length > 0 && !selectedSealId.value) {
      selectedSealId.value = seals.value[0]!.sealId
    }
  } catch (error) {
    sealError.value = error
    handleApiError(error, '電子印鑑の取得')
  } finally {
    loadingSeals.value = false
  }
}

watch(visible, (v) => {
  if (v) {
    decisionComment.value = ''
    selectedSealId.value = undefined
    loadSeals()
  }
})

function onSubmit() {
  emit('submit', decisionComment.value.trim(), selectedSealId.value)
}
</script>

<template>
  <Dialog
    v-model:visible="visible"
    :header="props.decisionType === 'APPROVED' ? $t('workflow.common.approve') : $t('workflow.common.reject')"
    :style="{ width: 'min(440px, 95vw)' }"
    modal
  >
    <div class="flex flex-col gap-4">
      <p>
        {{ props.decisionType === 'APPROVED' ? $t('workflow.decision.approve_confirm') : $t('workflow.decision.reject_confirm') }}
      </p>

      <!-- 電子印鑑選択（承認 + isSealRequired の場合のみ表示） -->
      <div v-if="showSealSelector">
        <label :for="sealId" class="mb-1 block text-sm font-medium">
          {{ $t('workflow.decision.seal') }} <span class="text-red-500">*</span>
        </label>
        <div v-if="loadingSeals" class="flex items-center gap-2 text-sm text-surface-500">
          <i class="pi pi-spin pi-spinner" /> {{ $t('button.loading') }}
        </div>
        <DashboardErrorState v-else-if="sealError" :error="sealError" show-retry @retry="loadSeals" />
        <div v-else-if="seals.length === 0" class="text-sm">
          <p>{{ $t('workflow.decision.no_seal') }}</p>
          <GuardedLink to="/settings/seals" class="mt-1 inline-flex items-center text-primary hover:underline">
            {{ $t('workflow.decision.create_seal') }}
          </GuardedLink>
        </div>
        <Select
          v-else
          v-model="selectedSealId"
          :label-id="sealId"
          :options="seals"
          option-label="displayText"
          option-value="sealId"
          :placeholder="$t('workflow.decision.seal_placeholder')"
          class="w-full"
        >
          <template #option="{ option }">
            <div class="flex items-center gap-3">
              <!-- svgData は印影の描画に要る要素だけを通す -->
              <!-- eslint-disable-next-line vue/no-v-html -->
              <div class="size-8 shrink-0" v-html="sanitizeHtml(option.svgData, { allowSvg: true })" />
              <span>{{ option.displayText }}</span>
            </div>
          </template>
        </Select>
      </div>

      <div>
        <label :for="commentId" class="mb-1 block text-sm font-medium">{{ $t('workflow.common.comment') }}</label>
        <Textarea
          :id="commentId"
          v-model="decisionComment"
          rows="3"
          class="w-full"
          :placeholder="$t('workflow.decision.comment_placeholder')"
        />
      </div>
    </div>
    <template #footer>
      <Button :label="$t('button.cancel')" text @click="visible = false" />
      <Button
        :label="props.decisionType === 'APPROVED' ? $t('workflow.common.approve') : $t('workflow.common.reject')"
        :severity="props.decisionType === 'APPROVED' ? 'success' : 'danger'"
        :loading="submitting"
        :disabled="showSealSelector && !selectedSealId"
        @click="onSubmit"
      />
    </template>
  </Dialog>
</template>
