<script setup lang="ts">
const visible = defineModel<boolean>('visible', { default: false })

const emit = defineEmits<{
  created: [poll: { question: string; options: string[]; expiresAt?: string }]
}>()

const question = ref('')
const options = ref(['', ''])
const expiresAt = ref<Date | null>(null)
const { invalid: expiryInvalid, listeners: expiryListeners, reset: resetExpiryValidation }
  = useDatePickerManualValidation('mm/dd/yy', { showTime: true })
defineExpose({ hasInvalidDateInput: () => expiryInvalid.value })

function addOption() {
  if (options.value.length < 4) {
    options.value.push('')
  }
}

function removeOption(index: number) {
  if (options.value.length > 2) {
    options.value.splice(index, 1)
  }
}

const isValid = computed(() => {
  return !expiryInvalid.value && question.value.trim().length > 0
    && options.value.filter(o => o.trim().length > 0).length >= 2
})

function onSubmit() {
  if (!isValid.value) return
  const poll: { question: string; options: string[]; expiresAt?: string } = {
    question: question.value.trim(),
    options: options.value.filter(o => o.trim()).map(o => o.trim()),
  }
  if (expiresAt.value) {
    poll.expiresAt = expiresAt.value.toISOString()
  }
  emit('created', poll)
  resetForm()
  visible.value = false
}

function resetForm() {
  resetExpiryValidation()
  question.value = ''
  options.value = ['', '']
  expiresAt.value = null
}
</script>

<template>
  <Dialog v-model:visible="visible" :header="$t('personal_pages.poll.title')" modal class="w-full max-w-lg">
    <div class="flex flex-col gap-4">
      <div>
        <label class="mb-1 block text-sm font-medium">{{ $t('personal_pages.poll.question') }}</label>
        <InputText v-model="question" class="w-full" :placeholder="$t('personal_pages.poll.question_placeholder')" />
      </div>

      <div>
        <label class="mb-1 block text-sm font-medium">{{ $t('personal_pages.poll.options') }}</label>
        <div class="flex flex-col gap-2">
          <div v-for="(_, index) in options" :key="index" class="flex items-center gap-2">
            <InputText
              v-model="options[index]"
              class="flex-1"
              :placeholder="$t('personal_pages.poll.option', { n: index + 1 })"
            />
            <Button
              v-if="options.length > 2"
              icon="pi pi-times"
              text
              rounded
              severity="danger"
              size="small"
              @click="removeOption(index)"
            />
          </div>
          <Button
            v-if="options.length < 4"
            :label="$t('familyTeam.coin_toss.add_option')"
            icon="pi pi-plus"
            text
            size="small"
            @click="addOption"
          />
        </div>
      </div>

      <div>
        <label class="mb-1 block text-sm font-medium">{{ $t('announcement.form_closes_at') }}</label>
        <DatePicker v-model="expiresAt" show-time class="w-full" :placeholder="$t('personal_pages.poll.no_deadline')" :invalid="expiryInvalid" v-on="expiryListeners" />
        <small v-if="expiryInvalid" class="text-sm text-red-600" role="alert">{{ $t('common.dateTimeInputInvalid') }}</small>
      </div>
    </div>

    <template #footer>
      <Button :label="$t('button.cancel')" text @click="visible = false" />
      <Button :label="$t('button.create')" :disabled="!isValid" @click="onSubmit" />
    </template>
  </Dialog>
</template>
