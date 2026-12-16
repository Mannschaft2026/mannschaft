<script setup lang="ts">
const { t } = useI18n()
</script>
<template><SectionCard :title="t('ranch.title')"><p>{{ t('ranch.avatar.description') }}</p><GuardedLink to="/my/ranch" class="flex min-h-11 items-center text-primary">{{ t('ranch.settings.title') }}</GuardedLink><GuardedLink to="/my/ranch/results" class="flex min-h-11 items-center text-primary">{{ t('ranch.diagnosisResults.title') }}</GuardedLink></SectionCard></template>
