import { useEffect, useState } from "react";
import { native, type Doc } from "./bridge";
import { Sheet } from "./Sheet";
import type { Localize } from "./personal/profile";

interface Impact {
  token: string;
  title: string;
  meeting: boolean;
  reviewDraft?: number;
  reviewDoc?: number;
  audioBytes: number;
  audio: string;
  turns: number;
  versions: number;
  insights?: number;
  drafts: number;
  diagnostics?: number;
  retained: number;
  experiences?: number;
  pending: number;
  paused: number;
  learning: number;
  tips: number;
  pinned: boolean;
}

export function SourceDeleteSheet({
  item,
  l,
  cancel,
  done,
}: {
  item: Doc;
  l: Localize;
  cancel: () => void;
  done: () => void;
}) {
  const [impact, setImpact] = useState<Impact>();
  const [error, fail] = useState("");
  const [request, refresh] = useState(0);
  const [saving, lock] = useState(false);
  useEffect(() => {
    let current = true;
    void native<Impact>("delete.preview", { id: item.id })
      .then((data) => {
        if (!data?.token) throw Error("invalid");
        if (current) setImpact(data);
      })
      .catch((e: Error) => {
        if (current) fail(e.message);
      });
    return () => {
      current = false;
    };
  }, [request, item.id]);
  async function remove() {
    if (!impact || saving) return;
    lock(true);
    try {
      const response = await native<{ audioPending: boolean }>("delete", {
        id: item.id,
        token: impact.token,
        confirmed: true,
      });
      if (response.audioPending) fail("audioPending");
      else done();
    } catch (e) {
      setImpact(undefined);
      fail((e as Error).message);
    } finally {
      lock(false);
    }
  }
  const gone = error === "SOURCE_GONE" || error === "audioPending";
  function close() {
    if (!saving) (gone ? done : cancel)();
  }
  const audio = impact?.audioBytes || 0;
  const size =
    audio >= 1048576
      ? (audio / 1048576).toFixed(1) + " MB"
      : Math.ceil(audio / 1024) + " KB";
  const lines = impact
    ? ([
        [l("转写原句", "Transcript entries"), impact.turns],
        [l("已保存的知识要点", "Saved insights"), impact.insights],
        [l("历史版本", "Previous versions"), impact.versions],
        [l("录音整理草稿", "Recording drafts"), impact.reviewDraft],
        [l("录音整理笔记", "Recording notes"), impact.reviewDoc],
        [l("录音与波形", "Audio & waveform"), audio ? size : ""],
        [l("会话诊断", "Session reports"), impact.diagnostics],
        [l("待办草稿", "Task drafts"), impact.drafts],
        [l("未确认的学习建议", "Unconfirmed suggestions"), impact.pending],
        [
          l("将删除的经验卡及修订", "Method cards and revisions to delete"),
          impact.experiences,
        ],
        [l("等待分析的任务", "Queued analyses"), impact.learning],
      ] as const)
    : [];
  return (
    <Sheet
      title={
        impact?.meeting
          ? l("删除会议？", "Delete meeting?")
          : l("删除资料？", "Delete item?")
      }
      back={l("关闭", "Close")}
      close={close}
      variant="confirmSheet sourceDelete"
    >
      {error ? (
        <p role="alert">
          {error === "STALE"
            ? l(
                "资料已变更或预览已过期，请重新核对。",
                "The item changed or the preview expired. Review it again.",
              )
            : error === "SOURCE_GONE"
              ? l("这份资料已被移除。", "This item has already been removed.")
              : error === "audioPending"
                ? l(
                    "文字已删除。部分录音文件未清理，下次打开应用会重试。",
                    "Text deleted. Remaining audio files will be removed on the next launch.",
                  )
                : error === "BUSY"
                  ? l(
                      "请等会话结束后重试。",
                      "Try again after listening stops.",
                    )
                  : l(
                      "暂时无法完成，请重新核对后再试。",
                      "Unable to finish. Review and try again.",
                    )}
        </p>
      ) : impact ? (
        <>
          <strong style={{ overflowWrap: "anywhere" }}>
            {impact.title || item.title}
          </strong>
          {lines.some(([, value]) => !!value) && (
            <dl>
              {lines.map(([label, value]) =>
                value ? (
                  <div key={label}>
                    <dt>{label}</dt>
                    <dd>{value}</dd>
                  </div>
                ) : null,
              )}
            </dl>
          )}
          <div className="sourceEffects">
            {impact.pinned && (
              <p>{l("将取消会中引用。", "This item will be unpinned.")}</p>
            )}
            {!!impact.paused && (
              <p>
                {l(
                  `${impact.paused} 条已确认的记忆或表达习惯将停用。`,
                  `Confirmed memories or style rules paused: ${impact.paused}.`,
                )}
              </p>
            )}
            {!!impact.tips && (
              <p>
                {l(
                  `${impact.tips} 条历史提示将失去这份依据。`,
                  `Past suggestions losing this source: ${impact.tips}.`,
                )}
              </p>
            )}
            {!!impact.retained && (
              <p>
                {l(
                  `${impact.retained} 条已确认待办会保留，并解除会议关联。`,
                  `Confirmed tasks kept without the meeting link: ${impact.retained}.`,
                )}
              </p>
            )}
          </div>
          <small>{l("删除后无法恢复。", "Deletion cannot be undone.")}</small>
        </>
      ) : (
        <p role="status">{l("正在核对关联内容…", "Checking linked data…")}</p>
      )}
      <div className="sheetActions">
        <button type="button" disabled={saving} onClick={close}>
          {gone ? l("关闭", "Close") : l("取消", "Cancel")}
        </button>
        {!gone &&
          (error ? (
            <button
              type="button"
              onClick={() => {
                fail("");
                refresh((v) => v + 1);
              }}
            >
              {l("重新核对", "Review again")}
            </button>
          ) : (
            <button
              type="button"
              className="sheetDanger"
              disabled={!impact || saving}
              onClick={() => void remove()}
            >
              {saving
                ? l("正在删除…", "Deleting…")
                : l("确认删除", "Confirm deletion")}
            </button>
          ))}
      </div>
    </Sheet>
  );
}
