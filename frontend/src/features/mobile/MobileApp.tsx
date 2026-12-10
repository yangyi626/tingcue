import { useCallback, useEffect, useState } from "react";
import { translator, words, type Message } from "../../shared/i18n";
import { scenarios, type Preparation } from "../../shared/types";
import { native, type MobileState, type Doc, type MobileRef } from "./bridge";
import "./mobile.css";

const errors: Record<string, [string, string]> = {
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
  voiceFailed: ["内置语音合成失败，请重试。", "The built-in voice could not synthesize this cue. Try again."],
  audioFailed: ["播放失败，请检查手机的媒体输出后重试。", "Playback failed. Check your media output and try again."],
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
  imported: ["文件已存入本机知识库。", "File added to the device library."],
};
type PickText = (zh: string, en: string) => string;
export function MobileApp() {
  const [s, set] = useState<MobileState>();
  const [error, fail] = useState("");
  const [page, nav] = useState<"session" | "library">("session");
  const [docs, setDocs] = useState<Doc[]>([]);
  const [pending, setPending] = useState(0);
  const [preparation, prep] = useState<Preparation>();
  const [preparing, setPreparing] = useState(false);
  const [reader, read] = useState<{
    title: string;
    text: string;
    offset: number;
    length: number;
  } | null>(null);
  const refresh = useCallback(() => {
    void native<MobileState>("state")
      .then(set)
      .catch((e) => fail(e.message));
  }, []);
  useEffect(() => {
    refresh();
    window.addEventListener("tingcue-update", refresh);
    return () => window.removeEventListener("tingcue-update", refresh);
  }, [refresh]);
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
      .catch((e) => fail(e.message));
    return () => {
      active = false;
    };
  }, [s?.revision, s?.phase, page, ready]);
  useEffect(() => {
    prep(undefined);
  }, [s?.scene, s?.lang, s?.topic, s?.pinned]);
  if (!s)
    return (
      <main>
        <h1>TingCue Lite</h1>
        <p>{error || "正在启动 · Starting…"}</p>
      </main>
    );
  const state = s;
  const t = translator(s.ui);
  const l: PickText = (zh, en) => (s.ui === "zh" ? zh : en);
  const cmd = (method: string, args?: Record<string, unknown>) =>
    native(method, args).catch((e) => {
      fail(e.message);
    });
  const prefs = (patch: Record<string, string | boolean>) => {
    set({ ...state, ...patch });
    void cmd("settings", patch);
  };
  const code = error || s.notice;
  const message =
    code in errors
      ? l(...errors[code])
      : Object.hasOwn(words, code)
        ? t(code as Message)
        : code;
  async function open(id: string, offset = 0, length = 0) {
    try {
      const d = await native<{ title: string; text: string } | null>("read", {
        id,
      });
      if (d) read({ ...d, offset, length });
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
  return (
    <div className="mobileApp">
      <header className="mobileHead">
        <strong>
          TingCue <span>Lite</span>
        </strong>
        <select
          aria-label="Interface language"
          value={s.ui}
          onChange={(e) => prefs({ ui: e.target.value })}
        >
          <option value="zh">中文</option>
          <option value="en">English</option>
        </select>
      </header>
      <main>
        <nav className="mobileNav">
          {(["session", "library"] as const).map((v) => (
            <button
              key={v}
              aria-current={v === page ? "page" : undefined}
              onClick={() => nav(v)}
            >
              {t(v === "session" ? "live" : "library")}
            </button>
          ))}
        </nav>
        {message && (
          <p role="status" className="mobileNotice">
            {message}{" "}
            <button
              onClick={() => {
                fail("");
                void cmd("dismiss");
              }}
            >
              {l("关闭", "Dismiss")}
            </button>
          </p>
        )}
        {page === "session" ? (
          <>
            <div className="mobileHeading">
              <h1>{t("studio")}</h1>
              <span className={"chip " + s.phase}>{t(s.phase)}</span>
            </div>
            <section className="mobileCue">
              <small>{l("语音提示", "Spoken cue")}</small>
              <p aria-live="polite">{s.cue || t("waiting")}</p>
              {s.delay !== null && (
                <small>
                  {t("playerDelay")} · {s.delay.toFixed(2)} s
                </small>
              )}
              {s.refs.length > 0 && (
                <details>
                  <summary>
                    {l("本轮参考资料", "References for this cue")}
                  </summary>
                  {s.refs.map((r) => (
                    <button
                      key={r.id + r.offset}
                      onClick={() => void open(r.id, r.offset, r.text.length)}
                    >
                      {r.title} · {l("第", "p.")}
                      {r.page}
                      {l("页", "")}
                    </button>
                  ))}
                </details>
              )}
              <button
                className="primary"
                disabled={s.phase === "ending"}
                onClick={() => void cmd(s.phase === "idle" ? "start" : "stop")}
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
              {s.phase === "idle" && <button onClick={() => { fail(""); void cmd("previewVoice"); }}>
                {l("试听播报", "Test audio")}
              </button>}
              <small>
                {l("使用手机当前的媒体输出", "Uses your current media output")}
              </small>
            </section>
            <section className="panel settings">
              <h2>{t("setup")}</h2>
              <fieldset disabled={s.phase !== "idle"}>
                <label>
                  {l("模型服务", "Model provider")}
                  <button className="keyButton" onClick={() => void cmd("key")}>
                    DeepSeek ·{" "}
                    {s.key
                      ? l("已配置，更改密钥", "Configured · change key")
                      : l("配置 API Key", "Set API key")}
                  </button>
                </label>
                <label>
                  {t("scene")}
                  <select
                    value={s.scene}
                    onChange={(e) => prefs({ scene: e.target.value })}
                  >
                    {scenarios.map((v) => (
                      <option key={v} value={v}>
                        {t(v)}
                      </option>
                    ))}
                  </select>
                </label>
                <label>
                  {l("现场发言语言", "Spoken language")}
                  <select
                    value={s.speechLang}
                    onChange={(e) => prefs({ speechLang: e.target.value })}
                  >
                    <option value="zh">{l("普通话（支持中英混说）", "Mandarin (with English terms)")}</option>
                    <option value="en">English</option>
                  </select>
                </label>
                <label>
                  {l("转写方式", "Transcription")}
                  <select value={s.cloudAsr ? "cloud" : "local"}
                    onChange={(e) => prefs({ cloudAsr: e.target.value === "cloud" })}>
                    <option value="local">{l("仅本机转写", "On-device only")}</option>
                    <option value="cloud">{l("本机实时字幕 + DeepSeek 逐句定稿", "Live on device + DeepSeek final transcript")}</option>
                  </select>
                  {s.cloudAsr && <small>{l("聆听时，每句话的原音会发给 DeepSeek 转写，按音频时长计费。", "While listening, each spoken segment is sent to DeepSeek and billed by audio duration.")}</small>}
                </label>
                <label>
                  {t("output")}
                  <select
                    value={s.lang}
                    onChange={(e) => prefs({ lang: e.target.value })}
                  >
                    <option value="zh">中文</option>
                    <option value="en">English</option>
                  </select>
                </label>
                <label>
                  {t("topic")}
                  <input
                    maxLength={100}
                    value={s.topic}
                    placeholder={t("topicHint")}
                    onChange={(e) => prefs({ topic: e.target.value })}
                  />
                </label>
                <label>
                  {t("reference")}
                  <select
                    value={s.pinned}
                    onChange={(e) => prefs({ pinned: e.target.value })}
                  >
                    <option value="">
                      {l("按问题自动检索", "Search by question")}
                    </option>
                    {docs.map((d) => (
                      <option key={d.id} value={d.id}>
                        {d.title}
                      </option>
                    ))}
                  </select>
                </label>
                <button disabled={preparing} onClick={() => void prepare()}>
                  {preparing
                    ? l("正在准备…", "Preparing…")
                    : l("根据笔记准备发言", "Prepare from notes")}
                </button>
              </fieldset>
              {preparation && (
                <div>
                  <h3>{t("opening")}</h3>
                  {[preparation.opening, ...preparation.questions].map(
                    (v, i) => (
                      <div key={i}>
                        <p>{v.text}</p>
                        <details>
                          <summary>
                            {preparation.sources[v.source - 1]?.title}
                          </summary>
                          <blockquote>{v.quote}</blockquote>
                        </details>
                      </div>
                    ),
                  )}
                </div>
              )}
              <details>
                <summary>{t("speakingPreferences")}</summary>
                <Styles cue={s.cue} ui={s.ui} l={l} fail={fail} />
              </details>
              <p>
                {l(
                  "相关文字与偏好交给 DeepSeek 生成回复，笔记保存在本机。",
                  "Relevant text and preferences go to DeepSeek. Notes stay on this device.",
                )}
              </p>
            </section>
            <section className="panel">
              <h2>{t("transcript")}</h2>
              {s.lines.slice(-20).map((v, i) => (
                <p key={i}>
                  <small>{t(v.role)}{v.asr && " · "}{v.asr === "pending" ? l("定稿中", "Finalizing") : v.asr === "cloud" ? l("云端定稿", "Cloud transcript") : v.asr === "fallback" ? l("云端未定稿，使用本机结果", "Cloud unavailable, using local result") : ""}</small>
                  <br />
                  {v.text}
                </p>
              ))}
              {s.partial && (
                <p>
                  <small>{t("streamingDraft")}</small>
                  <br />
                  {s.partial}
                </p>
              )}
              {!s.lines.length && !s.partial && <p>{t("emptyFeed")}</p>}
            </section>
          </>
        ) : (
          <Library
            docs={docs}
            working={s.working}
            pending={pending}
            l={l}
            fail={fail}
            open={open}
            select={(id) => {
              prefs({ pinned: id });
              nav("session");
            }}
            idle={s.phase === "idle"}
          />
        )}
      </main>
      {reader && (
        <div className="readerCover">
          <section className="readerPane" role="dialog" aria-modal="true">
            <button onClick={() => read(null)}>{l("返回", "Back")}</button>
            <h2>{reader.title}</h2>
            <p>
              {reader.text.slice(0, reader.offset)}
              {reader.length > 0 && (
                <mark ref={(node) => node?.scrollIntoView({ block: "center" })}>
                  {reader.text.slice(
                    reader.offset,
                    reader.offset + reader.length,
                  )}
                </mark>
              )}
              {reader.text.slice(reader.offset + reader.length)}
            </p>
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
      .catch((e) => fail(e.message));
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
    <fieldset disabled={busy}>
      {items.map((v) => (
        <div className="prefRow" key={v}>
          <p>{v}</p>
          <button
            onClick={() => {
              setOld(v);
              setText(v);
            }}
          >
            {t("editPreference")}
          </button>{" "}
          <button onClick={() => void change(v, "")}>
            {t("forgetPreference")}
          </button>
        </div>
      ))}
      <label>
        {t("speakingStyle")}
        <textarea
          rows={2}
          maxLength={1375}
          value={text}
          onChange={(e) => setText(e.target.value)}
          placeholder={t("styleExample")}
        />
      </label>
      <button
        disabled={!text.trim()}
        onClick={() => void change(old, text.trim())}
      >
        {t("rememberStyle")}
      </button>
      {cue && (
        <button
          onClick={() => {
            setBusy(true);
            void native<string>("suggest", { sample: cue })
              .then((v) => {
                setOld("");
                setText(v);
              })
              .catch((e) => fail(e.message))
              .finally(() => setBusy(false));
          }}
        >
          {l("从这一句提取偏好", "Suggest from this cue")}
        </button>
      )}
    </fieldset>
  );
}
function Library({
  docs,
  working,
  pending,
  l,
  fail,
  open,
  select,
  idle,
}: {
  docs: Doc[];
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
        .catch((e) => fail(e.message));
    }, 120);
    return () => {
      valid = false;
      clearTimeout(timer);
    };
  }, [search, docs, fail]);
  const action = (m: string, p?: Record<string, unknown>) =>
    native(m, p).catch((e) => fail(e.message));
  return (
    <>
      <h1>{l("知识库", "Library")}</h1>
      <section className="panel settings">
        <label>
          {l("搜索原文", "Search notes and files")}
          <input
            type="search"
            value={search}
            onChange={(e) => setSearch(e.target.value)}
          />
        </label>
        <button onClick={() => void action("import")} disabled={working > 0}>
          {working
            ? l("正在导入…", "Importing…")
            : l("导入 TXT / PDF", "Import TXT / PDF")}
        </button>{" "}
        <button onClick={() => write(!writing)}>
          {l("写笔记", "Write a note")}
        </button>
        {pending > 0 && (
          <p>
            {l("待整理会话", "Pending meetings")} · {pending}{" "}
            <button onClick={() => void action("retry")}>
              {l("重试", "Retry")}
            </button>
          </p>
        )}
        {writing && (
          <form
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
                .catch((e) => fail(e.message));
            }}
          >
            <label>
              {l("标题", "Title")}
              <input
                maxLength={180}
                required
                value={title}
                onChange={(e) => setTitle(e.target.value)}
              />
            </label>
            <label>
              {l("正文", "Note")}
              <textarea
                required
                value={body}
                onChange={(e) => setBody(e.target.value)}
              />
            </label>
            <button disabled={!title.trim() || !body.trim()}>
              {l("保存", "Save")}
            </button>
          </form>
        )}
      </section>
      {search.trim() ? (
        <section className="panel">
          {hits.length
            ? hits.map((r) => (
                <div key={r.id + r.offset}>
                  <button onClick={() => open(r.id, r.offset, r.text.length)}>
                    {r.title}
                  </button>
                  <p>{r.text}</p>
                </div>
              ))
            : l("没有找到相关段落。", "No matching passages.")}
        </section>
      ) : docs.length ? (
        docs.map((d) => (
          <article key={d.id} className="panel">
            <button className="docTitle" onClick={() => open(d.id)}>
              {d.title}
            </button>
            <p>{d.excerpt}</p>
            <button disabled={!idle} onClick={() => select(d.id)}>
              {l("会中引用", "Use in session")}
            </button>{" "}
            <button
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
          </article>
        ))
      ) : (
        <p className="empty">
          {l(
            "可以直接开始第一场会话，也可以先添加资料。",
            "Start your first session or add reference material.",
          )}
        </p>
      )}
    </>
  );
}
