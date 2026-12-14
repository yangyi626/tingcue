import { useState } from "react";
import { clockTime as clock } from "./RecordingPanel";
import { native } from "./bridge";

interface Report {
  version: string;
  cloudCorrection: boolean;
  deepSeekVoice?: boolean;
  deadObjectRestarts: number;
  readErrorRestarts?: number;
  silenceRestarts: number;
  earlierTurnsOmitted: number;
  session: string;
  decoderGaps?: { offsetMs: number; durationMs: number }[];
  recoveries?: { offsetMs: number; reason: string }[];
  input: string;
  listening?: {
    speechMs: number;
    lastSpeechMs?: number;
    longestZeroMs: number;
  };
  recording: string;
  recordingMs: number;
  turns: Array<{
    turn: number;
    offsetMs: number;
    result: string;
    asr: string;
    draftChars: number;
    finalChars: number;
    output: string | null;
    reviewedNote?: boolean;
    retriedWait?: boolean;
    timings: { ttsStartMs?: number };
  }>;
}

const labels: Record<string, [string, string]> = {
  STARTING: ["等待麦克风输入", "Waiting for microphone"],
  NO_FRAMES: ["麦克风数据中断", "Microphone stalled"],
  ZERO: ["输入持续全零，请检查静音", "Silent input, check mute"],
  BEHIND: ["转写落后超过 2 秒", "Transcription over 2s behind"],
  SPEECH: ["检测到人声", "Speech detected"],
  LISTENING: ["等待人声", "Listening for speech"],
  TRANSCRIBING: ["DeepSeek 转写中", "Transcribing with DeepSeek"],
  ASR_FAILED: ["云端转写失败", "Cloud transcription failed"],
  SCREENING: ["正在判断", "Checking"],
  GENERATING: ["正在生成建议", "Generating cue"],
  SYNTHESIZING: ["正在合成语音", "Synthesizing"],
  PLAYING: ["播报中", "Playing"],
  PLAYED: ["播报完成", "Played"],
  NOTE: ["只记录，不播报", "Note only"],
  BACKGROUND: ["无关声音", "Background"],
  FILLER: ["语气词", "Filler"],
  NO_TEXT: ["未识别到文字", "No transcript"],
  DROP: ["未采纳", "Filtered out"],
  CONTINUED: ["分段，等下文", "Continued speech"],
  SCREEN_TIMEOUT: ["筛选超时", "Screening timed out"],
  ALL_ZERO: [
    "麦克风输入全为零，请检查静音和录音权限。",
    "All input samples were zero. Check mute and microphone permissions.",
  ],
  NO_SAMPLES: ["未收到麦克风采样。", "No microphone samples received."],
  OFF: ["未开启录音", "Audio saving off"],
  SAVED: ["录音已保存", "Recording saved"],
  INTERRUPTED: ["录音保存中断", "Recording interrupted"],
  WRITING: ["正在录音", "Recording in progress"],
  SCREEN_FAILED: ["筛选失败", "Screening failed"],
  WAIT: ["模型判断应等待", "Model chose to wait"],
  GENERATION_TIMEOUT: ["生成超时", "Generation timed out"],
  GENERATION_FAILED: ["生成失败", "Generation failed"],
  SYNTHESIS_FAILED: ["语音合成失败", "Synthesis failed"],
  PLAYBACK_FAILED: ["播放失败", "Playback failed"],
  REPLACED: ["被新一轮替代", "Superseded"],
  STOPPED: ["会话结束时中止", "Stopped at session end"],
  BLUETOOTH: ["蓝牙", "Bluetooth"],
  WIRED: ["有线", "Wired"],
  SPEAKER: ["扬声器", "Speaker"],
  OTHER: ["其他输出", "Other output"],
  UNKNOWN: ["输出未知", "Unknown output"],
  ENDED: ["正常结束", "Ended"],
  MIC_ERROR: ["麦克风异常", "Microphone error"],
  CAPTURE_OVERLOAD: ["转写积压", "Decoder backlog"],
  CAPTURE_ERROR: ["采集异常", "Capture failed"],
  FOCUS_LOST: ["音频被占用", "Audio focus lost"],
};

export function listeningLabel(
  key: string,
  l: (zh: string, en: string) => string,
) {
  return labels[key] ? l(...labels[key]) : key;
}

export function Diagnostics({
  l,
  fail,
}: {
  l: (zh: string, en: string) => string;
  fail: (error: string) => void;
}) {
  const [report, setReport] = useState<Report | null>();
  const [busy, setBusy] = useState(false);
  const label = (key: string) => listeningLabel(key, l);
  async function request(
    method: "diagnostics" | "exportDiagnostics" | "clearDiagnostics",
  ) {
    setBusy(true);
    try {
      const data = await native<Report | null>(method);
      if (method === "diagnostics") setReport(data);
      if (method === "clearDiagnostics") setReport(null);
    } catch {
      fail("operationFailed");
    } finally {
      setBusy(false);
    }
  }
  return (
    <section className="mobileCard diagnosticCard">
      <div className="cardHead">
        <h2>{l("会话诊断", "Session diagnostics")}</h2>
        <button
          type="button"
          className="keyButton"
          disabled={busy}
          onClick={() => void request("diagnostics")}
        >
          {l("查看上一场", "Review last session")}
        </button>
      </div>
      <small className="fieldHint">
        {l(
          "只在内存中保留上一场最近 120 个语段。开始新会话或应用进程退出后清空。不含原音、文字、资料或密钥。",
          "Keeps the last 120 segments in memory until a new session or process exit. No audio, transcript, documents or keys.",
        )}
      </small>
      {report === null && (
        <p role="status">{l("暂无诊断记录", "No diagnostics available")}</p>
      )}
      {report && (
        <>
          <p role="status">
            {report.deepSeekVoice && "DeepSeek · "}
            {label(report.session)} · {report.turns.length}{" "}
            {l("个语段", "segments")} · {l("麦克风重启", "Mic restarts")}{" "}
            {report.deadObjectRestarts +
              (report.readErrorRestarts ?? 0) +
              report.silenceRestarts}
          </p>
          <p>
            {label(report.recording)}
            {report.recordingMs > 0 &&
              " · " + (report.recordingMs / 1000).toFixed(1) + " s"}
          </p>
          {report.listening && (
            <p>
              {l("检测到人声", "Speech detected")}{" "}
              {(report.listening.speechMs / 1000).toFixed(1)} s
              {report.listening.lastSpeechMs != null && (
                <>
                  {" "}
                  · {l("最后人声", "Last speech")}{" "}
                  {clock(report.listening.lastSpeechMs)}
                </>
              )}
              {report.listening.longestZeroMs >= 3000 && (
                <>
                  {" "}
                  · {l("最长连续全零", "Longest silent input")}{" "}
                  {(report.listening.longestZeroMs / 1000).toFixed(1)} s
                </>
              )}
            </p>
          )}
          {(report.input === "ALL_ZERO" || report.input === "NO_SAMPLES") && (
            <p role="alert">{label(report.input)}</p>
          )}
          {report.recoveries?.map((r, i) => (
            <p key={"mic" + i}>
              {(r.offsetMs / 1000).toFixed(1)} s ·{" "}
              {r.reason === "READ_ERROR"
                ? l("读取失败后重启", "Reopened after a read error")
                : r.reason === "DEAD_OBJECT"
                  ? l("输入设备失效，已重新打开", "Input device reopened")
                  : l("持续数字静音后重启", "Restarted after digital silence")}
            </p>
          ))}
          {report.decoderGaps?.map((g, i) => (
            <p key={"gap" + i}>
              {(g.offsetMs / 1000).toFixed(1)} s ·{" "}
              {l("转写积压，跳过", "Decoder backlog, skipped")}{" "}
              {(g.durationMs / 1000).toFixed(2)} s
            </p>
          ))}
          <small className="fieldHint">
            {l(
              "起播时间取自手机播放器。耳机实际出声可能更晚。",
              "Timing uses the phone player. Earbud audio may arrive later.",
            )}
          </small>
          <ol className="diagnosticRows">
            {report.turns
              .slice()
              .reverse()
              .map((row) => (
                <li key={row.turn}>
                  <strong>
                    #{row.turn} {label(row.result)}
                  </strong>
                  <span>
                    {(row.offsetMs / 1000).toFixed(1)} s · {row.draftChars} →{" "}
                    {row.finalChars} {l("字符", "chars")}
                    {row.asr === "FALLBACK" &&
                      l(" · 校正回退", " · ASR fallback")}
                  </span>
                  {row.reviewedNote && (
                    <span>
                      {l(
                        "已复核是否需要回复",
                        "Rechecked speaking opportunity",
                      )}
                    </span>
                  )}
                  {row.retriedWait && (
                    <span>
                      {l(
                        "已按定稿重试建议",
                        "Retried cue with final transcript",
                      )}
                    </span>
                  )}
                  {row.timings.ttsStartMs != null && (
                    <span>
                      {l("播放器起播", "Player start")}{" "}
                      {(row.timings.ttsStartMs / 1000).toFixed(2)} s
                      {row.output && " · " + label(row.output)}
                    </span>
                  )}
                </li>
              ))}
          </ol>
          <details>
            <summary>{l("预览导出内容", "Preview JSON")}</summary>
            <pre>{JSON.stringify(report, null, 2)}</pre>
          </details>
          <div className="diagnosticActions">
            <button
              type="button"
              className="keyButton"
              disabled={busy}
              onClick={() => void request("exportDiagnostics")}
            >
              {l("保存诊断文件", "Save report")}
            </button>
            <button
              type="button"
              className="keyButton"
              disabled={busy}
              onClick={() => void request("clearDiagnostics")}
            >
              {l("清空诊断", "Clear diagnostics")}
            </button>
          </div>
        </>
      )}
    </section>
  );
}
