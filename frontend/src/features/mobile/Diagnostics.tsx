import { ConfirmAction, Picker } from "./Sheet";
import { useEffect, useState } from "react";
import { PlayerBaseline, type Baseline } from "./PlayerBaseline";
import { clockTime as clock } from "./RecordingPanel";
import { native } from "./bridge";

interface DiagnosticSession {
  batch: string;
  ended: number;
}

const retentionMs = 7 * 24 * 60 * 60 * 1000;

interface Report {
  batch?: string;
  playerBaseline?: Baseline;
  version: string;
  cloudCorrection: boolean;
  deepSeekVoice?: boolean;
  deadObjectRestarts: number;
  readErrorRestarts?: number;
  stallRestarts?: number;
  silenceRestarts: number;
  earlierTurnsOmitted: number;
  session: string;
  connectionWarmup?: "IDLE" | "READY" | "FAILED" | "CANCELLED" | null;
  warmupMs?: number;
  quoteStatus?: string;
  quoteMs?: number;
  quoteFirstMs?: number | null;
  quoteStarted?: number;
  quoteRequested?: number;
  quoteReady?: number;
  decoderGaps?: { offsetMs: number; durationMs: number }[];
  recoveries?: {
    offsetMs: number;
    reason: string;
    zeroStartMs?: number;
    signalWaitMs?: number | null;
  }[];
  input: string;
  listening?: {
    speechMs: number;
    lastSpeechMs?: number;
    firstFrameMs?: number;
    firstSignalMs?: number | null;
    firstLevelMs?: number | null;
    startupClock?: "MOVING" | "UNAVAILABLE" | "STALLED" | "INCONSISTENT" | null;
    beforeRestartSamples?: number | null;
    ignoredFaintTurns?: number;
    faintPolicy?:
      "SILENCED" | "MUTED" | "ACTIVE" | "NO_CONFIG" | "UNKNOWN" | null;
    longestFaintMs?: number;
    longestFaintStartMs?: number;
    longestZeroMs: number;
    longestZeroStartMs?: number;
    endingZeroMs?: number;
    longestReadWaitMs?: number;
    readWaitOffsetMs?: number;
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
    uploadMs?: number;
    profileCount?: number;
    overlapDetected?: boolean;
    overlapSessionOnly?: boolean;
    overlapUnavailable?: boolean;
    overlapPermille?: number;
    overlapWorkMs?: number;
    denoiseUsed?: boolean;
    denoiseWorkMs?: number;
    denoiseFinishMs?: number;
    profileUnavailable?: boolean;
    discardedAsr?: number;
    sparseTailSamples?: number;
    discardReason?: "SPEECH" | "SIGNAL_CHANGE" | "CUT";
    amountUncertain?: boolean;
    reviewedNote?: boolean;
    retriedWait?: boolean;
    timings: Partial<Record<string, number>>;
    requests?: Record<string, number>;
    transport?: Record<
      string,
      {
        connectAttempted?: boolean;
        acquireMs?: number;
        writeMs?: number;
        waitMs?: number;
        bodyAttempts?: number;
        sentAudioMs?: number;
        reportedAudioMs?: number;
      }
    >;
    failures?: Record<string, string>;
  }>;
}

const labels: Record<string, [string, string]> = {
  STARTING: ["等待麦克风输入", "Waiting for microphone"],
  NO_FRAMES: ["麦克风数据中断", "Microphone stalled"],
  FAINT: ["输入接近静音，仍在聆听", "Very low input, still listening"],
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
  ALREADY_PLAYING: ["上一条正在播报相同内容", "Same reply already playing"],
  PLAYED: ["播报完成", "Played"],
  NOTE: ["只记录，不播报", "Note only"],
  PARTIAL: [
    "疑似缺字，未播报或写入笔记",
    "Possibly incomplete, excluded from cues and notes",
  ],
  BACKGROUND: ["无关声音", "Background"],
  FILLER: ["语气词", "Filler"],
  NO_TEXT: ["未识别到文字", "No transcript"],
  DROP: ["未采纳", "Filtered out"],
  CONTINUED: ["分段，等下文", "Continued speech"],
  SCREEN_TIMEOUT: ["筛选超时", "Screening timed out"],
  FAINT_ONLY: [
    "整场只收到极弱信号，可能没有录到说话声。请检查麦克风和录音权限。",
    "Only very low input was received throughout. Speech may be missing. Check the microphone and recording permission.",
  ],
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
  UNSUPPORTED: [
    "数字或联系人缺少依据，已拦截",
    "Unverified figure or contact withheld",
  ],
  GENERATION_FAILED: ["生成失败", "Generation failed"],
  SYNTHESIS_FAILED: ["语音合成失败", "Synthesis failed"],
  PLAYBACK_FAILED: ["播放失败", "Playback failed"],
  EXPIRED: ["回答已过时，取消播报", "Expired before playback"],
  YIELDED: ["检测到持续发言，已停止提示", "Stopped for continued speech"],
  REPLACED: ["被新一轮替代", "Superseded"],
  STOPPED: ["会话结束时中止", "Stopped at session end"],
  BLUETOOTH: ["蓝牙", "Bluetooth"],
  WIRED: ["有线", "Wired"],
  SPEAKER: ["扬声器", "Speaker"],
  OTHER: ["其他输出", "Other output"],
  UNKNOWN: ["输出未知", "Unknown output"],
  ENDED: ["正常结束", "Ended"],
  MIC_STALLED: [
    "麦克风持续无数据，会话已结束",
    "Microphone stalled. Session ended.",
  ],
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

function TurnDetails({
  row,
  l,
}: {
  row: Report["turns"][number];
  l: (zh: string, en: string) => string;
}) {
  if (!row.requests) return null;
  const t = row.timings;
  const steps: [string, number | undefined, number | undefined][] = [
    [l("断句确认", "End detection"), 0, t.confirmedMs],
    [
      l("提前启动转写", "ASR head start"),
      row.discardedAsr || t.earlyAsrFailedMs != null ? undefined : t.earlyAsrMs,
      t.confirmedMs,
    ],
    [l("金额复核", "Amount verification"), t.verifyStartMs, t.verifyDoneMs],
    [l("转写排队", "ASR queue"), t.asrQueuedMs, t.asrStartMs],
    [
      l("语音转写", "Transcription"),
      t.asrStartMs,
      t.asrDoneMs ?? t.asrFailedMs,
    ],
    [l("筛选排队", "Screening queue"), t.screenQueuedMs, t.screenWorkerMs],
    [l("旁聊核对", "Side speech check"), t.isolateStartMs, t.isolateDoneMs],
    [
      l("筛选及复核", "Screening and review"),
      t.screenStartMs,
      t.decisionReadyMs,
    ],
    [l("归档等待", "Archive queue"), t.screenedMs, t.archiveQueuedMs],
    [l("建议排队", "Cue queue"), t.cueQueuedMs, t.retrievalStartMs],
    [l("资料检索", "Retrieval"), t.retrievalStartMs, t.retrievedMs],
    [l("生成首字", "First token"), t.cueStartMs, t.firstTextMs],
    [
      l("首字到首句", "First token to sentence"),
      t.firstTextMs,
      t.sentenceReadyMs,
    ],
    [
      l("首句等待批准", "Sentence awaiting approval"),
      t.sentenceReadyMs,
      t.approvedMs,
    ],
    [l("合成排队", "TTS queue"), t.ttsSubmitMs, t.ttsRequestMs],
    [l("语音首包", "First voice packet"), t.ttsRequestMs, t.ttsFirstPacketMs],
    [l("首包到人声", "Packet to speech"), t.ttsFirstPacketMs, t.audioReadyMs],
    [l("写入播放器", "First player write"), t.audioReadyMs, t.ttsFirstWriteMs],
    t.ttsFirstWriteMs == null
      ? [l("播放器启动", "Player startup"), t.audioReadyMs, t.ttsStartMs]
      : [
          l("写入后等待起播", "Write to playback"),
          t.ttsFirstWriteMs,
          t.ttsStartMs ?? t.ttsStartExpiredMs,
        ],
  ];
  const names: Record<string, string> = {
    earlyAsr: l("提前转写", "Early ASR"),
    asr: l("转写", "ASR"),
    verify: l("金额复核", "Amount verification"),
    isolate: l("旁聊核对", "Side speech check"),
    screen: l("筛选", "Screening"),
    review: l("复核", "Review"),
    cue: l("建议", "Cue"),
    tts: l("合成", "TTS"),
    playback: l("播放", "Playback"),
  };
  const reasons: Record<string, string> = {
    NETWORK: l("网络异常", "Network error"),
    TIMEOUT: l("超时", "Timeout"),
    QUEUE_FULL: l("队列已满", "Queue full"),
    AUTH: l("鉴权失败", "Authentication failed"),
    BALANCE: l("余额不足", "Insufficient balance"),
    RATE_LIMIT: l("请求限流", "Rate limited"),
    DEVICE: l("音频设备异常", "Audio device error"),
    AUDIO_LENGTH: l(
      "转写服务返回的音频时长异常",
      "Unexpected audio duration from ASR",
    ),
    INCOMPLETE: l("响应中断", "Incomplete response"),
    PROVIDER: l("服务响应异常", "Service error"),
  };
  return (
    <details>
      <summary>
        {l("分段耗时", "Stage timings")} · {l("请求次数", "Requests")}{" "}
        {Object.values(row.requests).reduce((n, v) => n + v, 0)}
      </summary>
      {t.asrReconnectMs != null && (
        <div>
          {l(
            "发送语音前连接中断，已重试一次",
            "Connection interrupted before upload. Retried once.",
          )}
        </div>
      )}
      {t.jointDecisionMs != null && (
        <div>
          {l("同一次请求完成判断和作答", "One request for screening and reply")}
        </div>
      )}
      {t.scopeConflictMs != null && (
        <div>
          {l(
            "项目名称相近，已排除旧项目资料",
            "Similar project name. Prior context excluded.",
          )}
        </div>
      )}
      {t.calendarSourceMs != null && (
        <div>
          {l(
            "已按明确改期记录排除旧日程",
            "Earlier schedule excluded using an explicit date change",
          )}
        </div>
      )}
      {t.calendarRepairMs != null && (
        <div>
          {l(
            "已根据改期原文更正答句日期",
            "Reply date corrected from the rescheduling notice",
          )}
        </div>
      )}
      {t.correctedDayMs != null && (
        <div>
          {l(
            "按本轮明确改期作答，未使用旧日期",
            "Used the explicit new date from this turn",
          )}
        </div>
      )}
      {t.voteBlockedMs != null && (
        <div>
          {l(
            "已拦截违反禁投票要求的建议",
            "Withheld a suggestion to vote despite a no-vote rule",
          )}
        </div>
      )}
      {t.optionBlockedMs != null && (
        <div>
          {l(
            "已拦截与工期或预算不符的选择",
            "Withheld a choice that conflicts with the time or budget limit",
          )}
        </div>
      )}
      {t.limitCheckedMs != null && (
        <div>
          {l(
            "已按本轮两个方案的用量和上限核算",
            "Checked both options against the stated limit",
          )}
        </div>
      )}
      {t.unsupportedMs != null &&
        t.voteBlockedMs == null &&
        t.optionBlockedMs == null && (
          <div>
            {l("曾拦截缺少依据的候选回答", "An unverified draft was withheld")}
          </div>
        )}
      {t.mixedFilteredMs != null && (
        <div>{l("已排除旁聊", "Side speech excluded")}</div>
      )}
      {t.mixedUncertainMs != null && (
        <div>
          {l(
            "疑似旁聊掩盖关键信息，本轮未播报或写入笔记",
            "Possible overlap obscured key details. No cue or note saved.",
          )}
        </div>
      )}
      {row.overlapUnavailable && (
        <div>
          {l(
            "重叠检测未就绪，本轮按文字判断",
            "Overlap check unavailable. Used transcript only.",
          )}
        </div>
      )}
      {row.overlapDetected != null && (
        <div>
          {row.overlapDetected
            ? l("检测到同时说话", "Overlapping speech detected")
            : l("未检出明显重叠", "No substantial overlap detected")}
          {" · "}
          {l("重叠帧占比", "Overlap frames")}{" "}
          {((row.overlapPermille ?? 0) / 10).toFixed(1)}%{" · "}
          {l("本机并行处理", "Local processing")} {row.overlapWorkMs} ms
        </div>
      )}
      {row.overlapSessionOnly && (
        <div>
          {l(
            "重叠较多，本轮文字不写入笔记",
            "Heavy overlap. This turn is excluded from notes.",
          )}
        </div>
      )}
      {row.denoiseUsed != null && (
        <div>
          {row.denoiseUsed
            ? l("已用本机 AI 降噪", "On-device AI denoising")
            : l(
                "降噪不可用，转写使用原音",
                "Denoising unavailable. Used original audio.",
              )}
          {" · "}
          {l("累计", "Total")} {row.denoiseWorkMs} ms{" · "}
          {l("收尾", "Flush")} {row.denoiseFinishMs} ms
        </div>
      )}
      {row.sparseTailSamples != null && row.sparseTailSamples > 0 && (
        <div>
          {l(
            "静音尾段的微弱脉冲采样数",
            "Faint pulse samples in the silent tail",
          )}{" "}
          {row.sparseTailSamples}
        </div>
      )}
      {t.briefAsrMs != null && (
        <div>
          {l(
            "短句停顿时已提前请求转写",
            "ASR requested during a short utterance’s pause",
          )}
        </div>
      )}
      {t.renderingOfferMs != null && (
        <div>
          {l(
            "判断时仍有已选原句正在合成",
            "Selected audio was still being prepared at decision time",
          )}
        </div>
      )}
      {t.quoteWaitMs != null && t.quoteResumeMs != null && (
        <div>
          {l("等待已选原句合成结束", "Wait for selected audio")} ·{" "}
          {Math.max(0, t.quoteResumeMs - t.quoteWaitMs)} ms
        </div>
      )}
      {t.preparedOfferMs != null &&
        t.preparedVoiceMs == null &&
        t.ttsRequestMs != null && (
          <div>
            {l(
              "本轮使用现场合成，未复用备稿语音",
              "Used live synthesis for this turn",
            )}
          </div>
        )}
      {t.ttsStartExpiredMs != null && (
        <div>
          {l(
            "起播前已超时，已取消这条提示",
            "Cancelled before playback started because the cue expired",
          )}
        </div>
      )}
      {t.bundledVoiceMs != null && (
        <div>
          {l(
            "已复用内置完整答句，未请求现场合成",
            "Played a matching built-in sentence. No live TTS request.",
          )}
        </div>
      )}
      {t.wordingOfferMs != null &&
        t.bundledVoiceMs == null &&
        t.ttsRequestMs != null && (
          <div>
            {l(
              "本轮使用现场合成，未复用内置语音",
              "Used live synthesis instead of built-in audio.",
            )}
          </div>
        )}
      {t.sessionVoiceMs != null && (
        <div>
          {l(
            "复用本场已播完的相同答句，未再次请求合成",
            "Identical reply reused from this meeting. No new TTS request.",
          )}
        </div>
      )}
      {t.preparedVoiceMs != null && (
        <div>
          {l(
            "已复用会前语音，未再次请求合成",
            "Used prepared audio without another TTS request",
          )}
        </div>
      )}
      {row.profileUnavailable ? (
        <div>
          {l(
            "偏好暂未就绪，本轮未使用",
            "Preferences unavailable for this turn",
          )}
        </div>
      ) : (
        row.profileCount != null && (
          <div>
            {l("本轮已提供的表达偏好", "Preferences supplied this turn")} ·{" "}
            {row.profileCount}
          </div>
        )
      )}
      {row.discardedAsr && (
        <div>
          {row.discardReason === "SPEECH"
            ? l(
                "检测到续说，撤销提前转写",
                "Early ASR cancelled after speech resumed",
              )
            : row.discardReason === "SIGNAL_CHANGE"
              ? l(
                  "停顿中信号变化，撤销提前转写",
                  "Early ASR cancelled after a signal change during a pause",
                )
              : row.discardReason === "CUT"
                ? l(
                    "分段中断，撤销提前转写",
                    "Early ASR cancelled at a forced cut",
                  )
                : l("已撤销提前转写", "Early ASR cancelled")}{" "}
          × {row.discardedAsr}
        </div>
      )}
      {row.uploadMs != null && (
        <div>
          {l("转写音频长度", "ASR audio length")} {row.uploadMs} ms
        </div>
      )}
      {t.earlyAsrFailedMs != null && (
        <div>{l("已重试完整语音", "Retried full audio")}</div>
      )}
      {row.transport && (
        <details>
          <summary>{l("网络耗时", "Network timing")}</summary>
          {Object.entries(row.transport).map(([stage, phase]) => (
            <div key={stage}>
              <strong>
                {stage === "screen" && t.jointDecisionMs != null
                  ? l("筛选与作答", "Decision and reply")
                  : (names[stage] ?? stage)}
              </strong>
              {phase.sentAudioMs != null && (
                <div>
                  {l("发送音频", "Audio sent")} {phase.sentAudioMs} ms ·{" "}
                  {l("服务端报告", "Reported")}{" "}
                  {phase.reportedAudioMs == null
                    ? l("未知", "Unknown")
                    : phase.reportedAudioMs + " ms"}
                </div>
              )}
              {phase.acquireMs != null && (
                <div>
                  {phase.connectAttempted
                    ? l("建立连接", "Connect")
                    : l("复用连接", "Reuse connection")}{" "}
                  {phase.acquireMs} ms
                </div>
              )}
              {phase.writeMs != null && (
                <div>
                  {l("写入请求", "Write request")} {phase.writeMs} ms
                </div>
              )}
              {phase.waitMs != null && (
                <div>
                  {l("等待响应头", "Wait for headers")} {phase.waitMs} ms
                </div>
              )}
              {(phase.bodyAttempts ?? 0) > 1 && (
                <div>
                  {l("实际发送次数", "Body attempts")} {phase.bodyAttempts}
                </div>
              )}
            </div>
          ))}
          <small>
            {l(
              "等待时间包含网络往返与服务端处理。",
              "Wait time includes network transit and server processing.",
            )}
          </small>
        </details>
      )}
      {Object.entries(row.failures ?? {}).map(([stage, reason]) => (
        <div key={stage}>
          {names[stage] ?? stage} · {reasons[reason] ?? reason}
        </div>
      ))}
      <small>
        {l(
          "筛选和生成可同时进行，耗时不能直接相加。",
          "Screening and generation may overlap. Durations are not additive.",
        )}
      </small>
      {steps.map(
        ([name, start, end]) =>
          start != null &&
          end != null &&
          end >= start && (
            <div key={name}>
              {name} {end - start} ms
            </div>
          ),
      )}
    </details>
  );
}

export function Diagnostics({
  l,
  fail,
  history = false,
}: {
  l: (zh: string, en: string) => string;
  fail: (error: string) => void;
  history?: boolean;
}) {
  const [loaded, setReport] = useState<Report | null>();
  const [sessions, setSessions] = useState<DiagnosticSession[]>();
  const [listError, setListError] = useState(false);
  const [reload, refresh] = useState(0);
  const [preview, setPreview] = useState<Report>();
  const [busy, setBusy] = useState(false);
  const label = (key: string) => listeningLabel(key, l);
  const report =
    !history || sessions?.some((s) => s.batch === loaded?.batch)
      ? loaded
      : null;

  useEffect(() => {
    if (!history) return;
    let active = true;
    native<DiagnosticSession[]>("diagnostics.list")
      .then((rows) => {
        if (active) {
          setSessions(rows);
          setListError(false);
        }
      })
      .catch(() => {
        if (active) setListError(true);
      });
    return () => {
      active = false;
    };
  }, [history, reload]);

  useEffect(() => {
    if (!sessions?.length) return;
    const earliest = sessions[sessions.length - 1].ended;
    const expire = () => {
      const now = Date.now();
      const valid = sessions.filter(
        (s) => s.ended <= now && now - s.ended < retentionMs,
      );
      if (valid.length !== sessions.length) {
        setSessions(valid);
        if (!valid.some((s) => s.batch === loaded?.batch)) {
          setReport(undefined);
          setPreview(undefined);
        }
      }
    };
    const timer = window.setTimeout(
      expire,
      Math.max(0, earliest + retentionMs - Date.now()),
    );
    document.addEventListener("visibilitychange", expire);
    return () => {
      window.clearTimeout(timer);
      document.removeEventListener("visibilitychange", expire);
    };
  }, [sessions, loaded]);

  async function request(
    method: "diagnostics" | "exportDiagnostics" | "clearDiagnostics",
    batch?: string,
  ) {
    setBusy(true);
    try {
      if (method === "diagnostics") {
        setPreview(undefined);
        setReport(undefined);
        const data = await native<Report | null>(method, { batch });
        setReport(data);
        if (history && !data) refresh((v) => v + 1);
      } else if (method === "clearDiagnostics") {
        await native(method);
        setSessions([]);
        setReport(null);
        setPreview(undefined);
      } else if (report && preview === report) {
        await native(method, { batch: report.batch });
      }
    } catch {
      fail("operationFailed");
    } finally {
      setBusy(false);
    }
  }
  const options = sessions?.map(({ batch, ended }) => ({
    value: batch,
    label: new Date(ended).toLocaleString(l("zh-CN", "en-US"), {
      month: "short",
      day: "numeric",
      hour: "2-digit",
      minute: "2-digit",
      second: "2-digit",
    }),
    hint: l("批次 ", "Batch ") + batch.slice(0, 8),
  }));
  return (
    <section className="mobileCard diagnosticCard">
      <div className="cardHead">
        <h2>
          {history
            ? l("近 7 天", "Last 7 days")
            : l("会话诊断", "Session diagnostics")}
        </h2>
        {(!history || !!options?.length) && (
          <button
            type="button"
            className="keyButton"
            disabled={busy}
            onClick={() => void request("diagnostics", options?.[0]?.value)}
          >
            {l("查看上一场", "Review last session")}
          </button>
        )}
      </div>
      <small className="fieldHint">
        {history
          ? l(
              "仅保存在本机，每场最多 120 个语段。不含原音、转写、资料或密钥。导出前请先预览。",
              "Stored on this device, up to 120 segments per session. No audio, transcript, documents or keys. Preview before exporting.",
            )
          : l(
              "只在内存中保留上一场最近 120 个语段。开始新会话或应用进程退出后清空。不含原音、文字、资料或密钥。",
              "Keeps the last 120 segments in memory until a new session or process exit. No audio, transcript, documents or keys.",
            )}
      </small>
      {history &&
        (listError ? (
          <button
            type="button"
            className="keyButton"
            onClick={() => refresh((v) => v + 1)}
          >
            {l("读取失败，重试", "Unable to load, retry")}
          </button>
        ) : !options ? (
          <p role="status">{l("正在读取…", "Loading…")}</p>
        ) : (
          options.length > 0 && (
            <Picker
              label={l("按结束时间选择会话", "Select by end time")}
              l={l}
              options={options}
              value={report?.batch ?? ""}
              disabled={busy}
              onChange={(batch) => void request("diagnostics", batch)}
            />
          )
        ))}
      {(history ? options?.length === 0 : report === null) && (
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
              (report.stallRestarts ?? 0) +
              report.silenceRestarts}
          </p>
          <p>
            {label(report.recording)}
            {report.recordingMs > 0 &&
              " · " + (report.recordingMs / 1000).toFixed(1) + " s"}
          </p>
          {report.playerBaseline && (
            <PlayerBaseline
              data={report.playerBaseline}
              omitted={report.earlierTurnsOmitted}
              l={l}
            />
          )}
          {report.quoteStatus && (
            <p>
              {l("置顶原句预合成", "Pinned quote synthesis")} ·{" "}
              {report.quoteStatus === "READY"
                ? (report.quoteReady ?? 0) < (report.quoteRequested ?? 0)
                  ? l("部分完成", "Partially ready")
                  : l("完成", "Ready")
                : report.quoteStatus === "IDLE"
                  ? l("进行中", "In progress")
                  : report.quoteStatus === "CANCELLED"
                    ? l("已取消", "Cancelled")
                    : l("失败", "Failed")}
              {!!report.quoteRequested &&
                " · " + (report.quoteReady ?? 0) + "/" + report.quoteRequested}
              {report.quoteStarted != null && (
                <>
                  {" "}
                  · {l("已发起", "Started")} {report.quoteStarted}
                </>
              )}
              {report.quoteFirstMs != null && (
                <>
                  {" "}
                  · {l("首条就绪", "First ready")} {report.quoteFirstMs} ms
                </>
              )}
              {!!report.quoteMs && " · " + report.quoteMs + " ms"}
            </p>
          )}
          {report.connectionWarmup && (
            <p>
              {report.connectionWarmup === "IDLE"
                ? l(
                    "已有空闲连接，跳过预连接",
                    "Warm-up skipped, idle connection available",
                  )
                : report.connectionWarmup === "CANCELLED"
                  ? l("预连接已取消", "Warm-up cancelled")
                  : report.connectionWarmup === "READY"
                    ? l("预连接完成", "Warm-up complete")
                    : l(
                        "预连接失败，转写仍会尝试连接",
                        "Warm-up failed, ASR will still connect",
                      )}
              {report.warmupMs != null &&
                report.warmupMs > 0 &&
                " · " + report.warmupMs + " ms"}
            </p>
          )}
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
              {report.listening.firstFrameMs != null && (
                <>
                  <br />
                  {l("麦克风首帧", "First mic frame")}{" "}
                  {report.listening.firstFrameMs} ms ·{" "}
                  {l("首个非零帧", "First nonzero frame")}{" "}
                  {report.listening.firstSignalMs == null
                    ? l("未收到", "None")
                    : report.listening.firstSignalMs + " ms"}
                  {report.listening.firstLevelMs !== undefined && (
                    <>
                      {" "}
                      ·{" "}
                      {l(
                        "首次超过极低音量",
                        "First frame above the very low input floor",
                      )}{" "}
                      {report.listening.firstLevelMs === null
                        ? l("未收到", "None")
                        : report.listening.firstLevelMs + " ms"}
                    </>
                  )}
                </>
              )}
              {report.listening.longestFaintMs != null &&
                report.listening.longestFaintMs >= 3000 &&
                report.listening.longestFaintMs >
                  report.listening.longestZeroMs && (
                  <>
                    <br />
                    {l(
                      "最长接近静音（含全零）",
                      "Longest near-silent input (including zeros)",
                    )}{" "}
                    {(report.listening.longestFaintMs / 1000).toFixed(1)} s
                    {report.listening.longestFaintStartMs != null && (
                      <>
                        {" "}
                        {l("从", "from")}{" "}
                        {clock(report.listening.longestFaintStartMs)}
                      </>
                    )}
                  </>
                )}
              {report.listening.startupClock && (
                <>
                  <br />
                  {l(
                    "开场静音时的采样时钟",
                    "Capture clock during initial silence",
                  )}{" "}
                  ·{" "}
                  {report.listening.startupClock === "MOVING"
                    ? l("正常推进", "Advancing")
                    : report.listening.startupClock === "STALLED"
                      ? l("未推进", "Not advancing")
                      : report.listening.startupClock === "INCONSISTENT"
                        ? l("与采样进度不符", "Out of sync with samples")
                        : l("无法核对", "Unavailable")}
                </>
              )}
              {report.listening.beforeRestartSamples != null && (
                <>
                  <br />
                  {l(
                    "重开检查时读回的排队采样数",
                    "Queued samples retained during restart checks",
                  )}{" "}
                  {report.listening.beforeRestartSamples}
                </>
              )}
              {report.listening.faintPolicy && (
                <>
                  <br />
                  {l(
                    "最长低音量段第 3 秒",
                    "3 s into the longest quiet period",
                  )}{" "}
                  ·{" "}
                  {report.listening.faintPolicy === "SILENCED"
                    ? l("系统限制了本应用录音", "Android silenced this app")
                    : report.listening.faintPolicy === "MUTED"
                      ? l("麦克风已静音", "Microphone muted")
                      : report.listening.faintPolicy === "ACTIVE"
                        ? l("系统未报告静音", "No mute reported")
                        : report.listening.faintPolicy === "NO_CONFIG"
                          ? l(
                              "无法获取活动录音配置",
                              "No active recording configuration",
                            )
                          : l("无法核对静音状态", "Mute status unavailable")}
                </>
              )}
              {report.listening.longestZeroMs >= 3000 && (
                <>
                  {" "}
                  · {l("最长连续全零", "Longest silent input")}{" "}
                  {(report.listening.longestZeroMs / 1000).toFixed(1)} s
                  {report.listening.longestZeroStartMs != null && (
                    <>
                      {" "}
                      {l("从", "from")}{" "}
                      {clock(report.listening.longestZeroStartMs)}
                    </>
                  )}
                </>
              )}
            </p>
          )}
          {(report.input === "ALL_ZERO" ||
            report.input === "FAINT_ONLY" ||
            report.input === "NO_SAMPLES") && (
            <p role="alert">{label(report.input)}</p>
          )}
          {!!report.listening?.ignoredFaintTurns && (
            <p>
              {l(
                "未上传的极弱输入片段",
                "Very low input segments kept off the network",
              )}{" "}
              · {report.listening.ignoredFaintTurns}
            </p>
          )}
          {report.input !== "ALL_ZERO" &&
            report.listening?.endingZeroMs != null &&
            report.listening.endingZeroMs >= 3000 && (
              <p role="alert">
                {l(
                  "直到结束，连续全零",
                  "Digital silence at session end lasted",
                )}{" "}
                {(report.listening.endingZeroMs / 1000).toFixed(1)} s
                {l(
                  "。这段时间可能没有收到声音。",
                  ". Some speech may be missing.",
                )}
              </p>
            )}
          {report.listening?.longestReadWaitMs != null &&
            report.listening.longestReadWaitMs >= 500 && (
              <p>
                {report.listening.readWaitOffsetMs != null &&
                  clock(report.listening.readWaitOffsetMs)}{" "}
                ·{" "}
                {l("最长采样读取间隔", "Longest gap between microphone reads")}{" "}
                {report.listening.longestReadWaitMs} ms
              </p>
            )}
          {report.recoveries?.map((r, i) => (
            <p key={"mic" + i}>
              {(r.offsetMs / 1000).toFixed(1)} s ·{" "}
              {r.reason === "NO_FRAMES"
                ? l(
                    "麦克风无数据，已重新打开",
                    "Reopened after no microphone data",
                  )
                : r.reason === "READ_ERROR"
                  ? l("读取失败后重启", "Reopened after a read error")
                  : r.reason === "DEAD_OBJECT"
                    ? l("输入设备失效，已重新打开", "Input device reopened")
                    : l(
                        "持续数字静音后重启",
                        "Restarted after digital silence",
                      )}
              {r.zeroStartMs != null && (
                <>
                  {" "}
                  · {l("全零始于", "Digital silence from")}{" "}
                  {clock(r.zeroStartMs)}
                </>
              )}
              {r.signalWaitMs === null ? (
                <>
                  {" "}
                  ·{" "}
                  {l(
                    "重开后未确认有持续信号",
                    "No sustained signal confirmed after reopening",
                  )}
                </>
              ) : r.signalWaitMs != null ? (
                <>
                  {" "}
                  ·{" "}
                  {l(
                    "重开后确认持续信号用时",
                    "Sustained signal confirmed after reopening in",
                  )}{" "}
                  {r.signalWaitMs} ms
                </>
              ) : null}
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
                  {row.amountUncertain && (
                    <span>{l("金额待核实", "Amount unconfirmed")}</span>
                  )}
                  {row.timings.digitalBreaksMs != null && (
                    <span>
                      {l(
                        "发言中多次短暂断音，已暂停本句的提示和归档",
                        "Repeated audio dropouts. No cue or archive entry for this turn.",
                      )}
                    </span>
                  )}
                  {row.timings.abruptTailMs != null && (
                    <span>
                      {l(
                        "较强声音突然变为全零，句尾可能缺失",
                        "Strong audio dropped to digital silence. The ending may be missing.",
                      )}
                    </span>
                  )}
                  {row.timings.tailWithheldMs != null && (
                    <span>
                      {l(
                        "句尾与录音中断重合，疑似残句，未写入会议笔记",
                        "Audio interruption at the end. Possible fragment excluded from meeting notes.",
                      )}
                    </span>
                  )}
                  {row.timings.settledMs != null &&
                    row.timings.tailWithheldMs == null && (
                      <span>
                        {l(
                          "模型判断本轮无需接话，保留为会议内容",
                          "No response needed. Kept as meeting content.",
                        )}
                      </span>
                    )}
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
                  <TurnDetails row={row} l={l} />
                </li>
              ))}
          </ol>
          <details
            key={report.batch}
            onToggle={(e) => {
              if (e.currentTarget.open) setPreview(report);
            }}
          >
            <summary>{l("预览导出内容", "Preview JSON")}</summary>
            <pre>{JSON.stringify(report, null, 2)}</pre>
          </details>
        </>
      )}
      {(report || (history && !!options?.length)) && (
        <div className="diagnosticActions">
          {report && (
            <button
              type="button"
              className="keyButton"
              disabled={busy || preview !== report}
              onClick={() => void request("exportDiagnostics")}
            >
              {l("保存诊断文件", "Save report")}
            </button>
          )}
          <ConfirmAction
            l={l}
            disabled={busy}
            label={l("清空诊断", "Clear diagnostics")}
            className="keyButton"
            title={
              history
                ? l(
                    "清空近 7 天的全部诊断？",
                    "Clear all reports from the past 7 days?",
                  )
                : l("清空上一场诊断？", "Clear the last report?")
            }
            hint={l(
              "已导出的文件和会话笔记会保留。",
              "Exported files and meeting notes will stay.",
            )}
            confirm={l("确认清空", "Confirm clearing")}
            onConfirm={() => void request("clearDiagnostics")}
          />
        </div>
      )}
    </section>
  );
}
