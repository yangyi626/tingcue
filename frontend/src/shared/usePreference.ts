import { useState } from "react";
export function usePreference<T extends string>(
  key: string,
  options: readonly T[],
  fallback: T,
) {
  const [value, set] = useState<T>(() => {
    try {
      const v = localStorage.getItem("tingcue." + key) as T;
      return options.includes(v) ? v : fallback;
    } catch {
      return fallback;
    }
  });
  function update(next: T) {
    set(next);
    try {
      localStorage.setItem("tingcue." + key, next);
    } catch {
      /* Private browsing can disable persistence. */
    }
  }
  return [value, update] as const;
}
