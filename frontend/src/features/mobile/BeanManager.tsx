// SPDX-License-Identifier: AGPL-3.0-only
import { useEffect, useState, useRef } from "react";
import { native, type MobileState } from "./bridge";
import { CheckHistory, type CheckReport } from "./QualityPanel";
import { Icon } from "./SoundArt";
import "./bean.css";

type Localize = (zh: string, en: string) => string;
type Status = {
  state: "idle" | "connecting" | "streaming" | "reconnecting";
  mode: "capture" | "mic" | "tone" | "";
  result: string;
  levels: number[];
  repair?: boolean;
  restored?: number;
  restoredSamples?: number;
  pending?: number;
  received: number;
  lost: number;
  rssi: number | null;
  retries: number;
  capability: number;
  history?: CheckReport[];
};
function useBean(active: boolean, paired = true, revision = 0) {
  const [info, set] = useState<Status>();
  useEffect(() => {
    let live = true;
    let timer: number | undefined;
    async function poll() {
      try {
        const value = await native<Status>("bean.status");
        if (live) set(value);
      } catch {
        if (live) set(undefined);
      }
      if (live && active) timer = window.setTimeout(poll, 250);
    }
    void poll();
    return () => {
      live = false;
      window.clearTimeout(timer);
    };
  }, [active, paired, revision]);
  return info;
}
function Meter({ info }: { info?: Status }) {
  const levels = info?.levels ?? [];
  return (
    <svg
      className="beanMeter"
      viewBox="0 0 288 54"
      preserveAspectRatio="none"
      aria-hidden="true"
    >
      {Array.from({ length: 48 }, (_, i) => {
        const height = Math.max(
          3,
          (levels[i + levels.length - 48] ?? 0) * 0.52,
        );
        return (
          <rect
            key={i}
            x={i * 6 + 1}
            y={27 - height / 2}
            width="3.5"
            height={height}
            rx="1.75"
            fill="currentColor"
            opacity={height <= 3 ? 0.32 : 1}
          />
        );
      })}
    </svg>
  );
}
function signal(st?: Status) {
  return st?.rssi != null ? st.rssi + " dBm" : "—";
}
function loss(st?: Status) {
  if (!st?.received) return "—";
  const rate = (st.lost * 100) / (st.received + st.lost);
  return rate > 0 && rate < 0.01 ? "<0.01%" : rate.toFixed(2) + "%";
}
function status(l: Localize, st?: Status) {
  if (st?.state === "reconnecting") return l("正在重连", "Reconnecting");
  if (st?.state === "connecting") return l("正在连接", "Connecting");
  if (st?.state !== "streaming") return l("已配对 · 待机", "Paired · Idle");
  if (st.mode === "tone") return l("正在自检", "Testing link");
  if (st.mode === "mic") return l("麦克风测试中", "Testing mic");
  if (st.repair && st.pending)
    return l("正在收音并补回缺帧", "Recording and recovering gaps");
  return l("正在收音", "Recording");
}
export function BeanLive({
  l,
  phase,
}: {
  l: Localize;
  phase: MobileState["phase"];
}) {
  const info = useBean(true);
  const st =
    info?.mode === "capture" && info.state !== "idle" ? info : undefined;
  const retry = st?.state === "reconnecting";
  return (
    <div className={"beanLive" + (retry ? " retry" : "")}>
      <div role="status">
        <Icon name="audio" size={16} />
        {l("蓝牙录音豆", "TingCue Bean")} ·{" "}
        {phase === "ending"
          ? l("结束中", "Finishing")
          : st
            ? status(l, st)
            : l("连接中", "Connecting")}
      </div>
      {retry ? (
        <small>
          {st?.repair
            ? l(
                "正在重连。录音豆可能继续收音最多 4 秒，超出缓存的声音无法补回。",
                "Reconnecting. The mic may stay on for up to 4 seconds. Older audio may be lost.",
              )
            : l(
                "收音已暂停，断线期间的声音无法补回。",
                "Audio is paused. Sound during the gap is lost.",
              )}
        </small>
      ) : (
        st?.state === "streaming" && (
          <>
            <Meter info={st} />
            <small>
              {signal(st)} · {l("丢包", "Loss")} {loss(st)}
              {st.repair &&
                l(" · 已补回 ", " · Recovered ") +
                  (
                    (st.restoredSamples ?? (st.restored ?? 0) * 320) / 16000
                  ).toFixed(2) +
                  " s"}
              {st.retries > 0 && l(" · 已重连", " · Reconnected")}
            </small>
          </>
        )
      )}
    </div>
  );
}

export function BeanManager({
  s,
  l,
  feedback,
}: {
  s: MobileState;
  l: Localize;
  feedback: string;
}) {
  const busy = !!s.testingBean;
  const [revision, refresh] = useState(0);
  const info = useBean(busy || !!s.usingBean, !!s.beanPaired, revision);
  const locked = s.phase !== "idle" || busy;
  const [error, setError] = useState(false);
  const [pending, setPending] = useState(false);
  const requested = useRef(false);
  useEffect(
    () => () => {
      if (requested.current) void native("bean.cancel").catch(() => {});
    },
    [],
  );
  async function send(method: string, args?: Record<string, unknown>) {
    setPending(true);
    setError(false);
    if (method === "bean.mic" || method === "testBean")
      requested.current = true;
    try {
      await native(method, args);
    } catch {
      setError(true);
    } finally {
      setPending(false);
    }
  }
  const paired = s.beanPaired;
  const stats = paired ? info : undefined;
  const active = stats && stats.state !== "idle";
  const recent = !!stats?.received && !active;
  const mic = stats?.mode === "mic";
  const reconnect = stats?.state === "reconnecting";
  const current = recent
    ? stats.mode === "tone"
      ? l("上次连接自检", "Last link test")
      : mic
        ? l("上次麦克风测试", "Last mic test")
        : l("上次收音", "Last recording")
    : stats?.mode === "tone"
      ? l("测试音", "Test signal")
      : active
        ? l("实时音量", "Live level")
        : l("等待连接", "Waiting for connection");
  return (
    <div className="beanManager">
      <div className="beanHero">
        <div className="beanIdentity">
          <span className="beanBadge">
            <Icon name="audio" size={27} />
          </span>
          <div>
            <strong>TingCue Bean</strong>
            <div role="status" className={active ? "active" : ""}>
              {!paired
                ? l("尚未配对", "Not paired")
                : busy && !active
                  ? l("准备测试", "Preparing test")
                  : status(l, stats)}
            </div>
          </div>
        </div>
        {paired && (
          <>
            <div className="beanCaption">
              {current}
              <span>
                {stats?.capability === 1
                  ? "16 kHz · " + l("单声道", "Mono")
                  : stats?.capability === 0
                    ? l("仅测试音", "Tone only")
                    : "BLE"}
              </span>
            </div>
            <Meter info={stats} />
            <div className="beanNumbers">
              {[
                [l("蓝牙信号", "Signal"), signal(stats)],
                [l("丢包率", "Packet loss"), loss(stats)],
                [l("收到帧数", "Frames"), stats?.received || "—"],
              ].map(([label, value]) => (
                <div key={label}>
                  {label}
                  <b>{value}</b>
                </div>
              ))}
            </div>
          </>
        )}
      </div>
      {!paired ? (
        <p>
          {l(
            "输入这枚录音豆的配对码，随后可测试蓝牙连接和收音。",
            "Enter your Bean pairing code to test its link and microphone.",
          )}
        </p>
      ) : (
        <>
          {reconnect ? (
            <p role="status">
              {stats?.repair
                ? l(
                    "正在重连，断线后最多继续收音 4 秒。",
                    "Reconnecting. The mic may stay on for up to 4 seconds.",
                  )
                : l(
                    "正在尝试恢复连接。断线期间的声音无法补回。",
                    "Trying to restore the link. Audio during the gap is lost.",
                  )}
            </p>
          ) : (
            !!stats?.retries && (
              <p>
                {l("重连尝试", "Reconnect attempts")} · {stats.retries}
              </p>
            )
          )}
          {busy ? (
            <button
              className="beanMain"
              disabled={pending}
              onClick={() => void send("bean.cancel")}
            >
              {l("停止测试", "Stop test")}
            </button>
          ) : (
            <div className="beanChecks">
              <button
                disabled={locked || pending}
                onClick={() => void send("testBean")}
              >
                <Icon name="audio" size={17} />
                {l("连接自检", "Test link")}
              </button>
              <button
                disabled={locked || pending}
                onClick={() => void send("bean.mic")}
              >
                <Icon name="mic" size={17} />
                {l("麦克风测试", "Test mic")}
              </button>
            </div>
          )}
          <p>
            {busy
              ? s.testingMic
                ? l(
                    "绿灯亮后请说话。只保留本机统计，不保存或上传音频。",
                    "Speak after the green light. Local stats only. No audio saved or uploaded.",
                  )
                : l(
                    "正在传输测试音，麦克风保持关闭。",
                    "Sending a test tone with the mic off.",
                  )
              : l(
                  "自检只传测试音。麦克风测试会收音约 6 秒，仅保留最近 10 次测试统计，不保存或上传音频。",
                  "Link test uses a tone. Mic test measures about six seconds of audio locally. Only the last 10 test summaries are kept. No audio saved or uploaded.",
                )}
          </p>
          {!busy && feedback && (
            <div className="beanFeedback" role="status">
              {feedback}
            </div>
          )}
          {!!stats?.history?.length && !active && (
            <CheckHistory
              items={stats.history}
              l={l}
              locked={locked || pending}
              clear={async () => {
                await send("bean.clearHistory");
                refresh((n) => n + 1);
              }}
            />
          )}
          <div className="beanSettings">
            <button
              role="switch"
              aria-checked={!!s.beanReconnect}
              disabled={locked || pending}
              onClick={() =>
                void send("bean.reconnect", { enabled: !s.beanReconnect })
              }
            >
              {l("断线自动重连", "Auto reconnect")}
              <span />
            </button>
            <p>
              {s.beanReconnect
                ? l(
                    "收音中断后，15 秒内尝试恢复，本场最多重试 3 次。断线期间不切换到手机。",
                    "Retry for up to 15 seconds, at most three attempts per session. Never use the phone mic.",
                  )
                : l(
                    "断开连接后结束会话，保留已录制部分。",
                    "End the session on disconnect and keep recorded audio.",
                  )}
            </p>
          </div>
        </>
      )}
      <button
        className={paired ? "beanManage" : "beanMain"}
        disabled={locked || pending}
        onClick={() => void send("beanKey")}
      >
        {paired
          ? l("管理配对码与解除配对", "Manage code or forget Bean")
          : l("输入录音豆配对码", "Enter pairing code")}
        <Icon name="right" size={15} />
      </button>
      {error && (
        <p role="alert">
          {l(
            "操作失败，请在会话结束后重试。",
            "Unable to proceed. Retry after your session.",
          )}
        </p>
      )}
    </div>
  );
}
