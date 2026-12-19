<script setup lang="ts">
import type { MembershipApprovalPreview } from '~/types/membershipSubscription'

defineProps<{ quote: MembershipApprovalPreview }>()
const { formatDateTime } = useDatetime()
</script>

<template>
  <dl>
    <template v-if="quote.beneficiaryName">
      <dt>{{ $t('payment.membership.subscription.beneficiary') }}</dt>
      <dd>{{ quote.beneficiaryName }}</dd>
    </template>
    <dt>{{ $t('payment.membership.subscription.nextBilling') }}</dt>
    <dd>
      {{ formatDateTime(quote.nextChargeAt) }}
      {{ $t(quote.interval === 'YEARLY' ? 'payment.membership.subscription.yearly' : 'payment.membership.subscription.monthly') }}
    </dd>
  </dl>
</template>
