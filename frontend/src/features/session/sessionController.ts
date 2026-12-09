import { api } from "../../shared/api";
import { knownError, type Message } from "../../shared/i18n";
import type { Language, Scenario, SessionNote, Role } from "../../shared/types";
import { notes } from "../../entities/note/store";
import { listen } from "./audio/turns";
import { connectRealtime, sendReferences } from "./audio/realtime";
import { prepareLiveReferences } from "./liveReferences";
import type { Runtime } from "./runtime";

export interface Settings {
  lang: Language;
  scene: Scenario;
  topic: string;
  selected: string;
  selectedTitle: string;
  selectedId: string;
}
interface Snapshot {
  partial?: string;
  phase: "idle" | "connecting" | "active" | "ending";
  record?: SessionNote;
  warning?: Message;
  recall?: Message;
  titles: string[];
  blocked: boolean;
  ctx?: AudioContext;
  stream?: MediaStream;
}
export class SessionController {
  private current?: Runtime;
  private listeners = new Set<() => void>();
  private state: Snapshot = { phase: "idle", titles: [], blocked: false };
  subscribe = (fn: () => void) => {
    this.listeners.add(fn);
    return () => {
      this.listeners.delete(fn);
    };
  };
  snapshot = () => this.state;
  private update(patch: Partial<Snapshot>) {
    this.state = { ...this.state, ...patch };
    this.listeners.forEach((fn) => fn());
  }
  private async recall(s: Runtime) {
    try {
      const { notes } = await api.recall(
        s.record.scene,
        s.record.topic,
        s.abort.signal,
      );
      if (this.current !== s || s.ending) return;
      s.references = notes;
      sendReferences(s);
      this.update({
        recall: notes.length ? "found" : "noneFound",
        titles: notes.map((x) => x.title),
      });
    } catch {
      if (this.current === s && !s.ending)
        this.update({ recall: "knowledgeOffline" });
    }
  }
  private line(
    s: Runtime,
    id: string,
    role: Role,
    text?: string,
    append = false,
  ) {
    if (this.current !== s) return;
    const prior = s.record.lines.find((l) => l.id === id);
    const line = {
      id,
      role,
      text: append
        ? (prior?.text ?? "") + (text ?? "")
        : (text ?? prior?.text ?? ""),
    };
    s.record = {
      ...s.record,
      lines: prior
        ? s.record.lines.map((l) => (l.id === id ? line : l))
        : [...s.record.lines, line],
    };
    if (role === "coach" && !prior) delete s.record.playbackDelay;
    if (text && !append) void notes.save(s.record, false);
    this.update({ record: s.record });
  }
  async toggle(settings: Settings) {
    if (this.current)
      return this.finish(
        this.current,
        undefined,
        this.state.phase === "active",
      );
    if (!navigator.mediaDevices?.getUserMedia) {
      this.update({ warning: "unsupported" });
      return;
    }
    const { lang, scene, topic, selected } = settings;
    const s: Runtime = {
      record: {
        id: crypto.randomUUID(),
        started: Date.now(),
        scene,
        lang,
        topic: topic.trim(),
        note: "",
        lines: [],
      },
      selected,
      references: [],
      abort: new AbortController(),
      ending: false,
      deviceChange: () => void this.finish(s, "route"),
    };
    this.current = s;
    notes.clearWarning();
    this.update({
      phase: "connecting",
      partial: undefined,
      record: s.record,
      titles: [],
      recall: undefined,
      warning: undefined,
      blocked: false,
    });
    const recalled = this.recall(s);
    void notes.retry();
    const active = () => {
      if (s.ending) return;
      this.update({ phase: "active", ctx: s.ctx, stream: s.stream });
      navigator.mediaDevices.addEventListener("devicechange", s.deviceChange);
    };
    try {
      const status = await api.status(s.abort.signal);
      if (s.ending) return;
      if (!status.ready) throw Error("noKey");
      if (
        status.provider === "deepseek"
          ? !window.AudioWorkletNode
          : !window.RTCPeerConnection
      )
        throw Error("unsupported");
      const stream = await navigator.mediaDevices.getUserMedia({
        audio: { echoCancellation: true, noiseSuppression: true },
      });
      if (s.ending) {
        stream.getTracks().forEach((t) => t.stop());
        return;
      }
      s.stream = stream;
      stream.getAudioTracks()[0].onended = s.deviceChange;
      if (status.provider === "deepseek") {
        if (s.selected) {
          void prepareLiveReferences(s, {
            id: settings.selectedId,
            title: settings.selectedTitle,
            text: s.selected.slice(0, 850),
          });
        } else {
          void recalled.then(() => {
            if (!s.ending) return prepareLiveReferences(s);
          });
        }
        const ctx = (s.ctx = new AudioContext({ sampleRate: 16000 }));
        await ctx.resume();
        if (s.ending) return;
        await listen(
          s,
          ctx,
          stream,
          !!status.streaming_asr,
          (partial) => {
            if (this.current === s) this.update({ partial });
          },
          (role, text) => this.line(s, crypto.randomUUID(), role, text),
          (warning) => this.update({ warning }),
          (seconds) => {
            s.record = { ...s.record, playbackDelay: seconds };
            this.update({ record: s.record });
          },
        );
        active();
      } else {
        if (window.AudioContext) s.ctx = new AudioContext();
        await connectRealtime(s, stream, {
          active,
          finish: (error) => void this.finish(s, error),
          warn: (warning) => this.update({ warning }),
          blocked: () => this.update({ blocked: true }),
          line: (...args) => this.line(s, ...args),
        });
      }
    } catch (error) {
      const mic =
        error instanceof Error &&
        ["NotAllowedError", "NotFoundError", "NotReadableError"].includes(
          error.name,
        );
      await this.finish(s, mic ? "micDenied" : knownError(error, "network"));
    }
  }
  async unmute() {
    try {
      await this.current?.audio?.play();
      this.update({ blocked: false });
    } catch {
      this.update({ warning: "route" });
    }
  }
  dispose() {
    if (this.current) void this.finish(this.current);
  }
  private async finish(s: Runtime, reason?: Message, drain = false) {
    if (this.current !== s || s.ending) return;
    s.ending = true;
    this.update({ phase: "ending" });
    clearTimeout(s.timeout);
    navigator.mediaDevices?.removeEventListener("devicechange", s.deviceChange);
    s.stream?.getTracks().forEach((t) => t.stop());
    try {
      await s.closeTurns?.(drain);
      if (drain && s.dc?.readyState === "open")
        await new Promise((r) => setTimeout(r, 1500));
    } finally {
      s.abort.abort();
      s.audio?.pause();
      if (s.audio) s.audio.srcObject = null;
      s.pc?.close();
      void s.ctx?.close().catch(() => {});
      const record = {
        ...s.record,
        lines: s.record.lines.filter((l) => l.text),
      };
      this.current = undefined;
      this.update({
        phase: "idle",
        partial: undefined,
        record,
        warning: reason,
        blocked: false,
        recall: undefined,
        titles: [],
        ctx: undefined,
        stream: undefined,
      });
      if (record.lines.length) {
        await notes.save(record);
        void notes.extract(record);
      }
    }
  }
}
