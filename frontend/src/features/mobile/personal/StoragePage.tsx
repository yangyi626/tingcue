import { useEffect, useState } from "react";
import { native } from "../bridge";
import { Sheet } from "../Sheet";
import type { Localize } from "./profile";
const labels = {
  recordings: ["录音及波形", "Audio & waveforms"],
  documents: ["资料与本地数据库", "Library & database"],
  avatars: ["头像", "Profile photos"],
  models: ["内置语音模型", "Bundled voice models"],
  other: ["其他私有文件", "Other private files"],
} as const;
type Category = keyof typeof labels;
type Scope = "recordings" | "profile" | "all";
type Preview = {
  token: string;
  scope: Scope;
  tasks: number;
  meetings: number;
  memories: number;
  candidates?: number;
  documents: number;
  recordings: number;
};
type Storage = Record<Category | "audioCount", number> & { erase?: Preview };
function bytes(n: number) {
  return n >= 1048576
    ? (n / 1048576).toFixed(1) + " MB"
    : Math.ceil(n / 1024) + " KB";
}
export function StoragePage({
  l,
  idle,
  done,
}: {
  l: Localize;
  idle: boolean;
  done: () => void;
}) {
  const [data, set] = useState<Storage | null>();
  const [busy, lock] = useState(false);
  const [error, fail] = useState("");
  const [confirm, ask] = useState(false);
  const actions = {
    recordings: l("清理全部录音", "Remove all audio"),
    profile: l("清除个人档案", "Erase personal profile"),
    all: l("清除全部本机数据", "Erase all app data"),
  };
  useEffect(() => {
    let active = true;
    void native<Storage>("personal.storage")
      .then((v) => {
        if (active) set(v);
      })
      .catch(() => {
        if (active) set(null);
      });
    return () => {
      active = false;
    };
  }, []);
  if (!data)
    return (
      <p role="status">
        {data === null
          ? l("暂时无法读取空间", "Storage unavailable")
          : l("正在计算…", "Calculating…")}
      </p>
    );
  const preview = data.erase;
  async function inspect(scope: Scope) {
    lock(true);
    fail("");
    try {
      set(await native<Storage>("personal.storage", { scope }));
      ask(false);
    } catch (e) {
      fail(
        (e as Error).message === "BUSY"
          ? l(
              "录音还在保存，请稍后重试。",
              "Audio is still saving. Try again shortly.",
            )
          : l("请稍后重试", "Try again later"),
      );
    } finally {
      lock(false);
    }
  }
  async function clear(value: Preview) {
    lock(true);
    fail("");
    try {
      await native("personal.erase", {
        scope: value.scope,
        token: value.token,
        confirmed: true,
      });
      if (value.scope !== "recordings") {
        done();
        return;
      }
      set(await native<Storage>("personal.storage"));
    } catch (e) {
      set(await native<Storage>("personal.storage").catch(() => null));
      fail(
        (e as Error).message === "STALE"
          ? l("预览已过期，请重新核对。", "Preview expired. Check again.")
          : l(
              "清理未完成，请核对剩余数据并重试。",
              "Cleanup incomplete. Check remaining data and try again.",
            ),
      );
    } finally {
      lock(false);
    }
  }
  return (
    <>
      {(Object.keys(labels) as Category[]).map((k) => (
        <div className="meBytes" key={k}>
          <span>{l(labels[k][0], labels[k][1])}</span>
          <strong>{bytes(data[k])}</strong>
        </div>
      ))}
      <small>
        {l(
          "内置模型随应用安装。要单独清理录音，可在知识库打开对应会议，选择「仅删除录音」。笔记和待办会保留。",
          "Models ship with the app. Open a meeting in Library and choose Delete audio only to keep notes and tasks.",
        )}
      </small>
      {error && <p role="alert">{error}</p>}
      {(Object.keys(actions) as Scope[]).map((k) => (
        <button
          key={k}
          className="stageSecondary"
          disabled={busy || !idle || (k === "recordings" && !data.audioCount)}
          onClick={() => void inspect(k)}
        >
          {actions[k]}
        </button>
      ))}
      {preview && (
        <Sheet
          variant="mePanel"
          title={actions[preview.scope]}
          back={l("取消", "Cancel")}
          close={() => {
            if (!busy) set({ ...data, erase: undefined });
          }}
        >
          {preview.scope !== "profile" && (
            <p>
              {preview.recordings} {l("份录音", "recordings")} ·{" "}
              {bytes(data.recordings)}
            </p>
          )}
          {preview.scope !== "recordings" && (
            <p>
              {preview.memories}{" "}
              {l(
                "条记忆与偏好，另含声纹、头像、个人资料、发言人标注及提示反馈。",
                "memories and preferences plus voice profile, photo, personal fields, speaker labels and cue feedback.",
              )}
            </p>
          )}
          {preview.scope !== "recordings" && !!preview.candidates && (
            <p>
              {l(
                `另有 ${preview.candidates} 条待确认的学习候选将一并删除。`,
                `${preview.candidates} pending learning suggestions will also be removed.`,
              )}
            </p>
          )}
          <p>
            {preview.scope === "all"
              ? l(
                  "会议、资料、待办、录音、密钥和配置都会删除，应用将退出。",
                  "Meetings, documents, tasks, audio, credentials and settings will be erased. The app will close.",
                )
              : preview.scope === "profile"
                ? l(
                    "将保留会议、原音、待办和模型密钥。",
                    "Meetings, audio, tasks and model credentials stay.",
                  )
                : l(
                    "将保留转写、统计、笔记和待办。",
                    "Transcripts, statistics, notes and tasks stay.",
                  )}
          </p>
          {preview.scope === "all" && (
            <p>
              {preview.meetings} {l("场会议", "meetings")} · {preview.documents}{" "}
              {l("份资料", "documents")} · {preview.tasks}{" "}
              {l("条待办", "tasks")}
            </p>
          )}
          {confirm && (
            <p role="alert">
              {l(
                "此操作无法恢复，请再次确认。",
                "This cannot be undone. Confirm again.",
              )}
            </p>
          )}
          <button
            className="stageSecondary"
            disabled={!idle || busy}
            onClick={() => (confirm ? void clear(preview) : ask(true))}
          >
            {confirm
              ? l("永久删除", "Delete permanently")
              : l("继续清理", "Continue")}
          </button>
          <button
            className="stagePrimary"
            disabled={busy}
            onClick={() => set({ ...data, erase: undefined })}
          >
            {l("取消", "Cancel")}
          </button>
        </Sheet>
      )}
    </>
  );
}
