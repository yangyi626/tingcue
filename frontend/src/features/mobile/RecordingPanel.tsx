import { useEffect, useState } from "react";
import { native } from "./bridge";

export interface RecordingInfo {
  status: string;
  samples: number;
  gaps?: { sample: number; reason: string }[];
  turns: { n: number; text: string; start: number; end: number }[];
}
export function clockTime(ms: number) {
  const s = Math.floor(ms / 1000);
  return Math.floor(s / 60) + ":" + String(s % 60).padStart(2, "0");
}
export function RecordingPanel({
  id,
  audio,
  en,
  idle,
  deleted,
  fail,
}: {
  id: string;
  audio: RecordingInfo;
  en: boolean;
  idle: boolean;
  deleted: () => void;
  fail: (s: string) => void;
}) {
  const [position, seek] = useState(0);
  const [playing, play] = useState(false);
  const [confirm, ask] = useState(false);
  const duration = audio.samples / 16;
  const available = audio.status !== "deleted";
  useEffect(
    () => () => {
      void native("stopRecordingPlayback").catch(() => {});
    },
    [id],
  );
  useEffect(() => {
    if (!playing) return;
    let active = true;
    const timer = window.setInterval(() => {
      void native<{ id: string | null; position: number }>("playbackState")
        .then((s) => {
          if (!active) return;
          if (s.id !== id) {
            play(false);
            seek(0);
          } else seek(Math.min(duration, s.position));
        })
        .catch(() => {
          if (active) play(false);
        });
    }, 350);
    return () => {
      active = false;
      clearInterval(timer);
    };
  }, [playing, id, duration]);
  async function start(ms: number) {
    try {
      const offset = Math.max(0, Math.floor(ms >= duration ? 0 : ms));
      await native("playRecording", { id, ms: offset });
      seek(offset);
      play(true);
    } catch (e) {
      fail((e as Error).message);
    }
  }
  async function pause() {
    try {
      const s = await native<{ position: number }>("playbackState");
      await native("stopRecordingPlayback");
      play(false);
      seek(Math.min(duration, s.position));
    } catch (e) {
      fail((e as Error).message);
    }
  }
  return (
    <section className="recordingPanel">
      {available && (
        <>
          <h3>{en ? "Recording" : "会议录音"}</h3>
          {audio.status === "interrupted" && (
            <p>
              {en
                ? "Audio may be missing. Saved duration "
                : "录音可能有缺失，已保存时长 "}
              {clockTime(duration)}
            </p>
          )}
          {audio.gaps?.map((gap) => (
            <p key={gap.sample + "-" + gap.reason}>
              {clockTime(gap.sample / 16)} ·{" "}
              {en
                ? "Microphone restarted. Check audio here."
                : "麦克风曾重启，请核对此处录音。"}
              {duration > 0 && (
                <button
                  type="button"
                  disabled={!idle}
                  onClick={() =>
                    void start(
                      Math.max(0, Math.min(gap.sample / 16, duration) - 3000),
                    )
                  }
                >
                  {en ? "Replay" : "回听附近"}
                </button>
              )}
            </p>
          ))}
          {duration > 0 && (
            <>
              <button
                type="button"
                disabled={!idle}
                onClick={() => void (playing ? pause() : start(position))}
              >
                {playing ? (en ? "Pause" : "暂停") : en ? "Play" : "播放"}
              </button>
              <span>
                {" "}
                {clockTime(position)} / {clockTime(duration)}
              </span>
              <input
                type="range"
                aria-label={en ? "Playback position" : "播放位置"}
                min={0}
                max={Math.floor(duration)}
                step={1}
                value={Math.floor(position)}
                disabled={!idle}
                onChange={(e) => {
                  const ms = Number(e.target.value);
                  if (playing) void start(ms);
                  else seek(ms);
                }}
              />
            </>
          )}
          <button
            type="button"
            onClick={async () => {
              if (!confirm) {
                ask(true);
                return;
              }
              try {
                await native("deleteRecording", { id });
                deleted();
              } catch (e) {
                fail((e as Error).message);
              }
            }}
          >
            {confirm
              ? en
                ? "Confirm audio deletion"
                : "确认仅删除录音"
              : en
                ? "Delete audio only"
                : "仅删除录音"}
          </button>
          {confirm && (
            <button onClick={() => ask(false)}>{en ? "Cancel" : "取消"}</button>
          )}
        </>
      )}
      <h3>{en ? "Transcript" : "逐句转写"}</h3>
      {audio.turns.map((t) => (
        <p key={t.n}>
          {t.start < audio.samples && (
            <button
              disabled={!idle}
              onClick={() => void start(Math.max(0, t.start / 16 - 300))}
            >
              {clockTime(t.start / 16)} ▶
            </button>
          )}{" "}
          {t.text}
        </p>
      ))}
    </section>
  );
}
