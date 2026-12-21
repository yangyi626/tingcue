export { clockTime } from "./RecordingWave";
import { RecordingWave, clockTime } from "./RecordingWave";
import { QualityPanel, type Quality } from "./QualityPanel";
import { Icon } from "./SoundArt";
import { ConfirmAction } from "./Sheet";
import { useEffect, useState, useImperativeHandle, type Ref } from "react";
import { native } from "./bridge";

export interface RecordingInfo {
  source?: "bean" | "phone" | null;
  status: string;
  samples: number;
  quality?: Quality | null;
  gaps?: { sample: number; end?: number; reason: string }[];
  turns: { n: number; text: string; start: number; end: number }[];
}
export function RecordingPanel({
  ref,
  id,
  audio,
  autoPlay,
  startMs = 0,
  en,
  idle,
  deleted,
  fail,
}: {
  ref?: Ref<{ playAt: (ms: number) => void }>;
  id: string;
  audio: RecordingInfo;
  autoPlay?: boolean;
  startMs?: number;
  en: boolean;
  idle: boolean;
  deleted: () => void;
  fail: (s: string) => void;
}) {
  const [position, seek] = useState(0);
  const [playing, play] = useState(false);
  const l = (zh: string, english: string) => (en ? english : zh);
  const duration = audio.samples / 16;
  const available = audio.status !== "deleted";
  useEffect(() => {
    let cancelled = false;
    if (autoPlay && idle && available && duration > 0) {
      void native("playRecording", { id, ms: startMs })
        .then(() => {
          if (!cancelled) {
            seek(startMs);
            play(true);
          }
        })
        .catch((e: Error) => {
          if (!cancelled) fail(e.message);
        });
    }
    return () => {
      cancelled = true;
      void native("stopRecordingPlayback").catch(() => {});
    };
  }, [autoPlay, startMs, id, available, duration, fail, idle]);
  useEffect(() => {
    if (!playing) return;
    let active = true;
    const timer = window.setInterval(() => {
      void native<{ id: string | null; position: number }>("playbackState")
        .then((s) => {
          if (!active) return;
          if (!s || s.id !== id) {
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
  useImperativeHandle(ref, () => ({
    playAt: (ms: number) => {
      if (idle && available) void start(ms);
    },
  }));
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
          <h3 className="detailTitle">
            <Icon name="session" size={17} />
            {en ? "Recording" : "会议录音"}
          </h3>
          {audio.source && (
            <small className="beanSource">
              {l("收音设备", "Recorded with")} ·{" "}
              {audio.source === "bean"
                ? l("蓝牙录音豆", "TingCue Bean")
                : l("手机麦克风", "Phone mic")}
            </small>
          )}
          {audio.status === "interrupted" && (
            <p>
              {en
                ? "Audio may be missing. Saved duration "
                : "录音可能有缺失，已保存时长 "}
              {clockTime(duration)}
            </p>
          )}
          {audio.quality?.samples !== audio.samples &&
            audio.gaps?.map((gap) => (
              <p key={gap.sample + "-" + gap.reason}>
                {clockTime(gap.sample / 16)}
                {gap.end != null && gap.end > gap.sample
                  ? "–" + clockTime(gap.end / 16)
                  : ""}{" "}
                ·{" "}
                {gap.reason === "NO_FRAMES"
                  ? en
                    ? "The microphone disconnected. Part of the recording may be missing."
                    : "麦克风中断，这段录音可能不完整。"
                  : gap.reason === "FAINT"
                    ? en
                      ? "Very low input. Check nearby audio."
                      : "录音接近静音，请核对附近声音。"
                    : gap.reason === "DIGITAL_SILENCE"
                      ? en
                        ? "This part is silent. Play it back to check."
                        : "这段录音没有声音，请回听核对。"
                      : en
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
            <div className="recordControls">
              <button
                type="button"
                className="playSound"
                aria-label={playing ? l("暂停", "Pause") : l("播放", "Play")}
                disabled={!idle}
                onClick={() => void (playing ? pause() : start(position))}
              >
                <Icon name={playing ? "pause" : "play"} size={19} />
              </button>
              <RecordingWave
                id={id}
                audio={audio}
                position={position}
                idle={idle}
                en={en}
                commit={(ms) => {
                  const target = Math.min(
                    ms,
                    Math.max(0, Math.floor(duration) - 1),
                  );
                  if (playing) void start(target);
                  else seek(target);
                }}
              />
            </div>
          )}
          <QualityPanel
            audio={audio}
            l={l}
            idle={idle}
            play={(ms) => void start(ms)}
          />
          <ConfirmAction
            className="removeAudio"
            l={l}
            label={l("仅删除录音", "Delete audio only")}
            title={l("仅删除这段录音？", "Delete this recording?")}
            hint={l(
              "录音与未确认的整理草稿将永久删除，已保存的转写和笔记会保留。",
              "Audio and unconfirmed recording drafts will be removed. Saved transcripts and notes stay.",
            )}
            confirm={l("确认仅删除录音", "Confirm audio deletion")}
            onConfirm={async () => {
              try {
                await native("deleteRecording", { id });
                deleted();
              } catch (e) {
                fail((e as Error).message);
              }
            }}
          />
        </>
      )}
      {!!audio.turns.length && (
        <details className="timedLines">
          <summary>
            {en ? "Transcript" : "逐句转写"} · {audio.turns.length}
          </summary>
          {audio.turns.map((t) => (
            <p
              key={t.n}
              data-current={
                playing && position >= t.start / 16 && position < t.end / 16
              }
            >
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
        </details>
      )}
    </section>
  );
}
