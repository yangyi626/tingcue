import { useEffect, useMemo, useRef, useState } from "react";
import { native } from "./bridge";
import type { RecordingInfo } from "./RecordingPanel";
export function clockTime(ms: number) {
  const s = Math.floor(ms / 1000);
  return Math.floor(s / 60) + ":" + String(s % 60).padStart(2, "0");
}

const eventName = "tingcue-wave-ready";
function envelope(values: number[], count: number) {
  const n = Math.min(values.length, count);
  return Array.from({ length: n }, (_, i) => {
    const first = Math.floor((i * values.length) / n),
      last = Math.floor(((i + 1) * values.length) / n);
    let max = 0;
    for (let j = first; j < last; j++) max = Math.max(max, values[j]);
    return max;
  });
}
function Wave({
  levels,
  position = 0,
  compact = false,
}: {
  levels: number[];
  position?: number;
  compact?: boolean;
}) {
  const bars = useMemo(
    () => envelope(levels, compact ? 58 : 88),
    [levels, compact],
  );
  return (
    <svg
      className="levelWave"
      viewBox={"0 0 " + bars.length * 4 + " 64"}
      preserveAspectRatio="none"
      aria-hidden="true"
    >
      {bars.map((level, i) => {
        const h = Math.max(2, Math.min(62, level * 0.31));
        return (
          <rect
            key={i}
            x={4 * i + 0.6}
            y={32 - h / 2}
            width="2.8"
            height={h}
            rx="1.4"
            fill={
              i / bars.length < position
                ? "#2959ef"
                : compact
                  ? "#7195ed"
                  : "#97b2f9"
            }
          />
        );
      })}
    </svg>
  );
}

export function WavePreview({ id, label }: { id: string; label: string }) {
  const el = useRef<HTMLSpanElement>(null);
  const [levels, set] = useState<number[]>([]);
  useEffect(() => {
    let alive = true;
    const observer = new IntersectionObserver((entries) => {
      if (!entries.some((e) => e.isIntersecting)) return;
      observer.disconnect();
      void native<number[]>("recordingWaveform", { id, preview: true })
        .then((data) => {
          if (alive && Array.isArray(data) && data.length)
            set((current) => (current.length ? current : data));
        })
        .catch(() => {});
    });
    observer.observe(el.current!);
    const ready = (e: Event) => {
      const detail = (e as CustomEvent<{ id: string; levels: number[] }>)
        .detail;
      if (detail.id === id) set(envelope(detail.levels, 96));
    };
    window.addEventListener(eventName, ready);
    return () => {
      alive = false;
      observer.disconnect();
      window.removeEventListener(eventName, ready);
    };
  }, [id]);
  return (
    <span className="previewWave" ref={el}>
      {levels.length ? <Wave compact levels={levels} /> : label}
    </span>
  );
}

export function RecordingWave({
  id,
  audio,
  position,
  idle,
  en,
  commit,
}: {
  id: string;
  audio: RecordingInfo;
  position: number;
  idle: boolean;
  en: boolean;
  commit: (ms: number) => void;
}) {
  const [levels, set] = useState<number[] | null>(null);
  const [draft, stage] = useState<number | null>(null);
  const dragging = useRef(false);
  const duration = Math.max(1, Math.floor(audio.samples / 16));
  const current = draft ?? Math.min(position, duration);
  const fraction = current / duration;
  useEffect(() => {
    let alive = true;
    if (!idle) return;
    void native<number[]>("recordingWaveform", { id })
      .then((data) => {
        if (!alive) return;
        if (Array.isArray(data) && data.length) {
          set(data);
          window.dispatchEvent(
            new CustomEvent(eventName, { detail: { id, levels: data } }),
          );
        } else set([]);
      })
      .catch(() => {
        if (alive) set([]);
      });
    return () => {
      alive = false;
      void native("closeWaveform").catch(() => {});
    };
  }, [id, idle]);
  const turns = audio.turns.filter(
    (t) => t.start < audio.samples && t.end > t.start,
  );
  return (
    <div className="wavePlayer">
      <div className="waveTrack">
        {levels?.length ? (
          <Wave levels={levels} position={fraction} />
        ) : (
          <div className="waveFallback">
            <i style={{ width: fraction * 100 + "%" }} />
          </div>
        )}
        {turns.length > 0 && (
          <div className="waveTurns" aria-hidden="true">
            {turns.map((t) => (
              <i
                key={t.n}
                style={{
                  left: (100 * t.start) / audio.samples + "%",
                  width:
                    (100 * (Math.min(audio.samples, t.end) - t.start)) /
                      audio.samples +
                    "%",
                }}
              />
            ))}
          </div>
        )}
        <i className="waveCursor" style={{ left: fraction * 100 + "%" }} />
        <input
          type="range"
          min={0}
          max={duration}
          step={1}
          disabled={!idle}
          value={Math.floor(current)}
          aria-label={en ? "Playback position" : "播放位置"}
          aria-valuetext={clockTime(current) + " / " + clockTime(duration)}
          onPointerDown={(e) => {
            dragging.current = true;
            e.currentTarget.setPointerCapture(e.pointerId);
            stage(Number(e.currentTarget.value));
          }}
          onChange={(e) => {
            const ms = Number(e.target.value);
            if (dragging.current) stage(ms);
            else commit(ms);
          }}
          onPointerUp={(e) => {
            if (dragging.current) commit(Number(e.currentTarget.value));
            dragging.current = false;
            stage(null);
          }}
          onLostPointerCapture={() => {
            dragging.current = false;
            stage(null);
          }}
          onPointerCancel={() => {
            dragging.current = false;
            stage(null);
          }}
          onKeyDown={(e) => {
            if (e.key === "ArrowLeft" || e.key === "ArrowRight") {
              e.preventDefault();
              commit(
                Math.max(
                  0,
                  Math.min(
                    duration,
                    current + (e.key === "ArrowLeft" ? -5000 : 5000),
                  ),
                ),
              );
            }
          }}
        />
      </div>
      <div className="waveTimes">
        <time>{clockTime(current)}</time>
        {!levels && idle ? (
          <span>{en ? "Loading waveform…" : "生成波形中…"}</span>
        ) : turns.length > 0 ? (
          <span className="turnKey">{en ? "Transcribed" : "有转写"}</span>
        ) : null}
        <time>{clockTime(duration)}</time>
      </div>
    </div>
  );
}
