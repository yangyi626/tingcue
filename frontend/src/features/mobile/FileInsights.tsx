// SPDX-License-Identifier: AGPL-3.0-only
import { useEffect, useRef, useState } from "react";
import { native } from "./bridge";
import { Sheet } from "./Sheet";
import { Icon } from "./SoundArt";
import {
  LogicDetails,
  logicFields,
  logicLabel,
  type Logic,
} from "./KnowledgeHub";
import "./file-insights.css";

export type Insight = Logic & {
  statement: string;
  quote: string;
  stamp?: string;
  offset: number;
  page: number;
  chunk: number;
};
type Batch = { items: Insight[]; skipped: number };
type Props = {
  id: string;
  updated: number;
  pdf: boolean;
  recordingStamp?: (offset: number) => string | undefined;
  items: Insight[];
  batches: number;
  idle: boolean;
  hasKey: boolean;
  l: (zh: string, en: string) => string;
  jump: (index: number) => void;
  refresh: (hasItems: boolean) => Promise<void>;
};

let sequence = 0;
export function FileInsights({
  id,
  updated,
  pdf,
  recordingStamp,
  items,
  batches,
  idle,
  hasKey,
  l,
  jump,
  refresh,
}: Props) {
  const [mode, show] = useState<"closed" | "consent" | "review">("closed");
  const [draft, setDraft] = useState<Insight[]>([]);
  const [partial, setPartial] = useState("");
  const [progress, setProgress] = useState(0);
  const [saving, setSaving] = useState(false);
  const [error, fail] = useState("");
  const [confirm, ask] = useState(false);
  const pending = useRef("");
  const exists = items.length > 0;
  const action = exists
    ? l("重新提炼", "Extract again")
    : l("提炼知识", "Extract insights");
  const origin = (item: Insight) =>
    item.stamp ??
    (recordingStamp
      ? (recordingStamp(item.offset) ?? l("原文", "Source"))
      : pdf || item.page > 1
        ? l("第 " + item.page + " 页", "Page " + item.page)
        : l("原文", "Source"));
  function cancel() {
    const ticket = pending.current;
    pending.current = "";
    if (ticket) void native("file.insights.cancel", { ticket }).catch(() => {});
  }
  useEffect(() => () => cancel(), []);
  function close() {
    cancel();
    setDraft([]);
    setPartial("");
    fail("");
    show("closed");
    setProgress(0);
    ask(false);
  }
  function back() {
    if (saving) return;
    if (progress || mode === "review") ask(true);
    else close();
  }
  async function extract() {
    if (!idle || !hasKey || pending.current) return;
    const ticket = "doc-" + ++sequence;
    pending.current = ticket;
    fail("");
    try {
      const unique = new Map<string, Insight>();
      const failed: number[] = [];
      let skipped = 0;
      let incomplete = false;
      for (let batch = 0; batch < batches; batch++) {
        if (pending.current !== ticket) return;
        setProgress(batch + 1);
        let next: Batch;
        try {
          next = await native<Batch>("file.insights.extract", {
            ticket,
            id,
            updated,
            batch,
            confirmed: true,
          });
        } catch (e) {
          if (pending.current !== ticket) return;
          const code = (e as Error).message;
          if (code !== "insightInvalid" && code !== "insightFormat") throw e;
          failed.push(batch + 1);
          if (code === "insightFormat") incomplete = true;
          continue;
        }
        if (pending.current !== ticket) return;
        skipped += next.skipped;
        for (const item of next.items)
          if (!unique.has(item.statement)) unique.set(item.statement, item);
      }
      if (!unique.size)
        throw Error(
          incomplete
            ? "insightFormat"
            : failed.length
              ? "insightInvalid"
              : "noText",
        );
      const notices = [];
      if (skipped)
        notices.push(
          l(
            "跳过了 " + skipped + " 条无效要点。",
            "Skipped " + skipped + " invalid item(s).",
          ),
        );
      if (failed.length)
        notices.push(
          l(
            "第 " + failed.join("、") + " 批未获得可核对的要点。",
            "No verifiable insights from batch " + failed.join(", ") + ".",
          ),
        );
      setPartial(notices.join(" "));
      setDraft([...unique.values()]);
      show("review");
    } catch (e) {
      if (pending.current !== ticket) return;
      const errors: Record<string, string> = {
        noText: l("没有找到有依据的要点。", "No supported insights found."),
        insightInvalid: l(
          "返回的要点均无法定位到有效原文，未保存。文件与已有要点不变。",
          "No valid source references were found. The file and saved insights are unchanged.",
        ),
        insightFormat: l(
          "模型返回的内容不完整或格式异常，未保存。文件与已有要点不变。",
          "The model response was incomplete or invalid. The file and saved insights are unchanged.",
        ),
        STALE: l("文件已变化，请重新打开。", "The file changed. Reopen it."),
        balance: l("DeepSeek 余额不足。", "Insufficient DeepSeek balance."),
        keyDenied: l("请检查 DeepSeek 密钥。", "Check your DeepSeek key."),
        BUSY: l("请在会话结束后再试。", "Try again after the session."),
      };
      fail(
        errors[(e as Error).message] ||
          l(
            "提炼中断，原文和已有要点未修改。已发送的请求可能计费。",
            "Extraction stopped. The file and saved insights are unchanged. Sent requests may incur charges.",
          ),
      );
    } finally {
      if (pending.current === ticket) {
        pending.current = "";
        setProgress(0);
        ask(false);
      }
    }
  }
  const normalized = draft.map((item) => item.statement.trim());
  const duplicates = new Set(normalized).size !== draft.length;
  async function save() {
    if (!idle || saving || duplicates || normalized.includes("")) return;
    setSaving(true);
    fail("");
    try {
      await native("file.insights.save", {
        id,
        updated,
        items: draft.map((item, i) => ({ ...item, statement: normalized[i] })),
      });
      await refresh(draft.length > 0);
      close();
    } catch (e) {
      fail(
        (e as Error).message === "STALE"
          ? l("文件已变化，请重新打开。", "File changed. Reopen it.")
          : l(
              "保存失败，请核对要点后重试。",
              "Could not save. Check the insights and retry.",
            ),
      );
    } finally {
      setSaving(false);
    }
  }
  return (
    <>
      {!exists ? (
        <button
          type="button"
          className="docTab extractTab"
          disabled={!idle}
          onClick={() => show("consent")}
        >
          <Icon name="reply" size={17} />
          {action}
        </button>
      ) : (
        <section className="fileInsights">
          <div className="insightHeading">
            <strong>
              {l("共 " + items.length + " 条要点", items.length + " insights")}
            </strong>
            <button
              type="button"
              disabled={!idle}
              onClick={() => {
                setDraft(items);
                show("review");
              }}
            >
              <Icon name="prep" size={16} />
              {l("编辑", "Edit")}
            </button>
            <button
              type="button"
              disabled={!idle}
              onClick={() => show("consent")}
            >
              <Icon name="reply" size={16} />
              {action}
            </button>
          </div>
          <ol>
            {items.map((item, i) => (
              <li key={i}>
                <button
                  type="button"
                  onClick={() => jump(i)}
                  aria-label={l("查看原文", "View source") + " " + (i + 1)}
                  aria-describedby={"insight-" + i}
                >
                  <span className="insightNumber" aria-hidden="true">
                    {String(i + 1).padStart(2, "0")}
                  </span>
                  <span className="insightCopy" id={"insight-" + i}>
                    {item.statement}
                    <LogicDetails item={item} l={l} />
                    {(item.stamp || recordingStamp || pdf || item.page > 1) && (
                      <small>{origin(item)}</small>
                    )}
                  </span>
                  <Icon name="right" size={17} />
                </button>
              </li>
            ))}
          </ol>
        </section>
      )}
      {mode !== "closed" && (
        <Sheet
          title={
            mode === "review" ? l("核对知识要点", "Review insights") : action
          }
          back={l("返回", "Back")}
          close={back}
          variant="insightSheet"
        >
          {mode === "consent" ? (
            <>
              <p>
                {l(
                  "原文会保留。你可以修改或移除要点，确认保存后才用于搜索和会中提示。",
                  "The original stays intact. Edit or remove insights before saving them for search and live cues.",
                )}
              </p>
              {hasKey ? (
                <small>
                  {l(
                    "确认后将文件正文分 " +
                      batches +
                      " 次发送给 DeepSeek，按量计费。请先检查敏感内容。",
                    "Sends the extracted text to DeepSeek in " +
                      batches +
                      " paid request(s). Check for sensitive content first.",
                  )}
                </small>
              ) : (
                <small>
                  {l(
                    "请先在「我的」配置 DeepSeek 密钥。",
                    "Set a DeepSeek key in Me first.",
                  )}
                </small>
              )}
              {error && <p role="alert">{error}</p>}
              <button
                type="button"
                className="stagePrimary"
                onClick={() => void extract()}
                disabled={!hasKey || !idle || !!progress}
              >
                {progress
                  ? l("正在提炼", "Extracting") +
                    " " +
                    progress +
                    " / " +
                    batches
                  : l("发送并提炼", "Send and extract")}
              </button>
              {!!progress && (
                <button className="stageSecondary" onClick={close}>
                  {l("停止提炼", "Stop extraction")}
                </button>
              )}
            </>
          ) : (
            <>
              <small>
                {draft.length
                  ? exists
                    ? l(
                        "请核对每条结论与原文。保存会替换所有已有要点，原文不变。",
                        "Check each claim against its source. Saving replaces all previous insights and keeps the file.",
                      )
                    : l(
                        "请对照引文核实每条要点，尤其是数字、日期和适用条件。",
                        "Check figures, dates and conditions against each excerpt.",
                      )
                  : l(
                      "将清除所有知识要点，文件原文不变。",
                      "All insights will be cleared. The original file stays intact.",
                    )}
              </small>
              {partial && (
                <small role="status" className="insightPartial">
                  {partial}
                </small>
              )}
              {draft.map((item, i) => (
                <article className="insightDraft" key={i}>
                  <div>
                    <strong>
                      {l("要点 ", "Insight ")}
                      {i + 1}
                    </strong>
                    <button
                      type="button"
                      disabled={saving}
                      aria-label={l("移除要点 ", "Remove insight ") + (i + 1)}
                      onClick={() =>
                        setDraft(draft.filter((_, index) => index !== i))
                      }
                    >
                      {l("移除", "Remove")}
                    </button>
                  </div>
                  <textarea
                    disabled={saving}
                    rows={3}
                    maxLength={240}
                    aria-label={l("要点 ", "Insight ") + (i + 1)}
                    value={item.statement}
                    onChange={(e) =>
                      setDraft(
                        draft.map((v, j) =>
                          j === i ? { ...v, statement: e.target.value } : v,
                        ),
                      )
                    }
                  />
                  <details
                    className="logicReview"
                    open={logicFields.some((k) => !!item[k])}
                  >
                    <summary>{l("思维逻辑", "Decision logic")}</summary>
                    {logicFields.map((key) => (
                      <label key={key}>
                        {logicLabel(key, l)}
                        <input
                          disabled={saving}
                          maxLength={key === "concept" ? 32 : 120}
                          value={item[key] ?? ""}
                          placeholder={l(
                            "原文未说明可留空",
                            "Leave blank if unsupported",
                          )}
                          onChange={(e) =>
                            setDraft(
                              draft.map((v, j) =>
                                j === i ? { ...v, [key]: e.target.value } : v,
                              ),
                            )
                          }
                        />
                      </label>
                    ))}
                  </details>
                  <blockquote>
                    <b>{origin(item)}</b>
                    {item.quote}
                  </blockquote>
                </article>
              ))}
              {duplicates && (
                <p role="alert">
                  {l("请合并重复的要点。", "Remove duplicate insights.")}
                </p>
              )}
              {error && <p role="alert">{error}</p>}
              <button
                type="button"
                className="stagePrimary"
                disabled={
                  saving ||
                  !idle ||
                  duplicates ||
                  normalized.includes("") ||
                  (!draft.length && !exists)
                }
                onClick={() => void save()}
              >
                {saving
                  ? l("正在保存…", "Saving…")
                  : draft.length
                    ? partial && exists
                      ? l("替换已有要点", "Replace previous insights")
                      : l("保存要点", "Save insights")
                    : l("清除已存要点", "Clear saved insights")}
              </button>
            </>
          )}
          {confirm && (
            <Sheet
              title={
                progress
                  ? l("停止提炼？", "Stop extraction?")
                  : l("放弃修改？", "Discard changes?")
              }
              hint={l(
                "原文与已保存的要点不变。已发送的请求可能计费。",
                "The file and saved insights remain unchanged. Sent requests may incur charges.",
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
