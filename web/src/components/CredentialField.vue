<script setup lang="ts">
// 凭证仅写入服务端受保护配置，前端只持有引用，不回显凭证内容。
import { onMounted, ref } from 'vue'
import Icon from './Icon.vue'
import Modal from './Modal.vue'
import { api, report } from '../lib/api'
import { state, toast } from '../lib/state'
const props=defineProps<{modelValue?:string}>()
const emit=defineEmits<{'update:modelValue':[value:string]}>()
const references=ref<string[]>([]),open=ref(false),name=ref(''),value=ref(''),saving=ref(false)
async function load(){if(!state.actor?.platformAdmin)return;try{const result=await api('/credentials');references.value=Array.isArray(result)?result.map(item=>typeof item==='string'?item:item.credentialRef||item.name):result.items||[]}catch(cause){report(cause)}}
onMounted(load)
async function save(){saving.value=true;try{const result=await api('/credentials','POST',{name:name.value,value:value.value});emit('update:modelValue',result.credentialRef);value.value='';open.value=false;toast('凭证已保存到服务端，表单只引用其标识');await load()}catch(cause){report(cause)}finally{saving.value=false}}
function close(){value.value='';open.value=false}
</script>
<template><div class="credential-control"><input :value="props.modelValue" list="credential-references" placeholder="DB:服务端凭证名" @input="emit('update:modelValue',($event.target as HTMLInputElement).value)"><datalist id="credential-references"><option v-for="item in references" :key="item" :value="item.startsWith('DB:')?item:`DB:${item}`"></option></datalist><button v-if="state.actor?.platformAdmin" type="button" class="button small" @click="open=true"><Icon name="KeyRound" :size="14" />保存新凭证</button></div><Modal v-if="open" title="保存服务端凭证" @close="close"><form @submit.prevent="save"><div class="notice-box"><Icon name="LockKeyhole" /><p>仅管理员可保存凭证。保存后只返回引用，凭证原文不会回显。</p></div><label class="field"><span>凭证名称</span><input v-model="name" required autocomplete="off" placeholder="model-provider"></label><label class="field"><span>凭证内容</span><input v-model="value" type="password" required autocomplete="new-password" placeholder="输入真实凭证"></label><div class="editor-actions"><button class="button" type="button" @click="close">取消</button><button class="button primary" :disabled="saving">保存并引用</button></div></form></Modal></template>
