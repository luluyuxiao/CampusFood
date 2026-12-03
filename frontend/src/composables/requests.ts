import { onScopeDispose, reactive, ref, shallowRef } from 'vue'
import { ElMessage } from 'element-plus'
import { errorMessage } from '../http'

export function useResource<T>(initial: T) {
  const data = shallowRef<T>(initial)
  const loading = ref(false)
  const error = ref('')
  let controller: AbortController | undefined

  async function load(query: (signal: AbortSignal) => Promise<T>, quiet = false) {
    controller?.abort()
    const request = new AbortController()
    controller = request
    loading.value = !quiet || loading.value
    error.value = ''
    try {
      const value = await query(request.signal)
      if (!request.signal.aborted) data.value = value
    } catch (failure) {
      if (!request.signal.aborted) error.value = errorMessage(failure)
    } finally {
      if (!request.signal.aborted) loading.value = false
    }
  }

  function clear() {
    controller?.abort()
    data.value = initial
    loading.value = false
    error.value = ''
  }

  onScopeDispose(() => controller?.abort())
  return { data, loading, error, load, clear }
}

export function useActions() {
  const pending = reactive(new Set<string>())

  async function run(key: string, action: () => Promise<void>) {
    if (pending.has(key)) return
    pending.add(key)
    try {
      await action()
    } catch (error) {
      ElMessage.error(errorMessage(error))
    } finally {
      pending.delete(key)
    }
  }

  return { pending, run }
}

export function useClock() {
  const now = ref(Date.now())
  const timer = window.setInterval(() => { now.value = Date.now() }, 1000)
  onScopeDispose(() => window.clearInterval(timer))
  return now
}
