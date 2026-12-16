// SPDX-License-Identifier: AGPL-3.0-only
import { useEffect, useRef, useState } from "react";
import { native } from "./bridge";
import { Sheet } from "./Sheet";
import { Icon } from "./SoundArt";
import "./image-import.css";

export type ImageNote = { title: string; text: string; evidence?: string[] };
type Localize = (zh: string, en: string) => string;

export function ImageNoteFields({
  note,
  edit,
  busy,
  l,
}: {
  note: ImageNote;
  edit: (next: ImageNote) => void;
  busy: boolean;
  l: Localize;
}) {
  return (
    <>
      <label className="fieldBlock">
        <span className="fieldLabel">{l("笔记标题", "Note title")}</span>
        <input
          maxLength={180}
          disabled={busy}
          value={note.title}
          onChange={(e) => edit({ ...note, title: e.target.value })}
        />
      </label>
      <label className="fieldBlock">
        <span className="fieldLabel">{l("知识内容", "Content")}</span>
        <textarea
          rows={7}
          maxLength={25000}
          disabled={busy}
          value={note.text}
          onChange={(e) => edit({ ...note, text: e.target.value })}
        />
      </label>
      {!!note.evidence?.length && (
        <details className="imageEvidence">
          <summary>
            {l("核对原句（不入库）", "Check excerpts (not saved)")}
          </summary>
          {note.evidence.map((line, index) => (
            <blockquote key={index}>{line}</blockquote>
          ))}
        </details>
      )}
    </>
  );
}

type Source = {
  id: string;
  updated: number;
  project?: string;
  enabled?: boolean;
};
let nextTicket = 0;
export function RefineImage({
  source,
  l,
  refresh,
  idle,
  hasKey,
}: {
  source: Source;
  l: Localize;
  refresh: () => Promise<void>;
  idle: boolean;
  hasKey: boolean;
}) {
  const [shown, show] = useState(false);
  const [note, edit] = useState<ImageNote>();
  const [busy, setBusy] = useState<"send" | "save" | "">("");
  const [error, fail] = useState("");
  const pending = useRef("");
  const [confirm, ask] = useState(false);
  function cancel() {
    const ticket = pending.current;
    pending.current = "";
    if (ticket) void native("image.refine.cancel", { ticket }).catch(() => {});
  }
  useEffect(() => () => cancel(), []);
  function close() {
    cancel();
    show(false);
    edit(undefined);
    setBusy("");
    fail("");
    ask(false);
  }
  async function submit() {
    if (busy || !idle) return;
    fail("");
    if (note) {
      setBusy("save");
      try {
        await native("revise", {
          id: source.id,
          updated: source.updated,
          imageTitle: note.title.trim(),
          text: note.text.trim(),
          project: source.project ?? "",
          enabled: source.enabled !== false,
        });
        await refresh();
        close();
      } catch (e) {
        fail(
          ["STALE", "stale"].includes((e as Error).message)
            ? l(
                "笔记已变更，请返回并重新打开。",
                "Note changed. Reopen it to continue.",
              )
            : l("保存失败，请重试。", "Could not save. Try again."),
        );
      } finally {
        setBusy("");
      }
      return;
    }
    if (!hasKey) return;
    const ticket = String(++nextTicket);
    pending.current = ticket;
    setBusy("send");
    try {
      const draft = await native<ImageNote>("image.refine", {
        id: source.id,
        updated: source.updated,
        ticket,
        confirmed: true,
      });
      if (pending.current === ticket) {
        edit(draft);
        ask(false);
      }
    } catch (e) {
      if (pending.current !== ticket) return;
      const code = (e as Error).message;
      fail(
        code === "STALE"
          ? l("笔记已变更，请重新打开。", "This note changed. Reopen it.")
          : code === "balance"
            ? l("DeepSeek 余额不足。", "Insufficient DeepSeek balance.")
            : ["noText", "imageNoise", "imageIncomplete"].includes(code)
              ? l(
                  "未能提炼出可靠的要点，原笔记已保留。",
                  "No reliable takeaway found. Original kept.",
                )
              : l(
                  "提炼失败，原笔记未改动。请检查网络和模型配置。",
                  "Could not refine. Check your connection and model settings. Original kept.",
                ),
      );
    } finally {
      if (pending.current === ticket) {
        pending.current = "";
        setBusy("");
      }
    }
  }
  return (
    <>
      <button
        className="refineImage"
        type="button"
        disabled={!idle}
        onClick={() => show(true)}
      >
        <Icon name="reply" size={17} />
        {l("重新提炼", "Refine note")}
      </button>
      {shown && (
        <Sheet
          title={l("重新提炼", "Refine note")}
          variant="imageSheet"
          back={l("返回", "Back")}
          close={() => {
            if (busy === "save") return;
            if (note || busy === "send") ask(true);
            else close();
          }}
        >
          {note ? (
            <>
              <small>
                {l(
                  "请核对结论与细节。保存后替换标题与正文，旧正文保留在历史版本中。",
                  "Review the details. Saving replaces the title and text. Previous text stays in history.",
                )}
              </small>
              <ImageNoteFields note={note} edit={edit} l={l} busy={!!busy} />
            </>
          ) : (
            <>
              <p>
                {l(
                  "从现有文字提炼核心观点、原因和方法，去掉界面描述与无关聊天。",
                  "Distill the main idea, reasoning and methods from this note. Omit interface details and chatter.",
                )}
              </p>
              <small>
                {!hasKey
                  ? l(
                      "请在「我的」配置 DeepSeek 密钥。",
                      "Set a DeepSeek key in Me.",
                    )
                  : l(
                      "确认后将当前笔记正文发送给 DeepSeek，按量计费。请先检查敏感信息。不会发送原图，核对保存前不改动笔记。",
                      "Sends this note’s text to DeepSeek for a usage fee. Check for sensitive content first. No image is sent. Changes require review and saving.",
                    )}
              </small>
            </>
          )}
          {error && <p role="alert">{error}</p>}
          <button
            className="stagePrimary"
            type="button"
            disabled={
              !idle ||
              !!busy ||
              (note ? !note.title.trim() || !note.text.trim() : !hasKey)
            }
            onClick={() => void submit()}
          >
            {busy === "send"
              ? l("正在提炼…", "Refining…")
              : busy === "save"
                ? l("正在保存…", "Saving…")
                : note
                  ? l("保存新版本", "Save revision")
                  : l("发送并提炼", "Send and refine")}
          </button>
          {confirm && (
            <Sheet
              title={
                note
                  ? l("放弃这次提炼？", "Discard changes?")
                  : l("停止提炼？", "Stop refining?")
              }
              hint={l(
                "原笔记会保留。已发送的请求仍可能计费。",
                "The original will be kept. Sent requests may still incur charges.",
              )}
              back={l("返回", "Back")}
              close={() => ask(false)}
            >
              <button className="stagePrimary" onClick={() => ask(false)}>
                {l("继续", "Continue")}
              </button>
              <button className="stageSecondary" onClick={close}>
                {l("放弃并关闭", "Discard and close")}
              </button>
            </Sheet>
          )}
        </Sheet>
      )}
    </>
  );
}
