<script setup lang="ts">
import { useData } from 'vitepress';

// VitePress hides the site footer on pages with a sidebar, which is every
// page here, so the notice is shown below the content of each page instead.
const { theme } = useData();
</script>

<template>
  <p class="trademark-notice">{{ theme.trademarkNotice }}</p>
</template>

<style scoped>
.trademark-notice {
  margin-top: 32px;
  font-size: 12px;
  line-height: 20px;
  color: var(--vp-c-text-2);
}
</style>
