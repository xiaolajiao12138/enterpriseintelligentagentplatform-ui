<script setup lang="ts">
// 对删除与撤销提供明确的操作确认文案。
import { ref } from 'vue'
import Modal from './Modal.vue'
import Icon from './Icon.vue'
withDefaults(defineProps<{ label?: string; message: string; dangerous?: boolean; disabled?: boolean }>(), { label: '删除', dangerous: true, disabled: false })
const emit = defineEmits<{ confirm: [] }>()
const open = ref(false)
</script>
<template><button class="button small" :class="{ danger: dangerous }" :disabled="disabled" @click="open = true"><slot>{{ label }}</slot></button><Modal v-if="open" :title="`确认${label}`" @close="open = false"><div class="confirm-copy"><Icon name="CircleAlert" :size="24" /><p>{{ message }}</p></div><template #footer><button class="button" @click="open = false">取消</button><button class="button" :class="dangerous ? 'danger-solid' : 'primary'" @click="emit('confirm'); open = false">确认{{ label }}</button></template></Modal></template>
