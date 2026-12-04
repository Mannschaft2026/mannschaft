<template>
  <Dialog
    v-model:visible="visible"
    :header="$t('shift.visualReview.title')"
    modal
    :style="{ width: 'min(520px, calc(100vw - 2rem))' }"
    :draggable="false"
    :closable="!busy"
    :close-on-escape="!busy"
    data-testid="auto-assign-review-dialog"
  >
    <div class="space-y-4">
      <p v-if="reviewed" class="text-sm">{{ $t('shift.visualReview.resume') }}</p>
      <p v-if="rows.length === 0" class="text-sm">{{ $t('shift.visualReview.empty') }}</p>
      <div v-else>
        <h3 class="font-medium">{{ $t('shift.visualReview.proposals') }}</h3>
        <ul class="mt-2 divide-y divide-surface-200" data-testid="auto-assign-review-proposals">
          <li v-for="row in rows" :key="row.id" class="break-words py-2 text-sm">
            <div class="font-medium">{{ row.member }}</div>
            <div>{{ row.slot }}</div>
          </li>
        </ul>
      </div>

      <div v-if="!reviewed" class="space-y-4">
        <div v-if="rows.length > 0" class="space-y-3">
          <div v-for="(item, idx) in checkItems" :key="idx" class="flex items-start gap-3">
            <Checkbox
              v-model="checkedItems"
              :value="idx"
              :input-id="`review-check-${idx}`"
              :disabled="busy"
            />
            <label :for="`review-check-${idx}`" class="text-sm text-surface-700 cursor-pointer leading-relaxed">
              {{ item }}
            </label>
          </div>
        </div>

        <div>
          <label for="review-note" class="block text-sm font-medium text-surface-700 mb-1">
            {{ $t('shift.visualReview.note') }}
          </label>
          <Textarea id="review-note" v-model="note" rows="3" maxlength="500" :disabled="busy" class="w-full" />
        </div>
      </div>
    </div>

    <template #footer>
      <Button
        :label="$t('button.cancel')"
        :disabled="busy"
        severity="secondary"
        text
        @click="visible = false"
      />
      <Button
        :label="$t(submitLabel)"
        :disabled="!canSubmit"
        :loading="busy"
        icon="pi pi-check"
        data-testid="auto-assign-review-submit"
        @click="onSubmit"
      />
    </template>
  </Dialog>
</template>

<script setup lang="ts">
const visible = defineModel<boolean>('visible', { default: false })

const props = defineProps<{
  rows: Array<{ id: number; member: string; slot: string }>
  busy: boolean
  reviewed: boolean
}>()

const emit = defineEmits<{
  submit: [note: string | undefined]
}>()

const { t } = useI18n()
const note = ref('')
const checkedItems = ref<number[]>([])

const checkItems = computed(() => [
  t('shift.visualReview.check1'),
  t('shift.visualReview.check2'),
  t('shift.visualReview.check3'),
  t('shift.visualReview.check4'),
  t('shift.visualReview.check5'),
])

const submitLabel = computed(() => {
  if (props.reviewed) return 'shift.visualReview.confirmRemaining'
  return props.rows.length ? 'shift.visualReview.submitConfirm' : 'shift.visualReview.submit'
})

const canSubmit = computed(() =>
  !props.busy && note.value.trim().length <= 500
  && (props.reviewed || !props.rows.length || checkedItems.value.length === checkItems.value.length),
)

function onSubmit(): void {
  if (canSubmit.value) emit('submit', props.reviewed ? undefined : note.value.trim() || undefined)
}
</script>
