import { useEffect, useState } from "react";
import { native } from "../bridge";
import type { Localize } from "./profile";

const verbs = {
  queued: ["等待分析", "Queued"],
  corrected: ["更正原句或身份", "Speaker or text corrected"],
  candidate: ["已提议", "Proposed"],
  supported: ["新增本人发言依据", "Added supporting evidence"],
  accepted: ["已采纳", "Accepted"],
  ignored: ["已忽略", "Dismissed"],
  saved: ["已保存", "Saved"],
  forgotten: ["已忘记", "Forgotten"],
  retrying: ["离线，未发送，稍后重试", "Offline · not sent, retry scheduled"],
  offline: ["仍然离线，已停止重试", "Still offline · retries stopped"],
  failed: ["分析失败", "Analysis failed"],
  paused: ["已停用", "Paused"],
  resumed: ["已启用", "Enabled"],
  revoked: ["已撤销", "Revoked"],
} as const;
type Item = {
  id: number;
  stamp: number;
  action: keyof typeof verbs;
  title: string;
  text: string;
  review?: "style" | "memory";
  scene?: "discussion" | "briefing" | "speech";
  lang?: string;
  sample?: string;
};
export function LearningHistory({
  l,
  review,
}: {
  l: Localize;
  review: (panel: string) => void;
}) {
  const scenes = {
    discussion: l("群面与小组讨论", "Group discussion"),
    briefing: l("向领导汇报", "Briefing"),
    speech: l("即兴演讲", "Impromptu speech"),
  };
  const [items, set] = useState<Item[]>([]);
  const [busy, lock] = useState(true);
  const [failed, fail] = useState(false);
  const [more, hasMore] = useState(false);
  const [before, older] = useState<number>();
  useEffect(() => {
    let live = true;
    void native<Item[]>("learning.history", { before })
      .then((v) => {
        if (live) {
          set((current) => [...current, ...v.slice(0, 30)]);
          hasMore(v.length > 30);
        }
      })
      .catch(() => {
        if (live) fail(true);
      })
      .finally(() => {
        if (live) lock(false);
      });
    return () => {
      live = false;
    };
  }, [before]);
  return (
    <>
      {!busy && !failed && !items.length && (
        <p>
          {l(
            "暂无学习记录。你可以在表达习惯中添加第一条偏好。",
            "No history yet. Add a speaking preference to get started.",
          )}
        </p>
      )}
      {items.map((item) => (
        <div key={item.id} className="meSummary">
          <strong>{l(verbs[item.action][0], verbs[item.action][1])}</strong>
          <small>
            {new Date(item.stamp).toLocaleString()} {item.title}
          </small>
          {item.text && <p>{item.text}</p>}
          {item.review && (
            <>
              <small>
                {item.review === "style"
                  ? l("依据你的明确表达", "Based on an explicit preference")
                  : l(
                      "依据至少两场会议中的一致选择",
                      "Based on consistent choices in at least two meetings",
                    )}
              </small>
              {item.scene && (
                <small>
                  {scenes[item.scene]} ·{" "}
                  {item.lang === "en" ? "English" : "中文"}
                </small>
              )}
              {item.sample && <blockquote>{item.sample}</blockquote>}
              <button
                type="button"
                className="stageSecondary"
                onClick={() => review(item.review!)}
              >
                {item.review === "style"
                  ? l("核对表达习惯", "Review speaking style")
                  : l("核对长期记忆", "Review memory")}
              </button>
            </>
          )}
        </div>
      ))}
      {failed && (
        <p role="alert">
          {l("读取失败，请重新打开。", "Reopen to try again.")}
        </p>
      )}
      {more && !failed && (
        <button
          disabled={busy}
          className="stageSecondary"
          onClick={() => {
            lock(true);
            older(items[items.length - 1].id);
          }}
        >
          {l("更早的记录", "Older entries")}
        </button>
      )}
    </>
  );
}
