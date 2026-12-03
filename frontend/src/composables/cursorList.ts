import { computed, ref } from 'vue'
import { useResource } from './requests'

export function useCursorList<T extends { id: number }>(
  query: (params: { beforeId?: number; limit: number }, signal: AbortSignal) => Promise<T[]>,
) {
  const pageSize = 20
  const { data, loading, error, load, clear } = useResource<T[]>([])
  const more = ref(false)
  const rows = computed(() => data.value)

  function refresh(quiet = false) {
    return load(async signal => {
      const result = await query({ limit: pageSize + 1 }, signal)
      if (!signal.aborted) more.value = result.length > pageSize
      return result.slice(0, pageSize)
    }, quiet)
  }

  function nextPage() {
    if (!more.value || loading.value) return
    const previous = data.value
    void load(async signal => {
      const result = await query({ beforeId: previous.at(-1)?.id, limit: pageSize + 1 }, signal)
      if (!signal.aborted) more.value = result.length > pageSize
      return previous.concat(result.slice(0, pageSize))
    })
  }

  return { rows, loading, error, more, refresh, nextPage, clear }
}
