import { Diagnostics, listeningLabel } from "./Diagnostics";
import {
  RecordingPanel,
  clockTime,
  type RecordingInfo,
} from "./RecordingPanel";
import { useCallback, useEffect, useState } from "react";
import { translator, words, type Message } from "../../shared/i18n";
import { scenarios, type Preparation } from "../../shared/types";
import { native, type MobileState, type Doc, type MobileRef } from "./bridge";
import "./mobile.css";

const errors: Record<string, [string, string]> = {
  diagnosticsSaved: ["已保存诊断文件。", "Diagnostics saved."],
  noKey: [
    "请先在会话设置中填写 DeepSeek API Key。",
    "Set your DeepSeek API key in Session settings.",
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
  styleLong: [
    "偏好总长度最多 1375 字。",
    "Preferences allow up to 1375 characters in total.",
  ],
  stale: ["偏好已被修改，请重新打开。", "This preference changed. Reopen it."],
  voiceFailed: [
    "内置语音合成失败，请重试。",
    "The built-in voice could not synthesize this cue. Try again.",
  ],
  audioFailed: [
    "播放失败，请检查手机的媒体输出后重试。",
    "Playback failed. Check your media output and try again.",
  ],
  voiceLoading: ["正在准备内置语音…", "Preparing the built-in voice…"],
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
type MobileTab = "session" | "prep" | "library" | "settings";

const waveBars = Array.from({ length: 24 }, (_, i) => i);

export function MobileApp() {
  const [s, set] = useState<MobileState>();
  const [error, fail] = useState("");
  const [page, nav] = useState<MobileTab>("session");
  const [docs, setDocs] = useState<Doc[]>([]);
  const [keepAudio, keep] = useState(false);
  const [pending, setPending] = useState(0);
  const [preparation, prep] = useState<Preparation>();
  const [preparing, setPreparing] = useState(false);
  const [reader, read] = useState<{
    id: string;
    recording?: RecordingInfo;
    title: string;
    text: string;
    offset: number;
    length: number;
  } | null>(null);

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
    if (s?.phase !== "idle") keep(false);
  }, [s?.phase]);
  useEffect(() => {
    if (s?.phase !== "active") return;
    const timer = window.setInterval(refresh, 1000);
    return () => window.clearInterval(timer);
  }, [s?.phase, refresh]);
  const ready = !!s;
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
  }, [s?.revision, s?.phase, page, ready]);

  useEffect(() => {
    prep(undefined);
  }, [s?.scene, s?.lang, s?.topic, s?.pinned]);

  if (!s) {
    return (
      <div className="mobileApp mobileBoot">
        <div className="bootCard">
          <div className="brandMark" aria-hidden="true">
            <b />
            <b />
            <b />
            <b />
          </div>
          <h1>TingCue Lite</h1>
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

  const pendingTranscript = s.lines.some((line) => line.asr === "pending");
  const acceptedLines = s.lines.filter(
    (line) => line.asr !== "pending" && line.asr !== "unscreened",
  );
  const code = error || s.notice;
  const message =
    code in errors
      ? l(...errors[code])
      : Object.hasOwn(words, code)
        ? t(code as Message)
        : code;

  async function open(id: string, offset = 0, length = 0) {
    try {
      const d = await native<{
        title: string;
        text: string;
        recording?: RecordingInfo;
      } | null>("read", {
        id,
      });
      if (d) read({ ...d, id, offset, length });
    } catch (e) {
      fail((e as Error).message);
    }
  }

  async function prepare() {
    setPreparing(true);
    fail("");
    try {
      prep(await native<Preparation>("prepare"));
    } catch (e) {
      fail((e as Error).message);
    } finally {
      setPreparing(false);
    }
  }

  const pinnedDoc = docs.find((d) => d.id === s.pinned);
  const langRoute = `${s.speechLang === "zh" ? "中" : "EN"} → ${s.lang === "zh" ? "中" : "EN"}`;

  const tabs: { id: MobileTab; label: string }[] = [
    { id: "session", label: l("聆听", "Live") },
    { id: "prep", label: l("备稿", "Prep") },
    { id: "library", label: t("library") },
    { id: "settings", label: l("设置", "Settings") },
  ];

  return (
    <div className="mobileApp" data-phase={s.phase}>
      <header className="mobileHead">
        <div className="mobileBrand">
          <i className="brandMark" aria-hidden="true">
            <b />
            <b />
            <b />
            <b />
          </i>
          <strong>TingCue</strong>
          <span className="liteBadge">Lite</span>
        </div>
        <div className="headActions">
          {pinnedDoc && (
            <button
              type="button"
              className="pinnedPill"
              onClick={() => nav("settings")}
            >
              {l("已固定资料", "Pinned")}
            </button>
          )}
          <select
            className="langSelect"
            aria-label="Interface language"
            value={s.ui}
            onChange={(e) => prefs({ ui: e.target.value })}
          >
            <option value="zh">中文</option>
            <option value="en">EN</option>
          </select>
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
              <div className="stageTop">
                <span className={`stageChip ${s.phase}`}>
                  <i className="stageDot" aria-hidden="true" />
                  {t(s.phase)}
                </span>
                <span className="outputBadge">
                  {l("当前媒体输出", "Media output")}
                </span>
              </div>

              <div className="stageContext">
                <button
                  type="button"
                  className="contextPill"
                  onClick={() => nav("settings")}
                >
                  {t(s.scene)}
                </button>
                <button
                  type="button"
                  className="contextPill mono"
                  onClick={() => nav("settings")}
                >
                  {langRoute}
                </button>
                {s.topic && (
                  <button
                    type="button"
                    className="contextPill accent"
                    onClick={() => nav("settings")}
                  >
                    # {s.topic}
                  </button>
                )}
              </div>

              <div
                className="stageWave"
                data-voice={s.listening === "SPEECH"}
                aria-hidden="true"
              >
                {waveBars.map((i) => (
                  <span
                    key={i}
                    className="stageWaveBar"
                    style={{
                      animationDelay: `${(i % 7) * 0.14}s`,
                    }}
                  />
                ))}
              </div>

              {s.phase === "active" && s.listening && (
                <div className="listeningStatus">
                  <span
                    data-warn={["NO_FRAMES", "BEHIND", "ZERO"].includes(
                      s.listening,
                    )}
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
              <div className="cueBox">
                <div className="cueMeta">
                  <small>{l("耳机直出建议", "In-ear spoken cue")}</small>
                  {s.delay !== null && (
                    <small className="cueDelay">
                      {t("playerDelay")} · {s.delay.toFixed(2)}s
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
                      : s.phase === "active" && acceptedLines.length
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
                        onClick={() => void open(r.id, r.offset, r.text.length)}
                      >
                        {r.title} · {l("第", "p.")}
                        {r.page}
                        {l("页", "")}
                      </button>
                    ))}
                  </div>
                )}
              </div>

              {s.phase === "idle" ? (
                <label className="keepAudio">
                  <input
                    type="checkbox"
                    checked={keepAudio}
                    onChange={(e) => keep(e.target.checked)}
                  />
                  {l("保留本场录音", "Save this meeting’s audio")}
                </label>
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
              {s.phase === "idle" && keepAudio && (
                <small>
                  {l(
                    "完整原音会包含环境声，转写和笔记按内容筛选。",
                    "Full audio includes background sound. Transcripts and notes are filtered.",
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
                      s.phase === "idle" ? { keepAudio } : undefined,
                    )
                  }
                >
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
                    {l("试听播报", "Test audio")}
                  </button>
                )}
              </div>
            </section>

            <section className="mobileCard transcriptCard">
              <div className="cardHead">
                <h2>{t("transcript")}</h2>
                <span className="countBadge">{acceptedLines.length}</span>
              </div>
              <div className="transcriptStream">
                {s.lines.slice(-20).map((v, i) => (
                  <div key={i} className={`bubbleRow role-${v.role}`}>
                    <div className="bubbleMeta">
                      <span>{t(v.role)}</span>
                      {v.asr && (
                        <span className={`asrTag asr-${v.asr}`}>
                          {v.asr === "pending"
                            ? l("正在筛选", "Checking relevance")
                            : v.asr === "unscreened"
                              ? l(
                                  "筛选失败 · 未保存",
                                  "Screening failed · Not saved",
                                )
                              : v.asr === "cloud"
                                ? l("云端定稿", "Cloud final")
                                : l("本机兜底", "Local fallback")}
                        </span>
                      )}
                    </div>
                    <p className="bubbleText">{v.text}</p>
                  </div>
                ))}
                {s.partial && (
                  <div className="bubbleRow role-room isDraft">
                    <div className="bubbleMeta">
                      <span>{t("streamingDraft")}</span>
                    </div>
                    <p className="bubbleText">{s.partial}</p>
                  </div>
                )}
                {!s.lines.length && !s.partial && (
                  <p className="emptyText">{t("emptyFeed")}</p>
                )}
              </div>
            </section>
          </div>
        )}

        {page === "prep" && (
          <div className="mobileStack">
            <section className="mobileCard">
              <h2>{l("会前准备 · Hermes", "Pre-meeting Prep · Hermes")}</h2>
              <p className="cardDesc">
                {l(
                  "基于选中或召回的历史笔记，提前生成开场白与可能遇到的追问。",
                  "Draft an opening and likely follow-ups from your selected or recalled notes.",
                )}
              </p>
              <button
                type="button"
                className="darkBtn fullWidth"
                disabled={preparing || s.phase !== "idle"}
                onClick={() => void prepare()}
              >
                {preparing
                  ? l("正在准备…", "Preparing…")
                  : l("根据笔记准备发言", "Prepare from notes")}
              </button>
            </section>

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
                    <details className="quoteDetails">
                      <summary>
                        {preparation.sources[v.source - 1]?.title ??
                          l("原文出处", "Source")}
                      </summary>
                      <blockquote>{v.quote}</blockquote>
                    </details>
                  </section>
                ))}
              </div>
            ) : (
              <div className="mobileCard emptyCard">
                <p className="emptyText">
                  {l(
                    "点击上方按钮，结合本机知识库生成带原文出处的发言准备。",
                    "Tap above to generate a source-backed opening and follow-ups.",
                  )}
                </p>
              </div>
            )}
          </div>
        )}

        {page === "library" && (
          <Library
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
              <h2>{t("setup")}</h2>
              <fieldset disabled={s.phase !== "idle"}>
                <div className="fieldBlock">
                  <span className="fieldLabel">{t("scene")}</span>
                  <div className="segmentGrid">
                    {scenarios.map((v) => (
                      <button
                        type="button"
                        key={v}
                        className={`segmentBtn ${s.scene === v ? "isSelected" : ""}`}
                        onClick={() => prefs({ scene: v })}
                      >
                        {t(v)}
                      </button>
                    ))}
                  </div>
                </div>

                <div className="twoColFields">
                  <label className="fieldBlock">
                    <span className="fieldLabel">
                      {l("现场发言语言", "Spoken language")}
                    </span>
                    <select
                      value={s.speechLang}
                      onChange={(e) => prefs({ speechLang: e.target.value })}
                    >
                      <option value="zh">
                        {l("普通话（中英混）", "Mandarin (+ EN)")}
                      </option>
                      <option value="en">English</option>
                    </select>
                  </label>

                  <label className="fieldBlock">
                    <span className="fieldLabel">{t("output")}</span>
                    <select
                      value={s.lang}
                      onChange={(e) => prefs({ lang: e.target.value })}
                    >
                      <option value="zh">中文</option>
                      <option value="en">English</option>
                    </select>
                  </label>
                </div>

                <label className="fieldBlock">
                  <span className="fieldLabel">{t("topic")}</span>
                  <input
                    maxLength={100}
                    value={s.topic}
                    placeholder={t("topicHint")}
                    onChange={(e) => prefs({ topic: e.target.value })}
                  />
                </label>

                <label className="fieldBlock">
                  <span className="fieldLabel">{t("reference")}</span>
                  <select
                    value={s.pinned}
                    onChange={(e) => prefs({ pinned: e.target.value })}
                  >
                    <option value="">
                      {l("按问题自动检索", "Search by question")}
                    </option>
                    {docs
                      .filter((d) => d.kind !== "recording")
                      .map((d) => (
                        <option key={d.id} value={d.id}>
                          {d.title}
                        </option>
                      ))}
                  </select>
                </label>
              </fieldset>
            </section>

            <section className="mobileCard settingsGroup">
              <h2>{l("语音与模型服务", "Speech & Model")}</h2>
              <fieldset disabled={s.phase !== "idle"}>
                <label className="fieldBlock">
                  <span className="fieldLabel">
                    {l("转写方式", "Transcription")}
                  </span>
                  <select
                    value={s.cloudAsr ? "cloud" : "local"}
                    onChange={(e) =>
                      prefs({ cloudAsr: e.target.value === "cloud" })
                    }
                  >
                    <option value="local">
                      {l("仅本机转写", "On-device only")}
                    </option>
                    <option value="cloud">
                      {l(
                        "本机实时字幕 + DeepSeek 逐句定稿",
                        "Live on device + DeepSeek final transcript",
                      )}
                    </option>
                  </select>
                  {s.cloudAsr && (
                    <small className="fieldHint">
                      {l(
                        "聆听时，每句话的原音会发给 DeepSeek 转写，按音频时长计费。",
                        "While listening, each spoken segment is sent to DeepSeek and billed by audio duration.",
                      )}
                    </small>
                  )}
                </label>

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
              <Styles cue={s.cue} ui={s.ui} l={l} fail={fail} />
            </section>

            {s.phase === "idle" && <Diagnostics l={l} fail={fail} />}
            <p className="privacyNote">
              {l(
                "原音默认不保存。候选转写和会议上下文会发给 DeepSeek 筛选，生成提示时还会使用表达偏好。通过筛选的转写和笔记保存在本机。",
                "Audio saving is off by default. Candidate transcripts and meeting context go to DeepSeek for filtering. Cues also use speaking preferences. Accepted transcripts and notes stay on this device.",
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
            aria-current={tb.id === page ? "page" : undefined}
            onClick={() => nav(tb.id)}
          >
            <span>{tb.label}</span>
          </button>
        ))}
      </nav>

      {reader && (
        <div className="readerCover" onClick={() => read(null)}>
          <section
            className="readerPane"
            role="dialog"
            aria-modal="true"
            onClick={(e) => e.stopPropagation()}
          >
            <div className="readerHead">
              <h2>{reader.title}</h2>
              <button type="button" onClick={() => read(null)}>
                {l("返回", "Back")}
              </button>
            </div>
            <div className="recordingReader">
              <p className="readerText">
                {reader.text.slice(0, reader.offset)}
                {reader.length > 0 && (
                  <mark
                    ref={(node) => node?.scrollIntoView({ block: "center" })}
                  >
                    {reader.text.slice(
                      reader.offset,
                      reader.offset + reader.length,
                    )}
                  </mark>
                )}
                {reader.text.slice(reader.offset + reader.length)}
              </p>
              {reader.recording && (
                <RecordingPanel
                  key={reader.id}
                  id={reader.id}
                  audio={reader.recording}
                  en={s.ui === "en"}
                  idle={s.phase === "idle"}
                  fail={fail}
                  deleted={() => void open(reader.id)}
                />
              )}
            </div>
          </section>
        </div>
      )}
    </div>
  );
}

function Styles({
  cue,
  ui,
  l,
  fail,
}: {
  cue: string;
  ui: "en" | "zh";
  l: PickText;
  fail: (v: string) => void;
}) {
  const [items, setItems] = useState<string[]>([]);
  const [old, setOld] = useState("");
  const [text, setText] = useState("");
  const [busy, setBusy] = useState(false);
  const t = translator(ui);

  useEffect(() => {
    void native<string[]>("prefs")
      .then(setItems)
      .catch((e: Error) => fail(e.message));
  }, [fail]);

  async function change(prev: string, next: string) {
    setBusy(true);
    try {
      setItems(await native<string[]>("pref", { old: prev, text: next }));
      setText("");
      setOld("");
    } catch (e) {
      fail((e as Error).message);
    } finally {
      setBusy(false);
    }
  }

  return (
    <fieldset disabled={busy} className="prefEditor">
      {items.length > 0 && (
        <div className="prefList">
          {items.map((v) => (
            <div className="prefRow" key={v}>
              <p>{v}</p>
              <div className="prefActions">
                <button
                  type="button"
                  onClick={() => {
                    setOld(v);
                    setText(v);
                  }}
                >
                  {t("editPreference")}
                </button>
                <button type="button" onClick={() => void change(v, "")}>
                  {t("forgetPreference")}
                </button>
              </div>
            </div>
          ))}
        </div>
      )}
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
      <div className="inlineActions">
        <button
          type="button"
          className="emeraldBtn"
          disabled={!text.trim()}
          onClick={() => void change(old, text.trim())}
        >
          {t("rememberStyle")}
        </button>
        {cue && (
          <button
            type="button"
            onClick={() => {
              setBusy(true);
              void native<string>("suggest", { sample: cue })
                .then((v) => {
                  setOld("");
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
    </fieldset>
  );
}

function Library({
  docs,
  pinnedId,
  working,
  pending,
  l,
  fail,
  open,
  select,
  idle,
}: {
  docs: Doc[];
  pinnedId: string;
  working: number;
  pending: number;
  l: PickText;
  fail: (e: string) => void;
  open: (id: string, offset?: number, len?: number) => void;
  select: (id: string) => void;
  idle: boolean;
}) {
  const [search, setSearch] = useState("");
  const [hits, setHits] = useState<MobileRef[]>([]);
  const [title, setTitle] = useState("");
  const [body, setBody] = useState("");
  const [remove, del] = useState("");
  const [writing, write] = useState(false);

  useEffect(() => {
    if (!search.trim()) {
      setHits([]);
      return;
    }
    let valid = true;
    const timer = setTimeout(() => {
      void native<MobileRef[]>("search", { q: search })
        .then((v) => {
          if (valid) setHits(v);
        })
        .catch((e: Error) => fail(e.message));
    }, 120);
    return () => {
      valid = false;
      clearTimeout(timer);
    };
  }, [search, docs, fail]);

  const action = (m: string, p?: Record<string, unknown>) =>
    native(m, p).catch((e: Error) => fail(e.message));

  return (
    <div className="mobileStack">
      <section className="mobileCard">
        <label className="fieldBlock">
          <span className="fieldLabel">
            {l("搜索原文", "Search notes and files")}
          </span>
          <input
            type="search"
            value={search}
            placeholder={l("搜索标题或正文段落…", "Search titles or passages…")}
            onChange={(e) => setSearch(e.target.value)}
          />
        </label>

        <div className="inlineActions">
          <button
            type="button"
            onClick={() => void action("import")}
            disabled={working > 0}
          >
            {working
              ? l("正在导入…", "Importing…")
              : l("导入 TXT / PDF", "Import TXT / PDF")}
          </button>
          <button
            type="button"
            className="emeraldBtn"
            onClick={() => write(!writing)}
          >
            {l("写笔记", "Write a note")}
          </button>
        </div>

        {pending > 0 && (
          <div className="pendingBanner">
            <span>
              {l("待整理会话", "Pending meetings")} · {pending}
            </span>
            <button type="button" onClick={() => void action("retry")}>
              {l("重试", "Retry")}
            </button>
          </div>
        )}

        {writing && (
          <form
            className="noteComposer"
            onSubmit={(e) => {
              e.preventDefault();
              void native("saveNote", {
                title: title.trim(),
                text: body.trim(),
              })
                .then(() => {
                  setTitle("");
                  setBody("");
                  write(false);
                })
                .catch((err: Error) => fail(err.message));
            }}
          >
            <label className="fieldBlock">
              <span className="fieldLabel">{l("标题", "Title")}</span>
              <input
                maxLength={180}
                required
                value={title}
                onChange={(e) => setTitle(e.target.value)}
              />
            </label>
            <label className="fieldBlock">
              <span className="fieldLabel">{l("正文", "Note")}</span>
              <textarea
                rows={4}
                required
                value={body}
                onChange={(e) => setBody(e.target.value)}
              />
            </label>
            <button
              type="submit"
              className="darkBtn"
              disabled={!title.trim() || !body.trim()}
            >
              {l("保存", "Save")}
            </button>
          </form>
        )}
      </section>

      {search.trim() ? (
        <section className="mobileCard">
          {hits.length ? (
            <div className="hitList">
              {hits.map((r) => (
                <div className="hitItem" key={r.id + r.offset}>
                  <button
                    type="button"
                    className="docTitle"
                    onClick={() => open(r.id, r.offset, r.text.length)}
                  >
                    {r.title}
                  </button>
                  <p className="docExcerpt">{r.text}</p>
                </div>
              ))}
            </div>
          ) : (
            <p className="emptyText">
              {l("没有找到相关段落。", "No matching passages.")}
            </p>
          )}
        </section>
      ) : docs.length ? (
        docs.map((d) => {
          const isPinned = pinnedId === d.id;
          return (
            <article
              key={d.id}
              className={`mobileCard docCard ${isPinned ? "isPinned" : ""}`}
            >
              <button
                type="button"
                className="docTitle"
                onClick={() => open(d.id)}
              >
                {d.title}
              </button>
              <p className="docExcerpt">{d.excerpt}</p>
              <div className="docActions">
                <button
                  type="button"
                  className={isPinned ? "emeraldBtn" : "softEmeraldBtn"}
                  disabled={!idle || d.kind === "recording"}
                  onClick={() => select(d.id)}
                >
                  {isPinned
                    ? l("已带入本场", "Pinned")
                    : l("会中引用", "Use in session")}
                </button>
                <button
                  type="button"
                  className={remove === d.id ? "dangerBtn" : "ghostDangerBtn"}
                  onClick={() => {
                    if (remove === d.id) {
                      void action("delete", { id: d.id });
                      del("");
                    } else del(d.id);
                  }}
                >
                  {remove === d.id
                    ? l("确认删除", "Confirm deletion")
                    : l("删除", "Delete")}
                </button>
              </div>
            </article>
          );
        })
      ) : (
        <div className="mobileCard emptyCard">
          <p className="emptyText">
            {l(
              "可以直接开始第一场会话，也可以先添加资料。",
              "Start your first session or add reference material.",
            )}
          </p>
        </div>
      )}
    </div>
  );
}
