import { api } from "../../shared/api";
import { knownError, type Message } from "../../shared/i18n";
import { readNotes, saveNote } from "../../shared/storage";
import type { Note } from "../../shared/types";

class Notes {
  private rows = new Map<string, Note>();
  private listeners = new Set<() => void>();
  private loading?: Promise<void>;
  private syncing = new Set<string>();
  private extracting = new Set<string>();
  private state = {
    records: [] as Note[],
    extracting: new Set<string>(),
    warning: null as Message | null,
  };
  subscribe = (fn: () => void) => {
    this.listeners.add(fn);
    return () => {
      this.listeners.delete(fn);
    };
  };
  snapshot = () => this.state;
  private publish(warning = this.state.warning) {
    this.state = {
      records: [...this.rows.values()],
      extracting: new Set(this.extracting),
      warning,
    };
    this.listeners.forEach((fn) => fn());
  }
  clearWarning = () => this.publish(null);
  load() {
    return (this.loading ??= this.hydrate());
  }
  private async hydrate() {
    try {
      for (const r of await readNotes())
        if (!this.rows.has(r.id)) this.rows.set(r.id, r);
      this.publish();
      void this.retry();
    } catch {
      this.publish("storage");
    }
  }
  async save(record: Note, visible = true) {
    const copy = structuredClone(record);
    if (visible) {
      this.rows.set(copy.id, copy);
      this.publish();
    }
    try {
      await saveNote(copy);
      return true;
    } catch {
      this.publish("storage");
      return false;
    }
  }
  async retry() {
    for (const r of this.rows.values())
      if (r.sync === "pending") await this.sync(r);
  }
  async sync(r: Note) {
    if (!r.scene || r.sync !== "pending" || this.syncing.has(r.id)) return;
    this.syncing.add(r.id);
    try {
      const { id } = await api.archive({
        ...r,
        scene: r.scene,
        lang: r.lang ?? "zh",
        topic: r.topic ?? "",
      });
      await this.save({ ...r, knowledgeId: id, sync: "saved" });
    } catch {
      /* A pending record is retried on the next visit. */
    } finally {
      this.syncing.delete(r.id);
    }
  }
  async extract(r: Note) {
    const transcript = r.lines
      .filter((l) => l.role === "room" && l.text)
      .map((l) => l.text)
      .join("\n");
    if (!transcript || this.extracting.has(r.id)) return;
    this.extracting.add(r.id);
    this.publish();
    try {
      const parts = [];
      for (let i = 0; i < transcript.length; i += 24000)
        parts.push(
          (await api.extract(r.lang ?? "zh", transcript.slice(i, i + 24000)))
            .note,
        );
      const updated: Note = { ...r, note: parts.join("\n\n"), sync: "pending" };
      await this.save(updated);
      void this.sync(updated);
    } catch (error) {
      this.publish(knownError(error));
    } finally {
      this.extracting.delete(r.id);
      this.publish();
    }
  }
}
export const notes = new Notes();
