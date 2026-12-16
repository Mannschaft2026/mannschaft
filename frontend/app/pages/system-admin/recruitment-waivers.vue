<script setup lang="ts">
definePageMeta({ middleware: ['auth', 'system-admin'] })
const { t } = useI18n()
const scopeType = ref<'TEAM' | 'ORGANIZATION'>('TEAM')
const scopeId = ref<number | null>(null)
const destination = computed(() => scopeId.value && Number.isSafeInteger(scopeId.value) && scopeId.value > 0 ? `/scopes/${scopeType.value}/${scopeId.value}/no-show-waivers` : null)
</script>
<template><main class="mx-auto max-w-xl p-4"><PageHeader :title="t('recruitment.waiver.title')" /><label for="scope-type">{{ t('recruitment.waiver.scopeType') }}</label><Select v-model="scopeType" input-id="scope-type" :options="['TEAM', 'ORGANIZATION']" /><label for="scope-id">{{ t('recruitment.waiver.scopeId') }}</label><InputNumber v-model="scopeId" input-id="scope-id" :min="1" :use-grouping="false" /><NuxtLink v-if="destination" :to="destination">{{ t('recruitment.waiver.title') }}</NuxtLink></main></template>
