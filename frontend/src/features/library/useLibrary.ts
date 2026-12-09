import { useEffect, useMemo, useState, useSyncExternalStore } from "react";
import { api } from "../../shared/api";
import type { Note } from "../../shared/types";
import { notes } from "../../entities/note/store";
export function useLibrary(active: boolean) {
  const local = useSyncExternalStore(notes.subscribe, notes.snapshot);
  const [remote, setRemote] = useState<Map<string, Note>>(() => new Map());
  const [status, setStatus] = useState<"ready" | "loading" | "offline">(
    "ready",
  );
  const [revision, setRevision] = useState(0);
  useEffect(() => {
    void notes.load();
  }, []);
  useEffect(() => {
    if (!active) return;
    const controller = new AbortController();
    const { signal } = controller;
    async function load() {
      const updated = new Map<string, Note>();
      setStatus("loading");
      try {
        let page: number | null = 1;
        while (page !== null) {
          const result = await api.list(page, signal);
          if (signal.aborted) return;
          for (const r of result.notes)
            updated.set(r.session_id, {
              id: r.session_id,
              knowledgeId: r.knowledge_id,
              started: new Date(r.day + "T12:00:00").getTime(),
              scene: r.scene,
              topic: r.topic,
              note: r.note,
              remote: true,
              sync: "saved",
              lines: [],
            });
          page = result.next_page;
          if (page !== null) {
            const batch = new Map(updated);
            setRemote((old) => new Map([...old, ...batch]));
          }
        }
        setRemote(updated);
        setStatus("ready");
      } catch {
        if (!signal.aborted) setStatus("offline");
      }
    }
    void load();
    return () => controller.abort();
  }, [active, revision]);
  const entries = useMemo(() => {
    const merged = new Map(remote);
    for (const r of local.records) {
      const prior = merged.get(r.id);
      merged.set(
        r.id,
        prior ? { ...r, note: r.note || prior.note, sync: "saved" } : r,
      );
    }
    return [...merged.values()].sort((a, b) => b.started - a.started);
  }, [local.records, remote]);
  return {
    entries,
    status,
    refresh: () => setRevision((n) => n + 1),
    ...local,
  };
}
