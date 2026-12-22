<script setup>
/** 轻量标签页：通过 v-model 绑定当前 key，tabs = [{key,label,badge}]。 */
defineProps({
  modelValue: { type: String, default: '' },
  tabs: { type: Array, default: () => [] },
});
const emit = defineEmits(['update:modelValue']);
</script>

<template>
  <div class="ind-tabs">
    <button
      v-for="t in tabs"
      :key="t.key"
      class="ind-tab"
      type="button"
      :aria-pressed="modelValue === t.key"
      :class="{ 'is-active': modelValue === t.key }"
      @click="emit('update:modelValue', t.key)"
    >
      {{ t.label }}
      <span v-if="t.badge !== undefined && t.badge !== null" class="ind-tab__badge">{{ t.badge }}</span>
    </button>
  </div>
</template>
