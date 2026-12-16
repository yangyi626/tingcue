import { PersonalCheck } from "./PersonalCheck";
import { useEffect, useState } from "react";
import { native } from "../bridge";
import { Sheet } from "../Sheet";
import type { Localize } from "./profile";

export type OwnerStatus = {
  enabled: boolean;
  verified: number;
  paused: boolean;
  invalid: boolean;
  live: boolean;
  opId: string;
  status:
    "idle" | "capturing" | "checking" | "next" | "retry" | "ready" | "saving";
  segment: number;
  elapsed: number;
  reason: string;
  counts: number[];
};
export function ownerLabel(value: OwnerStatus | undefined, l: Localize) {
  if (!value) return l("读取中", "Loading");
  if (value.invalid) return l("需要重录", "Record again");
  if (!value.verified) return l("未录入", "Not set");
  if (!value.enabled || value.paused) return l("已暂停", "Paused");
  return value.live
    ? l("已启用", "Enabled")
    : l("仅本机核对", "Local matching only");
}

type HistoryPreview = {
  token: string;
  labels: number;
  learned: number;
  drafts: number;
  candidates: number;
};

function message(code: string, l: Localize) {
  switch (code) {
    case "NO_SIGNAL":
      return l(
        "有效人声不足。靠近手机，提示开始后连续说满 5 秒。",
        "Too little speech. Move closer and speak for at least five seconds.",
      );
    case "OVERLAP":
      return l(
        "可能有人同时说话，请单独重录。",
        "Multiple voices detected. Try again alone.",
      );
    case "CLIPPED":
      return l(
        "音量过高，请离手机远一点重试。",
        "Audio clipped. Move farther from your phone.",
      );
    case "MISMATCH":
      return l(
        "声音不一致，请独自在安静环境重新录入。",
        "The samples did not match. Record again in a quiet place.",
      );
    case "VERIFY":
      return l(
        "验证未通过，请重读验证句。原声纹未改变。",
        "Verification failed. Repeat the check. Your previous profile is unchanged.",
      );
    case "MIC_DENIED":
      return l(
        "请在系统设置允许麦克风权限，并确认麦克风可用。",
        "Allow microphone access in system settings and check the microphone.",
      );
    case "STALE":
      return l(
        "预览已过期，请重新核对删除范围。",
        "Preview expired. Review what will be removed again.",
      );
    case "BUSY":
      return l(
        "请先结束通话、聆听、试听或回放。",
        "Finish calls, listening or playback first.",
      );
    case "KEYSTORE_UNAVAILABLE":
      return l(
        "安全存储不可用，请检查设备后重试。",
        "Secure storage is unavailable. Check your device.",
      );
    default:
      return l(
        "无法完成操作，请退出后再试。",
        "Close this panel and try again.",
      );
  }
}

export function EnrollmentSheet({
  value,
  refresh,
  idle,
  l,
  close,
}: {
  value: OwnerStatus;
  refresh: (s: OwnerStatus) => void;
  idle: boolean;
  l: Localize;
  close: () => void;
}) {
  const [opId, select] = useState(() => value.opId || crypto.randomUUID());
  const [error, fail] = useState("");
  const [saving, lock] = useState(false);
  const [clearHistory, clear] = useState(false);
  const [confirm, ask] = useState(false);
  const [impact, setImpact] = useState<HistoryPreview>();
  const [previewFailed, setPreviewFailed] = useState(false);
  useEffect(() => {
    if (!confirm || !clearHistory || !idle) return;
    let current = true;
    void native<HistoryPreview>("owner.erasePreview")
      .then((result) => {
        if (current) setImpact(result);
      })
      .catch(() => {
        if (current) setPreviewFailed(true);
      });
    return () => {
      current = false;
    };
  }, [confirm, clearHistory, idle]);
  const [learn, begin] = useState(!value.verified || !!value.opId);
  const running =
    value.status === "capturing" ||
    value.status === "checking" ||
    value.status === "saving";
  const scripts = [
    l(
      "我们先把今天要解决的问题说清楚，再一起确认接下来的安排。",
      "Let’s start with the problem we want to solve, then agree on what we need to do next.",
    ),
    l(
      "如果计划有变化，我会先和团队确认新的时间，再告诉大家。",
      "If our plans change, I’ll check the new schedule with my team before sharing an update.",
    ),
    l(
      "自然地说说明天想做的一件小事，不需要透露个人信息。",
      "Talk about a small plan for tomorrow. Leave out personal information.",
    ),
    l(
      "这个方案可以先从小范围试起，收集反馈以后再决定下一步。",
      "We can try this plan on a small scale and use the feedback to decide what comes next.",
    ),
  ];
  useEffect(() => {
    if (!running) return;
    let live = true;
    const task = window.setInterval(() => {
      void native<OwnerStatus>("owner.status")
        .then((s) => {
          if (live && (!s.opId || s.opId === opId)) refresh(s);
        })
        .catch(() => {
          if (live) fail("UNSUPPORTED");
        });
    }, 350);
    return () => {
      live = false;
      clearInterval(task);
    };
  }, [running, refresh, opId]);
  async function run(method: string) {
    if (saving) return;
    lock(true);
    fail("");
    try {
      await native("owner." + method, {
        opId,
        segment: value.segment,
        localOnly: true,
        confirmed: confirm,
        clearHistory: method === "delete" && clearHistory,
        token: method === "delete" && clearHistory ? impact?.token : undefined,
      });
      const next = await native<OwnerStatus>("owner.status");
      refresh(next);
      if (method === "commit" || method === "delete" || method === "cancel") {
        begin(!next.verified);
        select(crypto.randomUUID());
      }
    } catch (e) {
      fail((e as Error).message);
      await native<OwnerStatus>("owner.status")
        .then(refresh)
        .catch(() => {});
    } finally {
      lock(false);
      ask(false);
    }
  }
  async function leave() {
    if (saving) return;
    if (value.opId) await run("cancel");
    close();
  }
  return (
    <Sheet
      title={l("声纹管理", "Voice profile")}
      back={l("返回", "Back")}
      variant="mePanel"
      close={() => void leave()}
    >
      <p>
        {l(
          "在手机上判断是否是你在发言。录入样音只在本机临时处理，可随时删除加密声纹。正常会话仍需联网转写。",
          "Match your voice on this device. Enrollment audio is temporary and local. You can delete the encrypted voice profile. Meetings still use online transcription.",
        )}
      </p>
      {!value.live && (
        <small className="meSummary">
          {l(
            "声纹仅在本机核对，不影响播报，也不用于学习。",
            "Voice matching stays on this device and does not affect playback or learning.",
          )}
        </small>
      )}
      {learn ? (
        <>
          <div className="meSummary">
            <strong>
              {value.segment === 3
                ? l("独立验证", "Verification")
                : l("样音", "Sample") + " " + (value.segment + 1) + " / 3"}
            </strong>
            <p>{scripts[value.segment]}</p>
            <progress
              max={7000}
              value={
                running
                  ? Math.min(7000, value.elapsed)
                  : value.status === "ready"
                    ? 7000
                    : 0
              }
            />
            <small aria-live="polite">
              {value.status === "capturing"
                ? l("正在录入，请持续说话…", "Recording. Keep speaking…")
                : value.status === "ready"
                  ? l("验证通过，确认后启用。", "Verified. Confirm to enable.")
                  : running
                    ? l("正在检查…", "Checking…")
                    : l(
                        "每段 7 秒，共约 30 秒。请独自录入。",
                        "7 seconds per sample, about 30 seconds in total. Speak alone.",
                      )}
            </small>
          </div>
          {value.reason && <p role="alert">{message(value.reason, l)}</p>}
          <button
            className="stagePrimary"
            disabled={!idle || running || saving}
            onClick={() =>
              void run(value.status === "ready" ? "commit" : "start")
            }
          >
            {value.status === "ready"
              ? l("保存并启用", "Save and enable")
              : running
                ? l("录入中", "In progress")
                : value.status === "retry"
                  ? l("重新录制", "Try again")
                  : value.segment === 3
                    ? l("录制验证句", "Record verification")
                    : value.segment
                      ? l("录制下一段", "Record next sample")
                      : l("开始录入", "Start recording")}
          </button>
          <button
            className="stageSecondary"
            disabled={saving}
            onClick={() => void leave()}
          >
            {value.opId ? l("取消录入", "Cancel") : l("稍后再说", "Not now")}
          </button>
        </>
      ) : (
        <>
          <strong>
            {ownerLabel(value, l)} ·{" "}
            {new Date(value.verified).toLocaleDateString()}
          </strong>
          {value.paused && (
            <small>
              {l(
                "已暂停全部个性化，可在数据与隐私恢复。",
                "Personalization is paused. Resume under Data & privacy.",
              )}
            </small>
          )}
          {!value.invalid && (
            <button
              className="stagePrimary"
              disabled={saving || (!value.enabled && !idle)}
              onClick={() => void run(value.enabled ? "pause" : "resume")}
            >
              {value.enabled
                ? l("暂停识别", "Pause matching")
                : l("恢复识别", "Resume matching")}
            </button>
          )}
          <button
            className="stageSecondary"
            disabled={saving || !idle}
            onClick={() => begin(true)}
          >
            {l("重新录入", "Record again")}
          </button>
          <button
            className="stageSecondary"
            disabled={saving}
            onClick={() => {
              clear(false);
              ask(true);
            }}
          >
            {l("删除声纹", "Delete voice profile")}
          </button>
          {confirm && (
            <Sheet
              title={l("删除声纹？", "Delete voice profile?")}
              hint={l(
                "删除后需要重新录入。会议和手填偏好会保留。",
                "You will need to record again. Meetings and manual preferences will remain.",
              )}
              back={l("返回", "Back")}
              close={() => ask(false)}
            >
              <PersonalCheck
                l={l}
                disabled={!idle || saving}
                checked={clearHistory}
                change={(next) => {
                  setImpact(undefined);
                  setPreviewFailed(false);
                  clear(next);
                }}
                label={l(
                  "同时清除历史发言人标注、衍生习惯、学习记录和本人承诺草稿",
                  "Also erase speaker labels, learned preferences, learning history and commitment drafts",
                )}
              />
              {idle && clearHistory && (
                <p role="status">
                  {previewFailed
                    ? l(
                        "未能核对范围，请取消勾选后重试。",
                        "Unable to check the scope. Uncheck and try again.",
                      )
                    : impact
                      ? l(
                          `将清除 ${impact.labels} 条标注、${impact.learned} 条衍生习惯、${impact.candidates} 条候选和 ${impact.drafts} 条承诺草稿。已确认待办保留。`,
                          `Removes ${impact.labels} labels, ${impact.learned} learned preferences, ${impact.candidates} suggestions and ${impact.drafts} commitment drafts. Confirmed tasks stay.`,
                        )
                      : l(
                          "正在核对删除范围…",
                          "Checking what will be removed…",
                        )}
                </p>
              )}
              {!idle && (
                <small>
                  {l(
                    "会议结束后可一起清除历史标注。",
                    "End the meeting to also erase labels.",
                  )}
                </small>
              )}
              <button
                className="stageSecondary"
                disabled={
                  saving ||
                  (clearHistory && (!idle || !impact?.token || previewFailed))
                }
                onClick={() => void run("delete")}
              >
                {l("确认删除", "Confirm deletion")}
              </button>
            </Sheet>
          )}
        </>
      )}
      {!idle && (
        <small>
          {l("会话结束后才能录入。", "Finish the meeting to record a sample.")}
        </small>
      )}
      {error && <p role="alert">{message(error, l)}</p>}
    </Sheet>
  );
}
