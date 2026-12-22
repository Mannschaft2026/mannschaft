<script setup lang="ts">
import type {
  CancellationFeeType,
  CancellationPolicyResponse,
  CancellationPolicyTierRequest,
  UpdateCancellationPolicyRequest,
} from '~/types/recruitment'

const props = defineProps<{ policy: CancellationPolicyResponse | null; saving: boolean; blocked?: boolean }>()
const emit = defineEmits<{ save: [body: UpdateCancellationPolicyRequest]; cancel: [] }>()
const { t } = useI18n()

interface Tier {
  hours: number | null
  feeType: CancellationFeeType
  value: number | null
}
const policyName = ref(props.policy?.policyName ?? '')
const freeHours = ref<number | null>(props.policy?.freeUntilHoursBefore ?? null)
const tiers = ref<Tier[]>(props.policy?.tiers.map(tier => ({
  hours: tier.appliesAtOrBeforeHours,
  feeType: tier.feeType,
  value: tier.feeValue,
})) ?? [])
const originalTiers = JSON.stringify(tiers.value)
const errorKey = ref('')
const feeTypes = computed(() => [
  { value: 'PERCENTAGE', label: t('recruitment.tier.percentage') },
  { value: 'FIXED', label: t('recruitment.tier.fixed') },
])

function isPositive(value: number | null): value is number {
  return value != null && Number.isInteger(value) && value > 0 && value <= 2_147_483_647
}

function submit() {
  if (props.saving || props.blocked) return
  errorKey.value = ''
  if (!isPositive(freeHours.value)) {
    errorKey.value = 'validation.required'
    return
  }
  let previous = freeHours.value
  const tierRequests: CancellationPolicyTierRequest[] = []
  for (const tier of tiers.value) {
    if (!isPositive(tier.hours) || !isPositive(tier.value)
      || tier.hours >= previous || (tier.feeType === 'PERCENTAGE' && tier.value > 100)) {
      errorKey.value = 'recruitment.management.invalidTiers'
      return
    }
    tierRequests.push({
      tierOrder: tierRequests.length + 1,
      appliesAtOrBeforeHours: tier.hours,
      feeType: tier.feeType,
      feeValue: tier.value,
    })
    previous = tier.hours
  }
  emit('save', {
    ...(props.policy || policyName.value.trim() ? { policyName: policyName.value.trim() } : {}),
    freeUntilHoursBefore: freeHours.value,
    ...(!props.policy || JSON.stringify(tiers.value) !== originalTiers ? { tiers: tierRequests } : {}),
  })
}
</script>

<template>
  <form class="space-y-4" @submit.prevent="submit">
    <div class="grid gap-3 md:grid-cols-2">
      <div class="flex flex-col gap-1">
        <label for="policy-name">{{ t('recruitment.management.policyName') }}</label>
        <InputText id="policy-name" v-model="policyName" maxlength="100" />
      </div>
      <div class="flex flex-col gap-1">
        <label for="policy-free-hours">{{ t('recruitment.policy.freeUntilHoursBefore') }}</label>
        <InputNumber v-model="freeHours" input-id="policy-free-hours" :use-grouping="false" :min="1" required />
      </div>
    </div>

    <fieldset
      v-for="(tier, index) in tiers"
      :key="index"
      class="rounded border border-surface-200 p-3 dark:border-surface-700"
    >
      <legend>{{ t('recruitment.policy.tierOrder') }} {{ index + 1 }}</legend>
      <div class="grid gap-3 md:grid-cols-3">
        <div class="flex min-w-0 flex-col gap-1">
          <label :for="`policy-tier-hours-${index}`">{{ t('recruitment.tier.appliesAtOrBeforeHours') }}</label>
          <InputNumber v-model="tier.hours" :input-id="`policy-tier-hours-${index}`" :use-grouping="false" :min="1" required />
        </div>
        <div class="flex min-w-0 flex-col gap-1">
          <label :for="`policy-tier-type-${index}`">{{ t('recruitment.tier.feeType') }}</label>
          <Select v-model="tier.feeType" :input-id="`policy-tier-type-${index}`" :options="feeTypes" option-label="label" option-value="value" />
        </div>
        <div class="flex min-w-0 flex-col gap-1">
          <label :for="`policy-tier-value-${index}`">{{ t('recruitment.tier.feeValue') }}</label>
          <InputNumber v-model="tier.value" :input-id="`policy-tier-value-${index}`" :use-grouping="false" :min="1" required />
        </div>
      </div>
      <Button class="mt-2" type="button" severity="secondary" text :label="t('recruitment.policy.removeTier')" @click="tiers.splice(index, 1)" />
    </fieldset>

    <Button v-if="tiers.length < 4" type="button" outlined :label="t('recruitment.policy.addTier')" @click="tiers.push({ hours: null, feeType: 'PERCENTAGE', value: null })" />
    <p v-if="blocked" role="alert" class="text-amber-700 dark:text-amber-300">{{ t('recruitment.management.policyInUse') }}</p>
    <p v-if="errorKey" role="alert" class="text-red-600 dark:text-red-400">{{ t(errorKey) }}</p>
    <div class="flex flex-wrap gap-2">
      <Button type="submit" :label="t('recruitment.action.save')" :loading="saving" :disabled="blocked" />
      <Button type="button" severity="secondary" text :disabled="saving" :label="t('recruitment.action.cancel')" @click="emit('cancel')" />
    </div>
  </form>
</template>
