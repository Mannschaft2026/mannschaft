<script setup lang="ts">
import type { CampaignDiscount, CampaignMoney } from '~/composables/useCampaignPurchaseApi'
const props = defineProps<{ initial: CampaignMoney; next: CampaignMoney; discount: CampaignDiscount }>()
const { t, locale } = useI18n()
function money(amount: number, currency: string) {
  return new Intl.NumberFormat(locale.value, { style: 'currency', currency }).format(amount)
}
</script>
<template>
  <div class="space-y-3">
    <div v-for="item in [{ key: 'initial', current: props.initial, regular: props.discount.initialRegularTotal, discount: props.discount.initialDiscountAmount }, { key: 'next', current: props.next, regular: props.discount.nextRegularTotal, discount: props.discount.nextDiscountAmount }]" :key="item.key">
      <h3>{{ t(`campaignPurchase.${item.key}`) }}</h3>
      <dl>
        <div><dt>{{ t('campaignPurchase.regular') }}</dt><dd>{{ money(item.regular.amountIncludingTax, item.regular.currency) }}</dd></div>
        <div><dt>{{ t('campaignPurchase.discountLabel') }}</dt><dd>{{ money(item.discount, item.current.currency) }}</dd></div>
        <div><dt>{{ t('campaignPurchase.tax') }}</dt><dd>{{ money(item.current.taxAmount, item.current.currency) }}</dd></div>
        <div><dt>{{ t('campaignPurchase.total') }}</dt><dd>{{ money(item.current.amountIncludingTax, item.current.currency) }}</dd></div>
      </dl>
    </div>
  </div>
</template>
