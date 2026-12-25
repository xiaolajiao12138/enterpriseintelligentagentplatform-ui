import { ref, shallowRef } from 'vue'
import { report } from './api'

/** 页面加载器统一暴露加载、空态和可重试错误，不吞掉服务端异常。 */
export function useLoad<T>(loader: () => Promise<T>, initial: T) {
  const data = shallowRef<T>(initial)
  const loading = ref(false)
  const error = ref('')
  const reload = async () => {
    loading.value = true; error.value = ''
    try { data.value = await loader() } catch (cause) { error.value = (cause as Error).message; report(cause) } finally { loading.value = false }
  }
  return { data, loading, error, reload }
}
