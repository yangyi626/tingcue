// SPDX-License-Identifier: AGPL-3.0-only
import { useState } from "react";
import type { RecordingInfo } from "./RecordingPanel";
import { clockTime } from "./RecordingWave";
import { ConfirmAction } from "./Sheet";
import "./quality.css";

type L = (zh: string, en: string) => string;
type Link = {
  received: number;
  lost: number;
  rssi: number | null;
  weakest: number | null;
  retries: number;
  outages: number;
  repair?: boolean;
  remaining?: number;
  restored?: number;
  restoredSamples?: number;
  repairCount?: number;
  spans?: { sample: number; end: number }[];
  unknownTail?: boolean;
  longestMs: number;
  gapCount: number;
  gaps: { sample: number; kind: "loss" | "outage"; ms: number | null }[];
};
export type Quality = {
  samples: number;
  rms: number | null;
  floor: number | null;
  quiet: number;
  clipped: number;
  link?: Link;
};
export type CheckReport = {
  time: number;
  mode: "tone" | "mic";
  result: "ok" | "quiet" | "gap" | "failed";
  link: Link;
  audio?: Quality | null;
};
const pct = (n: number, total: number) =>
  total === 0
    ? "—"
    : n > 0 && n * 10000 < total
      ? "<0.01%"
      : ((n * 100) / total).toFixed(2) + "%";
const db = (n?: number | null, unit = "dBFS") =>
  n == null ? "—" : n + " " + unit;

function recoveredDuration(samples: number) {
  if (samples > 0 && samples < 160) return "<0.01 s";
  return (samples / 16000).toFixed(2) + " s";
}

function Metrics({
  audio,
  link,
  l,
}: {
  audio?: Quality | null;
  link?: Link;
  l: L;
}) {
  const rows: [string, string | number][] = [];
  if (audio?.samples)
    rows.push(
      [l("平均音量", "RMS level"), db(audio.rms)],
      [l("估计底噪", "Est. floor"), db(audio.floor)],
      [l("近静音占比", "Quiet time"), pct(audio.quiet, audio.samples)],
      [l("疑似削波", "Near clipping"), pct(audio.clipped, audio.samples)],
    );
  if (link) {
    rows.push(
      [l("平均信号", "Avg. signal"), db(link.rssi, "dBm")],
      [l("最弱信号", "Weakest"), db(link.weakest, "dBm")],
      [l("收到帧数", "Frames"), link.received],
      [
        link.repair
          ? l("补传前缺帧率", "Initial loss")
          : l("丢包率", "Packet loss"),
        pct(link.lost, link.received + link.lost),
      ],
    );
    if (audio?.link)
      rows.push(
        [l("断线次数", "Disconnects"), link.outages],
        [l("重连尝试", "Retry attempts"), link.retries],
        [
          link.repair
            ? l("仍缺失", "Unrecovered")
            : l("已知丢帧时长", "Known packet gaps"),
          (link.repair ? (link.remaining ?? 0) : link.lost) * 20 + " ms",
        ],
        [
          l("最长恢复间隔", "Longest recovery"),
          link.longestMs ? (link.longestMs / 1000).toFixed(2) + " s" : "—",
        ],
      );
  }
  if (link?.repair)
    rows.push([
      l("成功补回", "Recovered"),
      recoveredDuration(link.restoredSamples ?? (link.restored ?? 0) * 320),
    ]);
  return (
    <>
      <dl>
        {rows.map(([name, value]) => (
          <div key={name}>
            <dt>{name}</dt>
            <dd>{value}</dd>
          </div>
        ))}
      </dl>
      {!!audio?.samples && (
        <small>
          {l(
            "底噪用音量的第 10 百分位估算，持续讲话时可能偏高。约 −55 dBFS 以下记为近静音。",
            "Noise estimate uses the 10th percentile and may include speech. Quiet threshold is about −55 dBFS.",
          )}
        </small>
      )}
      {link?.repair ? (
        <small>
          {l(
            "补传前缺帧率含断线期间检测到的缺帧，未确认的尾部不计入时长。",
            "Initial loss includes known gaps during disconnects. Unconfirmed tails have no estimated length.",
          )}
        </small>
      ) : (
        link && (
          <small>
            {l(
              "丢包率只统计帧序号缺口，不含断线时间。",
              "Loss counts sequence gaps only, excluding time offline.",
            )}
          </small>
        )
      )}
    </>
  );
}

export function QualityPanel({
  audio,
  l,
  play,
  idle,
}: {
  audio: RecordingInfo;
  l: L;
  play: (ms: number) => void;
  idle: boolean;
}) {
  const q = audio.quality;
  if (!q || q.samples !== audio.samples) return null;
  const link = q.link;
  const issues = (link?.gaps || []).map((g) => ({
    recovered: false,
    sample: g.sample,
    text:
      g.kind === "loss"
        ? l("丢帧", "Lost frames") + " · " + g.ms + " ms"
        : g.ms == null
          ? link?.unknownTail
            ? l("尾部未确认", "Tail unconfirmed")
            : l("断线后未恢复", "Link not restored")
          : l("断线，收帧间隔", "Link interrupted, frame interval") +
            " " +
            (g.ms / 1000).toFixed(2) +
            " s",
  }));
  // The bounded event list may have filled before the terminal gap.
  if (
    link?.unknownTail &&
    !link.gaps.some((g) => g.kind === "outage" && g.ms == null)
  ) {
    issues.push({
      recovered: false,
      sample: q.samples,
      text: l("尾部未确认", "Tail unconfirmed"),
    });
  }
  const seen = new Set(issues.map((i) => i.sample));
  for (const g of audio.gaps || []) {
    if (g.reason === "NO_FRAMES" && seen.has(g.sample)) continue;
    const caption =
      g.reason === "FAINT"
        ? l("声音很轻", "Very low input")
        : g.reason === "DIGITAL_SILENCE"
          ? l("静音", "Silence")
          : l("收音中断", "Input interrupted");
    issues.push({
      recovered: false,
      sample: g.sample,
      text: caption + (g.end ? " · " + clockTime((g.end - g.sample) / 16) : ""),
    });
  }
  for (const span of link?.spans ?? []) {
    issues.push({
      recovered: true,
      sample: span.sample,
      text:
        l("已补回", "Recovered") +
        " · " +
        recoveredDuration(span.end - span.sample),
    });
  }
  issues.sort((a, b) => a.sample - b.sample);
  const visible = issues.slice(0, 128);
  if (link?.unknownTail && issues.length > 128) {
    const tail = issues.find((i) => !i.recovered && i.sample === q.samples);
    if (tail && !visible.includes(tail)) visible[127] = tail;
  }
  const caution = issues.length || audio.status === "interrupted";
  const hint = link?.repair
    ? link.unknownTail
      ? l("尾部未确认，请回听核对", "Recording tail unconfirmed. Review audio")
      : l("补回 ", "Recovered ") +
        recoveredDuration(link.restoredSamples ?? (link.restored ?? 0) * 320) +
        " · " +
        l("仍缺失 ", "Missing ") +
        (link.remaining ?? 0) * 20 +
        " ms"
    : caution
      ? link?.outages || link?.lost
        ? l(
            `断线 ${link.outages} 次 · 丢帧 ${link.lost} 个 · 点开回听`,
            `${link.outages} disconnects · ${link.lost} lost frames · Review`,
          )
        : l("有中断或低音量，请回听核对", "Review gaps or quiet passages")
      : q.clipped > q.samples * 0.001
        ? l("可能失真，请稍远离声源", "Possible clipping. Move the mic away")
        : q.quiet > q.samples * 0.8
          ? l("声音偏轻，请靠近声源", "Low level. Move the mic closer")
          : l("查看音量与收音统计", "View capture statistics");
  return (
    <details className="qualityBox">
      <summary>
        <strong>{l("录音质量", "Recording quality")}</strong>
        <span>{hint}</span>
      </summary>
      {!!issues.length && (
        <>
          <div className="qualityTrack" aria-hidden="true">
            {visible.map((i, k) => (
              <i
                key={k}
                data-restored={i.recovered}
                style={{
                  left:
                    Math.min(99.5, (i.sample * 100) / Math.max(1, q.samples)) +
                    "%",
                }}
              />
            ))}
          </div>
          <small>
            {l(
              "按已保存的录音定位，点一下从前 3 秒回听。",
              "Positions refer to saved audio. Tap to replay from 3 s earlier.",
            )}
          </small>
          <div className="qualityEvents">
            {visible.map((i, k) => (
              <button
                key={k}
                disabled={!idle || !q.samples}
                onClick={() =>
                  play(Math.max(0, Math.min(i.sample, q.samples) / 16 - 3000))
                }
              >
                <b>{clockTime(i.sample / 16)}</b>
                <span>{i.text}</span>
                {l("回听", "Replay")}
              </button>
            ))}
          </div>
          {(issues.length > 128 ||
            (link?.gapCount ?? 0) > 128 ||
            (link?.repairCount ?? 0) > 128) && (
            <small>
              {l(
                "最多展示 128 个标记，汇总覆盖整场。",
                "Showing up to 128 events. Totals cover the session.",
              )}
            </small>
          )}
        </>
      )}
      <Metrics l={l} audio={q} link={link} />
    </details>
  );
}

export function CheckHistory({
  items,
  l,
  clear,
  locked,
}: {
  items: CheckReport[];
  l: L;
  clear: () => Promise<void>;
  locked: boolean;
}) {
  const [selected, select] = useState(0);
  const item = items[selected] ?? items[0];
  if (!item) return null;
  const name = (i: CheckReport) =>
    i.mode === "mic" ? l("麦克风", "Mic") : l("连接", "Link");
  const labels = {
    ok: l("通过", "Passed"),
    failed: l("失败", "Failed"),
    quiet: l("音量低", "Quiet"),
    gap: l("不稳定", "Unstable"),
  };
  const time = (i: CheckReport) =>
    new Date(i.time).toLocaleString(undefined, {
      month: "2-digit",
      day: "2-digit",
      hour: "2-digit",
      minute: "2-digit",
      hour12: false,
    });
  return (
    <details className="qualityBox">
      <summary>
        <strong>
          {l("测试记录", "Test history")} · {items.length}
        </strong>
        <span>
          {name(items[0])} · {labels[items[0].result]} · {time(items[0])}
        </span>
      </summary>
      <div className="qualityEvents">
        {items.map((i, k) => (
          <button key={k} aria-pressed={i === item} onClick={() => select(k)}>
            <b>{name(i)}</b>
            <span>{time(i)}</span>
            {labels[i.result]}
          </button>
        ))}
      </div>
      <Metrics audio={item.audio} link={item.link} l={l} />
      <small>
        {l(
          "仅本机保留最近 10 次测试统计，不保存测试音频。",
          "Last 10 checks on this phone only. Test audio is never saved.",
        )}
      </small>
      {!locked && (
        <ConfirmAction
          className="qualityClear"
          l={l}
          label={l("清空测试记录", "Clear test history")}
          title={l("清空测试记录？", "Clear test history?")}
          hint={l(
            "已保存的会议录音和质量报告会保留。",
            "Meeting recordings and quality reports will stay.",
          )}
          confirm={l("确认清空", "Clear history")}
          onConfirm={clear}
        />
      )}
    </details>
  );
}
