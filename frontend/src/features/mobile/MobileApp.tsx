import { MobileLibrary } from "./MobileLibrary";
import { TaskEditor, TaskRow, TasksPage, useTasks } from "./Tasks";
import { LicenseInfo } from "../../shared/LicenseInfo";
import { Diagnostics, listeningLabel } from "./Diagnostics";
import {
  RecordingPanel,
  clockTime,
  type RecordingInfo,
} from "./RecordingPanel";
import { useCallback, useEffect, useState } from "react";
import { translator, words, type Message } from "../../shared/i18n";
import { type Preparation } from "../../shared/types";
import { native, type MobileState, type Doc } from "./bridge";
import { SourceHistory, type VersionInfo } from "./SourceHistory";
import { Icon, Ribbon, SoundOrb } from "./SoundArt";
import { ConfirmAction, Picker, Sheet, languages, sceneOptions } from "./Sheet";
import "./mobile.css";
import "./listening.css";

const errors: Record<string, [string, string]> = {
  diagnosticsSaved: ["已保存诊断文件。", "Diagnostics saved."],
  noKey: [
    "请在「设置」中配置 DeepSeek API Key。",
    "Set your DeepSeek API key in Settings.",
  ],
  operationFailed: [
    "操作失败，请检查网络或文件后重试。",
    "Operation failed. Check your network or file and retry.",
  ],
  fileLarge: [
    "文件超过导入限制（16 MB、600 页或 200 万字）。",
    "File exceeds the import limit (16 MB, 600 pages or 2M characters).",
  ],
  fileType: [
    "请选择 UTF-8 TXT 或文字 PDF。",
    "Select a UTF-8 TXT or text PDF.",
  ],
  noText: [
    "这份文件没有可提取的文字。",
    "This document has no extractable text.",
  ],
  styleUnavailable: [
    "本次没有可用的偏好建议，已保存的偏好仍然有效。",
    "No usable suggestion this time. Saved preferences are unchanged.",
  ],
  duplicateStyle: [
    "已有相同偏好，请直接编辑原来的适用范围。",
    "This preference is already saved. Edit its scope instead.",
  ],
  styleLong: [
    "偏好总长度最多 1375 字。",
    "Preferences allow up to 1375 characters in total.",
  ],
  stale: [
    "内容已变化，请刷新或重新生成。",
    "Content changed. Refresh or regenerate it.",
  ],
  cloudAsrFailed: [
    "DeepSeek 转写失败，未收到这段文字。请检查网络、密钥和余额。",
    "DeepSeek transcription failed for this segment. Check your network, key and balance.",
  ],
  voiceFailed: [
    "语音合成失败或传输中断，请重试。",
    "Speech synthesis or transfer failed. Try again.",
  ],
  audioFailed: [
    "播放失败，请检查手机的媒体输出后重试。",
    "Playback failed. Check your media output and try again.",
  ],
  voiceLoading: ["正在准备语音…", "Preparing speech…"],
  voicePlaying: ["正在播放试听。", "Playing the sample."],
  voiceComplete: ["试听播放结束。", "Sample playback finished."],
  focusLost: [
    "音频被其他应用占用，会话已暂停。",
    "Audio focus was interrupted. Restart when ready.",
  ],
  archivePending: [
    "转写已保存在手机，笔记等待重试。",
    "Transcript saved locally. Note extraction is pending.",
  ],
  filterTimeout: [
    "发言筛选超时，这段未保存。",
    "Screening timed out. This segment was omitted.",
  ],
  filterUnavailable: [
    "有一段发言未能完成筛选，已跳过保存。",
    "A segment could not be screened and was omitted.",
  ],
  micStalled: [
    "麦克风停止返回数据，会话已结束。请检查麦克风隐私开关和其他录音应用，再重新开始。",
    "The microphone stopped delivering audio. Check microphone privacy and other recording apps before restarting.",
  ],
  micRecovered: [
    "已重新打开麦克风，部分声音可能缺失。",
    "Microphone reopened. Some audio may be missing.",
  ],
  decoderGap: [
    "转写积压，部分语音未转写。麦克风仍在采集。",
    "Decoder backlog. Some audio was not transcribed. Capture continues.",
  ],
  recordingInterrupted: [
    "录音可能有缺失，请在会后回听核对。",
    "Audio may be missing. Review the recording after the session.",
  ],
  recordingFailed: [
    "录音操作失败，请重试。",
    "Recording operation failed. Try again.",
  ],
  imported: ["文件已存入本机知识库。", "File added to the device library."],
};

type PickText = (zh: string, en: string) => string;
type MobileTab = "session" | "tasks" | "library" | "settings";

export function MobileApp() {
  const [s, set] = useState<MobileState>();
  const [error, fail] = useState("");
  const [page, nav] = useState<MobileTab | "prep">("session");
  const [roomOnly, setRoomOnly] = useState(true);
  const [visibleLines, showLines] = useState(20);
  useEffect(() => {
    if (s?.phase === "active") showLines(20);
  }, [s?.phase]);
  useEffect(() => {
    window.scrollTo(0, 0);
  }, [page, s?.phase]);
  const [docs, setDocs] = useState<Doc[]>([]);
  const [quoteTickets, setQuoteTickets] = useState<string[]>([]);
  const [denoise, setDenoise] = useState(true);
  const [keepAudio, keep] = useState(true);
  const [pending, setPending] = useState(0);
  const [preparation, prep] = useState<Preparation>();
  const [preparing, setPreparing] = useState(false);
  const [rendering, setRendering] = useState(false);
  const [reader, read] = useState<
    | (VersionInfo & {
        id: string;
        recording?: RecordingInfo;
        title: string;
        text: string;
        autoPlay?: boolean;
        offset: number;
        length: number;
      })
    | null
  >(null);

  const refresh = useCallback(() => {
    void native<MobileState>("state")
      .then(set)
      .catch((e: Error) => fail(e.message));
  }, []);

  useEffect(() => {
    refresh();
    window.addEventListener("tingcue-update", refresh);
    return () => window.removeEventListener("tingcue-update", refresh);
  }, [refresh]);

  useEffect(() => {
    if (s?.phase !== "idle") {
      keep(true);
      setDenoise(true);
    }
  }, [s?.phase]);
  useEffect(() => {
    if (s?.phase !== "active") return;
    const timer = window.setInterval(refresh, 1000);
    return () => window.clearInterval(timer);
  }, [s?.phase, refresh]);
  const ready = !!s;
  const tasks = useTasks(ready, s?.revision, fail);
  useEffect(() => {
    if (!ready) return;
    let active = true;
    void Promise.all([native<Doc[]>("list"), native<number>("pending")])
      .then(([d, p]) => {
        if (active) {
          setDocs(d);
          setPending(p);
        }
      })
      .catch((e: Error) => fail(e.message));
    return () => {
      active = false;
    };
  }, [s?.revision, s?.phase, page, ready, s?.pinned, s?.lang]);
  useEffect(
    () => setQuoteTickets([]),
    [s?.phase, s?.revision, s?.scene, s?.topic, s?.pinned, s?.lang, s?.prepId],
  );

  useEffect(() => {
    prep(undefined);
  }, [s?.scene, s?.lang, s?.topic, s?.pinned, s?.revision]);

  useEffect(() => {
    if (
      s?.prepId !== undefined &&
      preparation?.draftId &&
      s.prepId !== preparation.draftId
    )
      prep(undefined);
  }, [s?.prepId, preparation?.draftId]);

  if (!s) {
    return (
      <div className="mobileApp mobileBoot">
        <div className="bootCard">
          <span className="appLogo">
            <Icon name="session" size={23} />
          </span>
          <h1>TingCue</h1>
          <p>{error || "正在启动 · Starting…"}</p>
        </div>
      </div>
    );
  }

  const state = s;
  const t = translator(s.ui);
  const l: PickText = (zh, en) => (s.ui === "zh" ? zh : en);
  const cmd = (method: string, args?: Record<string, unknown>) =>
    native(method, args).catch((e: Error) => {
      fail(e.message);
    });

  const prefs = (patch: Record<string, string | boolean>) => {
    set({ ...state, ...patch });
    void cmd("settings", patch);
  };

  const pendingTranscript = s.turnStatus === "SCREENING";
  const code = error || s.notice;
  const message =
    code in errors
      ? l(...errors[code])
      : Object.hasOwn(words, code)
        ? t(code as Message)
        : code;

  async function open(id: string, offset = 0, length = 0, autoPlay = false) {
    try {
      const d = await native<
        | (VersionInfo & {
            title: string;
            text: string;
            recording?: RecordingInfo;
          })
        | null
      >("read", {
        id,
      });
      if (d) read({ ...d, id, offset, length, autoPlay });
    } catch (e) {
      fail((e as Error).message);
    }
  }

  async function prepare() {
    prep(undefined);
    setPreparing(true);
    fail("");
    try {
      const next = await native<Preparation>("prepare");
      const current = await native<MobileState>("state");
      set(current);
      if (next.draftId && current.prepId !== next.draftId)
        throw new Error("stale");
      prep(next);
    } catch (e) {
      fail((e as Error).message);
    } finally {
      setPreparing(false);
    }
  }

  async function voiceDraft(clear: boolean) {
    setRendering(true);
    fail("");
    try {
      if (clear) {
        await native("clearVoice");
        prep(undefined);
      } else {
        await native("confirmVoice", { draftId: preparation?.draftId });
      }
      refresh();
    } catch (e) {
      fail((e as Error).message);
    } finally {
      setRendering(false);
    }
  }

  const pinnedDoc = docs.find((d) => d.id === s.pinned);
  const quotes =
    !s.prepId && !s.voiceDraftId && pinnedDoc?.enabled
      ? (pinnedDoc.voiceQuotes ?? [])
          .filter((q) => q.lang === s.lang)
          .slice(0, 2)
      : [];
  const selectedTickets = quotes
    .filter((q) => quoteTickets.includes(q.ticket))
    .map((q) => q.ticket);
  const idle = s.phase === "idle";
  const history = s.lines.filter((line) => !roomOnly || line.role === "room");
  const output = s.lang === "zh" ? l("中文", "Chinese") : l("英文", "English");

  const replyPicker = {
    l,
    label: t("output"),
    value: s.lang,
    options: languages,
    onChange: (lang: string) => prefs({ lang }),
    hint: l(
      "只影响建议文字和播报，现场语言仍会自动识别。",
      "Changes suggestions and speech. Spoken input is still detected automatically.",
    ),
  };
  const tabs: { id: MobileTab; label: string }[] = [
    { id: "session", label: l("聆听", "Live") },
    { id: "tasks", label: l("待办", "Tasks") },
    { id: "library", label: t("library") },
    { id: "settings", label: l("设置", "Settings") },
  ];

  return (
    <div className="mobileApp" data-phase={s.phase} data-tab={page} lang={s.ui}>
      <header className="mobileHead">
        <div className="mobileBrand">
          {page === "session" ? (
            <>
              <span className="appLogo">
                <Icon name="session" size={23} />
              </span>
              <strong>TingCue</strong>
            </>
          ) : page === "prep" ? (
            <>
              <button
                type="button"
                aria-label={l("返回聆听", "Back to listening")}
                className="titleBack"
                onClick={() => nav("session")}
              >
                <Icon name="left" />
              </button>
              <strong>{l("会前准备", "Preparation")}</strong>
            </>
          ) : (
            <strong>{tabs.find((tab) => tab.id === page)?.label}</strong>
          )}
          {!idle && (
            <button
              className="liveBadge"
              type="button"
              onClick={() => nav("session")}
            >
              <i />
              {t(s.phase)}
            </button>
          )}
        </div>
        <div className="headActions">
          {page === "tasks" && (
            <button
              className="titleAdd"
              aria-label={l("添加待办", "Add task")}
              onClick={() => tasks.add()}
            >
              <Icon name="plus" size={22} />
            </button>
          )}
          {page === "session" && idle && (
            <MeetingOptions current={s} docs={docs} l={l} save={prefs} />
          )}
          {page === "settings" && (
            <Picker
              l={l}
              label={l("界面语言", "Interface language")}
              variant="interface"
              value={s.ui}
              caption={s.ui === "zh" ? "中文" : "EN"}
              options={languages}
              onChange={(ui) => prefs({ ui })}
              hint={l(
                "更改界面语言不会改变 AI 回复语言。",
                "This does not change your AI response language.",
              )}
            />
          )}
        </div>
      </header>

      <main className="mobileMain">
        {message && (
          <div role="status" className="mobileNotice">
            <span>{message}</span>
            <button
              type="button"
              onClick={() => {
                fail("");
                void cmd("dismiss");
              }}
            >
              {l("关闭", "Dismiss")}
            </button>
          </div>
        )}

        {page === "session" && (
          <div className="mobileStack">
            <section className={`mobileCue phase-${s.phase}`}>
              {idle ? (
                <div className="readyIntro">
                  <SoundOrb />
                  <h1>{l("准备聆听", "Ready to listen")}</h1>
                  <p className="sessionSummary">
                    {[s.topic, pinnedDoc?.title].filter(Boolean).join(" · ") ||
                      l(
                        "听懂现场对话，适时给你回答建议",
                        "Get spoken suggestions when it’s time to reply.",
                      )}
                  </p>
                </div>
              ) : (
                <div className="sessionCaption">
                  <span>{s.topic || t(s.scene)}</span>
                  <span>
                    <Icon name="phones" size={16} />
                    {output}
                    {l("播报", " voice")}
                  </span>
                </div>
              )}
              {s.phase === "active" && s.listening && (
                <div
                  className="listeningStatus"
                  data-voice={s.listening === "SPEECH"}
                >
                  <Icon name="session" size={18} />
                  <span
                    data-warn={[
                      "NO_FRAMES",
                      "BEHIND",
                      "ZERO",
                      "FAINT",
                    ].includes(s.listening)}
                  >
                    {listeningLabel(s.listening, l)}
                  </span>
                  {s.turnStatus && (
                    <span>
                      {l("上一段", "Last segment")} ·{" "}
                      {listeningLabel(s.turnStatus, l)}
                    </span>
                  )}
                </div>
              )}
              {!idle && (
                <div className="cueBox">
                  <Ribbon />
                  <div className="cueMeta">
                    <strong>
                      <Icon name="reply" />
                      {s.cue &&
                      s.turnStatus &&
                      !["PLAYED", "PLAYING", "SYNTHESIZING"].includes(
                        s.turnStatus,
                      )
                        ? l("上一条建议", "Previous suggestion")
                        : l("建议这样回", "Suggested reply")}
                    </strong>
                    {s.delay !== null && (
                      <small className="cueDelay">
                        {l("播放器起播", "Player start")} · {s.delay.toFixed(2)}{" "}
                        s
                      </small>
                    )}
                  </div>
                  <p
                    className={s.cue ? "cueText" : "cuePlaceholder"}
                    aria-live="polite"
                  >
                    {s.cue ||
                      (s.phase === "active" && pendingTranscript
                        ? l(
                            "正在判断这句话是否需要回应…",
                            "Checking whether this needs a reply…",
                          )
                        : s.phase === "active" && s.lines.length
                          ? l(
                              "正在聆听，等待回应机会…",
                              "Listening for a chance to respond…",
                            )
                          : t("waiting"))}
                  </p>
                  {s.refs.length > 0 && (
                    <div className="cueRefs">
                      {s.refs.map((r) => (
                        <button
                          type="button"
                          key={r.id + r.offset}
                          className="refPill"
                          onClick={() =>
                            void open(r.id, r.offset, r.text.length)
                          }
                        >
                          <Icon name="doc" size={15} />
                          {r.title} · {l("第", "p.")}
                          {r.page}
                          {l("页", "")}
                        </button>
                      ))}
                    </div>
                  )}
                </div>
              )}

              {idle ? (
                <div className="audioOptions">
                  <Picker
                    variant="scene"
                    l={l}
                    label={t("scene")}
                    options={sceneOptions(s.ui)}
                    value={s.scene}
                    onChange={(scene) => prefs({ scene })}
                  />
                  <Picker {...replyPicker} variant="output" caption={output} />
                  <label className="optionRow">
                    <Icon name="audio" />
                    {l("保留本场录音", "Save this meeting’s audio")}
                    <input
                      type="checkbox"
                      checked={keepAudio}
                      onChange={(e) => keep(e.target.checked)}
                    />
                  </label>
                  <label className="optionRow">
                    <Icon name="filter" />
                    {l("AI 降噪", "AI denoising")}
                    <small>{l("实验", "Beta")}</small>
                    <input
                      type="checkbox"
                      aria-label={l("AI 降噪（实验）", "AI denoising (beta)")}
                      checked={denoise}
                      onChange={(e) => setDenoise(e.target.checked)}
                    />
                  </label>
                </div>
              ) : (
                s.recording !== "off" && (
                  <small>
                    {s.recording === "interrupted"
                      ? l("录音已中断", "Recording interrupted")
                      : l("保存本场录音", "Saving audio")}{" "}
                    · {clockTime(s.recordingSamples / 16)}
                  </small>
                )
              )}
              {idle && (
                <button
                  type="button"
                  className="prepShortcut"
                  onClick={() => nav("prep")}
                >
                  <span>
                    <Icon name="prep" />
                  </span>
                  <strong>{l("会前准备", "Prepare")}</strong>
                  <small>
                    {s.voiceDraftId
                      ? l("语音已就绪", "Audio ready")
                      : l("开场白与模拟问答", "Opening & Q&A")}
                  </small>
                  <Icon name="right" size={16} />
                </button>
              )}
              {s.phase === "idle" && quotes.length > 0 && (
                <fieldset className="pinnedAudio">
                  <legend>
                    {l(
                      "仅本场预合成置顶原句",
                      "Prepare pinned audio for this meeting",
                    )}
                  </legend>
                  {quotes.map((quote) => (
                    <label key={quote.ticket} className="keepAudio">
                      <input
                        type="checkbox"
                        checked={quoteTickets.includes(quote.ticket)}
                        onChange={(e) => {
                          const enabled = e.currentTarget.checked;
                          setQuoteTickets((old) =>
                            enabled
                              ? [...old, quote.ticket]
                              : old.filter((v) => v !== quote.ticket),
                          );
                        }}
                      />
                      <span>{quote.text}</span>
                    </label>
                  ))}
                  <small>
                    {l(
                      "开始聆听后，DeepSeek 会并行合成所选原句，每条即使没用到也可能计费。",
                      "Selected lines are sent to DeepSeek in parallel at start. Each may cost extra even if unused.",
                    )}
                  </small>
                </fieldset>
              )}
              {s.phase === "active" && s.quoteStatus && (
                <small>
                  {s.quoteStatus === "READY"
                    ? (s.quoteReady ?? 0) < (s.quoteRequested ?? 0)
                      ? l(
                          "部分置顶语音已就绪，其余现场生成",
                          "Some audio is ready. Other replies will be generated live.",
                        )
                      : l("置顶原句已就绪", "Pinned audio ready")
                    : s.quoteStatus === "IDLE"
                      ? s.quoteReady && s.quoteRequested
                        ? l("置顶语音已就绪", "Pinned clips ready") +
                          " " +
                          s.quoteReady +
                          "/" +
                          s.quoteRequested
                        : l("正在合成置顶原句", "Preparing pinned audio")
                      : l(
                          "置顶语音不可用，继续现场生成",
                          "Pinned audio unavailable. Live replies remain on.",
                        )}
                </small>
              )}
              {idle && (
                <small className="cloudHint">
                  {keepAudio
                    ? l(
                        "本场原音含环境声，保存在本机。",
                        "Audio including background sound is saved locally. ",
                      )
                    : l(
                        "本场不保存原音。",
                        "Audio saving is off for this meeting. ",
                      )}
                  {l(
                    "即使不保存录音，人声也会上传至 DeepSeek 转写，按量计费。",
                    "Speech goes to DeepSeek even when saving is off. Usage fees apply.",
                  )}
                  {denoise &&
                    l(
                      "降噪无法隔离旁人说话。",
                      " Denoising does not isolate speakers.",
                    )}
                </small>
              )}
              <div className="stageControls">
                <button
                  type="button"
                  className={`stagePrimary ${s.phase === "active" ? "isStop" : ""}`}
                  disabled={s.phase === "ending"}
                  onClick={() =>
                    void cmd(
                      s.phase === "idle" ? "start" : "stop",
                      s.phase === "idle"
                        ? {
                            keepAudio,
                            denoise,
                            quoteTickets: selectedTickets.length
                              ? selectedTickets
                              : undefined,
                          }
                        : undefined,
                    )
                  }
                >
                  <Icon name={idle ? "mic" : "stop"} size={21} />
                  {t(
                    s.phase === "idle"
                      ? "start"
                      : s.phase === "connecting"
                        ? "cancel"
                        : s.phase === "active"
                          ? "stop"
                          : "ending",
                  )}
                </button>
                {s.phase === "idle" && (
                  <button
                    type="button"
                    className="stageSecondary"
                    onClick={() => {
                      fail("");
                      void cmd("previewVoice");
                    }}
                  >
                    <Icon name="phones" size={19} />
                    {l("试听播报", "Test audio")}
                  </button>
                )}
              </div>
              {idle && (
                <small className="routeHint">
                  {l(
                    "播报跟随系统媒体输出，断开耳机可能外放",
                    "Uses system media output. Disconnecting headphones may switch to speaker.",
                  )}
                </small>
              )}
            </section>

            {(!idle || s.lines.length > 0 || s.cue) && (
              <section className="mobileCard transcriptCard">
                {idle && s.cue && (
                  <details className="previousReply">
                    <summary>
                      {l("上一场的最后一条建议", "Last suggestion")}
                    </summary>
                    <p>{s.cue}</p>
                    {s.refs.map((r) => (
                      <button
                        type="button"
                        className="refPill"
                        key={r.id + r.offset}
                        onClick={() => void open(r.id, r.offset, r.text.length)}
                      >
                        {r.title} · {r.page}
                      </button>
                    ))}
                  </details>
                )}
                <div className="cardHead">
                  <h2>
                    {idle
                      ? l("上一场转写", "Last transcript")
                      : t("transcript")}{" "}
                    <span className="countBadge">{history.length}</span>
                  </h2>
                  <button
                    className="historyToggle"
                    type="button"
                    onClick={() => {
                      setRoomOnly(!roomOnly);
                      showLines(20);
                    }}
                  >
                    {roomOnly
                      ? l("显示全部", "Show all")
                      : l("只看现场", "Room only")}
                  </button>
                </div>
                <div className="transcriptStream">
                  {history
                    .slice(-visibleLines)
                    .reverse()
                    .map((v, i) => (
                      <div key={i} className={`bubbleRow role-${v.role}`}>
                        <div className="bubbleMeta">
                          <span>{t(v.role)}</span>
                          {(v.asr === "partial" || v.asr === "overlap") && (
                            <span className={`asrTag asr-${v.asr}`}>
                              {v.asr === "partial"
                                ? l(
                                    "可能缺字 · 仅本场显示",
                                    "May be incomplete · Session only",
                                  )
                                : l(
                                    "多人重叠 · 仅本场显示",
                                    "Overlapping speech · Session only",
                                  )}
                            </span>
                          )}
                        </div>
                        <p className="bubbleText">{v.text}</p>
                      </div>
                    ))}
                  {history.length > visibleLines && (
                    <button
                      type="button"
                      onClick={() => showLines((n) => n + 20)}
                    >
                      {l("查看更早发言", "Show earlier turns")}
                    </button>
                  )}
                  {!history.length && (
                    <p className="emptyText">{t("emptyFeed")}</p>
                  )}
                </div>
              </section>
            )}
          </div>
        )}

        {page === "prep" && (
          <div className="mobileStack">
            <section className="mobileCard prepHero">
              <div className="paperArt" aria-hidden="true">
                <Ribbon />
                <Icon name="prep" size={52} />
              </div>
              <h2>{l("从笔记生成发言稿", "Draft from your notes")}</h2>
              <p className="cardDesc">
                {l(
                  "基于选中或召回的历史笔记，提前生成开场白与可能遇到的追问。",
                  "Draft an opening and likely follow-ups from your selected or recalled notes.",
                )}
              </p>
              <button
                type="button"
                className="darkBtn fullWidth"
                disabled={preparing || rendering || s.phase !== "idle"}
                onClick={() => void prepare()}
              >
                {preparing
                  ? l("正在准备…", "Preparing…")
                  : l("根据笔记准备发言", "Prepare from notes")}
              </button>
            </section>

            {s.voiceDraftId && (
              <section className="mobileCard">
                <p role="status">
                  {l("两条备稿语音已就绪", "Both replies are ready")}
                </p>
                {s.phase === "idle" && (
                  <button
                    className="segmentBtn"
                    type="button"
                    disabled={rendering}
                    onClick={() => void voiceDraft(true)}
                  >
                    {l("清除备稿语音", "Clear prepared audio")}
                  </button>
                )}
              </section>
            )}
            {preparation ? (
              <div className="mobileStack">
                <section className="mobileCard">
                  <span className="sectionTag">{t("opening")}</span>
                  <p className="prepText">{preparation.opening.text}</p>
                  <details className="quoteDetails">
                    <summary>
                      {preparation.sources[preparation.opening.source - 1]
                        ?.title ?? l("原文出处", "Source")}
                    </summary>
                    <blockquote>{preparation.opening.quote}</blockquote>
                  </details>
                </section>

                {preparation.questions.map((v, i) => (
                  <section key={i} className="mobileCard">
                    <span className="sectionTag neutral">Q{i + 1}</span>
                    <p className="prepText">{v.text}</p>
                    {v.answer && (
                      <p>
                        <strong>{l("建议回答", "Suggested reply")}</strong> ·{" "}
                        {v.answer}
                      </p>
                    )}
                    <details className="quoteDetails">
                      <summary>
                        {preparation.sources[v.source - 1]?.title ??
                          l("原文出处", "Source")}
                      </summary>
                      <blockquote>{v.quote}</blockquote>
                    </details>
                  </section>
                ))}
                {preparation.draftId &&
                  !s.voiceDraftId &&
                  s.phase === "idle" && (
                    <section className="mobileCard">
                      <p className="cardDesc">
                        {l(
                          "请先核对两条回答及出处。确认后将这两句发给 DeepSeek 合成语音，可能产生费用。只在下一场会议中回答和来源都匹配时使用，结束后清除。",
                          "Review both replies and sources. Confirmation sends both lines to DeepSeek for speech synthesis and may incur charges. Audio is reused only for matching answers and sources in the next session, then cleared.",
                        )}
                      </p>
                      <button
                        type="button"
                        className="darkBtn fullWidth"
                        disabled={rendering}
                        onClick={() => void voiceDraft(false)}
                      >
                        {rendering
                          ? l("正在合成…", "Preparing audio…")
                          : l(
                              "确认并预合成两条回答",
                              "Confirm and prepare both replies",
                            )}
                      </button>
                    </section>
                  )}
              </div>
            ) : (
              <div className="mobileCard prepSource">
                <Icon name="library" size={22} />
                <div>
                  <strong>
                    {pinnedDoc?.title ||
                      l("自动检索知识库", "Auto-search library")}
                  </strong>
                  <p className="emptyText">
                    {l(
                      "备稿会标注引用的原文，方便你核对。",
                      "Check the source passages alongside your draft.",
                    )}
                  </p>
                </div>
                <button type="button" onClick={() => nav("library")}>
                  {l("选资料", "Choose")}
                </button>
              </div>
            )}
          </div>
        )}

        {page === "tasks" && (
          <TasksPage store={tasks} l={l} docs={docs} open={open} />
        )}
        {page === "library" && (
          <MobileLibrary
            tasks={tasks.items}
            docs={docs}
            pinnedId={s.pinned}
            working={s.working}
            pending={pending}
            l={l}
            fail={fail}
            open={open}
            select={(id) => {
              prefs({ pinned: s.pinned === id ? "" : id });
              if (s.pinned !== id) nav("session");
            }}
            idle={s.phase === "idle"}
          />
        )}

        {page === "settings" && (
          <div className="mobileStack">
            <section className="mobileCard settingsGroup">
              <h2>{l("语音与模型服务", "Speech & Model")}</h2>
              <fieldset disabled={s.phase !== "idle"}>
                <div className="fieldBlock">
                  <span className="fieldLabel">
                    {l(
                      "DeepSeek 转写、回复与播报",
                      "DeepSeek transcription, replies and speech",
                    )}
                  </span>
                  <small className="fieldHint">
                    {l(
                      "每段人声会在筛选前上传给 DeepSeek。停顿后分段转写，通过筛选后显示。建议和试听文字也会发给 DeepSeek 合成语音。共用一把密钥，按量计费。",
                      "Speech segments are sent to DeepSeek before filtering. Text appears after a pause and relevance check. Cues and previews are sent for speech synthesis. One key, metered usage.",
                    )}
                  </small>
                </div>

                <div className="keyRow">
                  <div>
                    <span className="fieldLabel">
                      {l("模型服务", "Model provider")}
                    </span>
                    <small className="fieldHint">
                      DeepSeek ·{" "}
                      {s.key
                        ? l("已配置密钥", "Configured")
                        : l("未配置", "Not set")}
                    </small>
                  </div>
                  <button
                    type="button"
                    className={`keyButton ${s.key ? "" : "needsKey"}`}
                    onClick={() => void cmd("key")}
                  >
                    {s.key
                      ? l("更改密钥", "Change key")
                      : l("配置 API Key", "Set API key")}
                  </button>
                </div>
              </fieldset>
            </section>

            <section className="mobileCard settingsGroup">
              <h2>{t("speakingPreferences")}</h2>
              {s.hermes && (
                <>
                  <label className="optionRow hermesToggle">
                    <input
                      type="checkbox"
                      checked={!!s.styleOptIn}
                      disabled={s.phase !== "idle"}
                      onChange={(e) => prefs({ styleOptIn: e.target.checked })}
                    />
                    {l(
                      "让 Hermes 会后提取偏好",
                      "Ask Hermes for preferences after meetings",
                    )}
                  </label>
                  <small className="fieldHint">
                    {l(
                      "开启后，新会话结束时会把筛选出的原句发给 DeepSeek。可能误选他人发言，核对保存后才生效。关闭将清除未处理和未确认的偏好。",
                      "New meetings only. When idle, Hermes sends a locally screened style statement to DeepSeek. Screening may miss preferences or select another speaker. Review and save to apply. Turning this off clears queued and unconfirmed items.",
                    )}
                  </small>
                </>
              )}
              <Styles
                key={String(!!s.styleOptIn)}
                cue={s.phase === "idle" ? s.cue : ""}
                ui={s.ui}
                l={l}
                fail={fail}
                currentScene={s.scene}
                outputLang={s.lang}
                optedIn={!!s.styleOptIn}
                revision={s.revision}
              />
            </section>

            {s.phase === "idle" && <Diagnostics l={l} fail={fail} />}
            <LicenseInfo language={s.ui} embedded />
            {s.version && (
              <small className="appVersion">
                TingCue {s.version} · {s.hermes ? "Hermes Probe" : "Lite"}
              </small>
            )}

            <p className="privacyNote">
              {l(
                "默认在本机保存每场原音，可在开始前关闭。降噪只作用于转写，可能削弱轻声，金额复核或降噪失败时会上传原音。候选转写和会议上下文会发给 DeepSeek 筛选，生成提示时还会使用表达偏好。通过筛选的转写和笔记保存在本机。",
                "Each meeting defaults to saving audio locally. Turn this off before starting if needed. Denoising only affects transcription and may attenuate quiet speech. Amount checks and fallback use original audio. Candidate transcripts and meeting context go to DeepSeek for filtering. Cues also use speaking preferences. Accepted transcripts and notes stay on this device.",
              )}
            </p>
          </div>
        )}
      </main>

      <nav className="mobileTabBar" aria-label={l("主导航", "Main navigation")}>
        {tabs.map((tb) => (
          <button
            type="button"
            key={tb.id}
            className="mobileTabBtn"
            aria-current={
              tb.id === (page === "prep" ? "session" : page)
                ? "page"
                : undefined
            }
            onClick={() => nav(tb.id)}
          >
            <Icon name={tb.id} size={23} />
            <span>{tb.label}</span>
          </button>
        ))}
      </nav>

      {reader && (
        <Sheet
          key={reader.id}
          title={reader.title}
          close={() => read(null)}
          variant="reader"
          back={l("返回", "Back")}
        >
          <div className="recordingReader">
            {reader.recording && (
              <RecordingPanel
                key={reader.id}
                id={reader.id}
                audio={reader.recording}
                autoPlay={reader.autoPlay}
                en={s.ui === "en"}
                idle={idle}
                fail={fail}
                deleted={() => void open(reader.id)}
              />
            )}
            {reader.kind === "meeting" && (
              <h3 className="detailTitle">
                <Icon name="reply" size={17} />
                {l("会议摘要", "Summary")}
              </h3>
            )}
            <p className="readerText">
              {reader.text.slice(0, reader.offset)}
              {reader.length > 0 && (
                <mark>
                  {reader.text.slice(
                    reader.offset,
                    reader.offset + reader.length,
                  )}
                </mark>
              )}
              {reader.text.slice(reader.offset + reader.length)}
            </p>

            {(reader.kind === "meeting" || reader.recording) && (
              <section className="relatedTasks">
                <div className="relatedHead">
                  <h3 className="detailTitle">
                    <Icon name="tasks" size={17} />
                    {l("关联待办", "Tasks")}
                  </h3>
                  <button onClick={() => tasks.add(reader.id)}>
                    <Icon name="plus" size={15} />
                    {l("添加待办", "Add task")}
                  </button>
                </div>
                {tasks.items
                  .filter((item) => item.meeting === reader.id)
                  .map((item) => (
                    <TaskRow key={item.id} item={item} store={tasks} l={l} />
                  ))}
              </section>
            )}
            <SourceHistory
              key={reader.id + "-" + reader.updated}
              source={
                reader.recording?.turns.length &&
                reader.transcript?.length === reader.recording.turns.length &&
                reader.recording.turns.every(
                  (turn, i) => turn.text === reader.transcript?.[i],
                )
                  ? { ...reader, transcript: undefined }
                  : reader
              }
              l={l}
              refresh={() => open(reader.id)}
              fail={fail}
            />
          </div>
        </Sheet>
      )}
      {tasks.editor && <TaskEditor store={tasks} docs={docs} l={l} />}
    </div>
  );
}

function MeetingOptions({
  current,
  docs,
  l,
  save,
}: {
  current: MobileState;
  docs: Doc[];
  l: PickText;
  save: (v: { pinned: string; topic: string }) => void;
}) {
  const [open, show] = useState(false);
  const [topic, setTopic] = useState(current.topic);
  const [pinned, setPinned] = useState(current.pinned);
  const t = translator(current.ui);
  const label = l("会话选项", "Session options");
  const missing =
    !!pinned &&
    !docs.some(
      (d) => d.id === pinned && d.enabled !== false && d.kind !== "recording",
    );
  return (
    <>
      <button
        type="button"
        className="pinnedPill"
        aria-haspopup="dialog"
        aria-expanded={open}
        onClick={() => {
          setTopic(current.topic);
          setPinned(current.pinned);
          show(true);
        }}
      >
        <Icon name={current.pinned ? "pin" : "settings"} size={16} />
        {label}
      </button>
      {open && (
        <Sheet
          title={label}
          hint={l(
            "填写主题或选择资料，帮助 AI 理解这场对话。",
            "Add context to guide suggestions for your conversation.",
          )}
          back={l("关闭", "Close")}
          close={() => show(false)}
        >
          <label className="fieldBlock">
            <span className="fieldLabel">{t("topic")}</span>
            <input
              maxLength={100}
              value={topic}
              placeholder={t("topicHint")}
              onChange={(e) => setTopic(e.target.value)}
            />
          </label>

          <Picker
            l={l}
            label={t("reference")}
            value={pinned}
            onChange={setPinned}

            options={[
              {
                value: "",
                label: l("按问题自动检索", "Search by question"),
                icon: "search",
                hint: l(
                  "从知识库查找相关内容",
                  "Find relevant content in your library",
                ),
              },
              ...docs
                .filter((d) => d.kind !== "recording" && d.enabled !== false)
                .map((d) => ({
                  value: d.id,
                  label: d.title,
                  hint: d.project || d.excerpt.slice(0, 85),
                })),
            ]}
          />

          {missing && (
            <small role="status">
              {l(
                "资料已不可用，请重新选择。",
                "This source is unavailable. Choose another.",
              )}
            </small>
          )}
          <div className="sheetActions">
            <button type="button" onClick={() => show(false)}>
              {l("取消", "Cancel")}
            </button>
            <button
              type="button"
              disabled={missing}
              className="applyMeeting"
              onClick={() => {
                if (pinned !== current.pinned || topic.trim() !== current.topic)
                  save({ topic: topic.trim(), pinned });
                show(false);
              }}
            >
              {l("完成", "Done")}
            </button>
          </div>
        </Sheet>
      )}
    </>
  );
}

interface Candidate {
  id: string;
  title: string;
  text: string;
  sample?: string;
  scene?: StyleRule["scene"];
  lang?: StyleRule["lang"];
}

interface StyleRule {
  text: string;
  scene: MobileState["scene"] | "";
  lang: MobileState["lang"] | "";
}

function Styles({
  currentScene,
  outputLang,
  optedIn,
  revision,
  cue,
  ui,
  l,
  fail,
}: {
  currentScene: MobileState["scene"];
  outputLang: MobileState["lang"];
  optedIn: boolean;
  revision: number;
  cue: string;
  ui: "en" | "zh";
  l: PickText;
  fail: (v: string) => void;
}) {
  const [items, setItems] = useState<StyleRule[]>([]);
  const [scene, setScene] = useState<StyleRule["scene"]>("");
  const [lang, setLang] = useState<StyleRule["lang"]>("");
  function scope(rule?: StyleRule) {
    setScene(rule?.scene ?? "");
    setLang(rule?.lang ?? "");
  }
  const [candidates, setCandidates] = useState<Candidate[]>([]);
  const [selected, setSelected] = useState("");

  useEffect(() => {
    let current = true;
    if (!optedIn) {
      setCandidates([]);
      return;
    }
    void native<Candidate[]>("candidates")
      .then((v) => {
        if (current) setCandidates(v);
      })
      .catch((e: Error) => fail(e.message));
    return () => {
      current = false;
    };
  }, [optedIn, revision, fail]);
  const [adding, setAdding] = useState(false);
  const [old, setOld] = useState("");
  const [text, setText] = useState("");
  const [busy, setBusy] = useState(false);
  const t = translator(ui);

  useEffect(() => {
    void native<StyleRule[]>("prefs", { details: true })
      .then(setItems)
      .catch((e: Error) => fail(e.message));
  }, [fail]);

  async function change(prev: string, next: string) {
    setBusy(true);
    try {
      const candidate = next && !prev ? selected : "";
      setItems(
        await native<StyleRule[]>("pref", {
          old: prev,
          text: next,
          candidate,
          scene,
          lang,
          details: true,
        }),
      );
      setSelected("");
      scope();
      if (candidate)
        setCandidates((rows) =>
          rows.filter(
            (row) =>
              row.text !== candidates.find((v) => v.id === candidate)?.text,
          ),
        );
      setText("");
      setOld("");
      setAdding(false);
    } catch (e) {
      fail((e as Error).message);
    } finally {
      setBusy(false);
    }
  }

  return (
    <fieldset disabled={busy} className="prefEditor">
      {candidates.length > 0 && (
        <div className="prefList">
          <strong>{l("待确认 · 尚未使用", "Pending · not in use")}</strong>
          {candidates.map((v) => (
            <div key={v.id} className="prefRow">
              <small>{v.title}</small>
              <small>{l("说话人未经确认", "Speaker not verified")}</small>
              {v.sample && (
                <details>
                  <summary>
                    {l("核对转写原句", "Check original transcript")}
                  </summary>
                  <p>{v.sample}</p>
                </details>
              )}
              <p>{v.text}</p>
              <div className="prefActions">
                <button
                  type="button"
                  onClick={() => {
                    setOld("");
                    setSelected(v.id);
                    setScene(v.scene || currentScene);
                    setLang(v.lang || outputLang);
                    setText(v.text);
                  }}
                >
                  {l("查看并编辑", "Review and edit")}
                </button>
                <button
                  type="button"
                  onClick={() => {
                    setBusy(true);
                    void native<Candidate[]>("dismissCandidate", { id: v.id })
                      .then((rows) => {
                        setCandidates(rows);
                        if (selected === v.id) {
                          setSelected("");
                          scope();
                          setText("");
                        }
                      })
                      .catch((e: Error) => fail(e.message))
                      .finally(() => setBusy(false));
                  }}
                >
                  {l("忽略", "Dismiss")}
                </button>
              </div>
            </div>
          ))}
        </div>
      )}
      {items.length > 0 && (
        <div className="prefList">
          {items.map((v) => (
            <div className="prefRow" key={v.text}>
              <small className="fieldHint">
                {v.scene ? t(v.scene) : l("所有场景", "All scenarios")} ·{" "}
                {v.lang
                  ? v.lang === "zh"
                    ? "中文"
                    : "English"
                  : l("中英文", "Both languages")}
                {(!v.scene || currentScene === v.scene) &&
                (!v.lang || outputLang === v.lang)
                  ? l(" · 当前适用", " · Active")
                  : l(" · 当前不适用", " · Inactive")}
              </small>
              <p>{v.text}</p>
              <div className="prefActions">
                <button
                  type="button"
                  onClick={() => {
                    setSelected("");
                    setOld(v.text);
                    setText(v.text);
                    scope(v);
                  }}
                >
                  {t("editPreference")}
                </button>
                <ConfirmAction
                  l={l}
                  label={t("forgetPreference")}
                  title={l("忘记这条偏好？", "Forget this preference?")}
                  hint={v.text}
                  confirm={l("确认忘记", "Confirm removal")}
                  onConfirm={() => void change(v.text, "")}
                />
              </div>
            </div>
          ))}
        </div>
      )}
      {adding || old || selected || text ? (
        <>
          <label className="fieldBlock">
            <span className="fieldLabel">{t("speakingStyle")}</span>
            <textarea
              rows={2}
              maxLength={1375}
              value={text}
              onChange={(e) => setText(e.target.value)}
              placeholder={t("styleExample")}
            />
          </label>
          <div className="twoColFields">
            <Picker
              l={l}
              label={l("适用场景", "Use in")}
              value={scene}
              onChange={(v) => setScene(v as StyleRule["scene"])}
              options={[
                {
                  value: "",
                  label: l("所有场景", "All scenarios"),
                  icon: "session",
                },
                ...sceneOptions(ui),
              ]}
            />
            <Picker
              l={l}
              label={l("适用的提示语言", "Cue language")}
              value={lang}
              onChange={(v) => setLang(v as StyleRule["lang"])}
              options={[
                {
                  value: "",
                  label: l("中英文", "Both languages"),
                  icon: "globe",
                },
                ...languages,
              ]}
            />
          </div>
          <div className="inlineActions">
            <button
              type="button"
              className="emeraldBtn"
              disabled={!text.trim()}
              onClick={() => void change(old, text.trim())}
            >
              {t("rememberStyle")}
            </button>
            <button
              type="button"
              onClick={() => {
                setOld("");
                setAdding(false);
                setText("");
                setSelected("");
                scope();
              }}
            >
              {l("取消", "Cancel")}
            </button>
          </div>
        </>
      ) : (
        <div className="inlineActions">
          <button
            className="addStyle"
            type="button"
            onClick={() => setAdding(true)}
          >
            <Icon name="plus" size={18} />
            {l("添加发言偏好", "Add a preference")}
          </button>
          {cue && (
            <button
              type="button"
              onClick={() => {
                setBusy(true);
                void native<string>("suggest", { sample: cue })
                  .then((v) => {
                    setSelected("");
                    setOld("");
                    scope();
                    setText(v);
                  })
                  .catch((e: Error) => fail(e.message))
                  .finally(() => setBusy(false));
              }}
            >
              {l("从这一句提取偏好", "Suggest from this cue")}
            </button>
          )}
        </div>
      )}
    </fieldset>
  );
}
