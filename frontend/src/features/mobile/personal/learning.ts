import { native } from "../bridge";
import { errorText, type Localize } from "./profile";

export type Quote = {
  doc: string;
  title: string;
  version: number;
  n: number;
  revision: number;
};
export type Evidence = Quote & {
  started: number;
  signal: string;
  response: string;
  role: "counter" | "support";
  prior: number;
  priorRevision: number;
};
export type Skill = {
  id: string;
  revision: number;
  status: "pending" | "active" | "paused" | "conflict";
  method: string;
  before?: string;
  anchor: string;
  project: string;
  scene: string;
  lang: string;
  owner: "agent" | "user";
  choices: string[];
  ready: boolean;
  wrong?: boolean;
  lastUsed: number;
  expired: boolean;
  expires: number;
  judgment: string;
  reasoning: string;
  boundary: string;
  goal: string;
  sources: Evidence[];
  history: {
    revision: number;
    method: string;
    boundary: string;
    status: string;
  }[];
};
export type Flags = {
  keep: boolean;
  reflect: boolean;
  use: boolean;
  revision: number;
};
export type Exchange = { S: string; A: string };
export type Preview = Exchange & {
  ticket: string;
  project: string;
  reflect: boolean;
  peer?: Exchange;
  method?: string;
  goal: string;
};
export type StudyJob = Quote & {
  id: string;
  stage: string;
  reason: string;
  project: string;
  searchable: boolean;
  requests: number;
  linked: boolean;
};
export type Board = {
  schemaVersion: 1;
  options: Flags;
  paused: boolean;
  remainingTasks: number;
  remainingCalls: number;
  tokens: number;
  usage?: {
    input: number;
    output: number;
    uncertain: number;
    noMeter: number;
    metered: number;
  };
  drafts: Skill[];
  methods: Skill[];
  sync: { pending: number; failed: number; erase: number };
  jobs: StudyJob[];
  preferences: {
    id: string;
    revision: number;
    text: string;
    selected: boolean;
  }[];
};

export type StudyLink = (q: Quote) => void;
export type StudyAction = (
  name: string,
  revision: number,
  args: Record<string, unknown>,
) => Promise<boolean>;
export function study<T>(
  name: string,
  expectedRevision = 0,
  args: Record<string, unknown> = {},
) {
  return native<T>("hermes." + name, {
    ...args,
    schemaVersion: 1,
    requestId: crypto.randomUUID(),
    expectedRevision,
  });
}

export function studyError(err: unknown, l: Localize) {
  const code = err instanceof Error ? err.message : "";
  switch (code) {
    case "SESSION_CAPACITY":
      return l(
        "这组学习片段已满。本次片段未保存，也未发送。请在「个人学习 → 授权片段」撤回不再需要的片段后重试。",
        "This set of exchanges is full. Nothing was saved or sent. Withdraw an unused exchange in Personal learning, then retry.",
      );
    case "CAPACITY":
      return l(
        "偏好记忆已满，请先移除不再需要的内容。",
        "Memory is full. Remove an unused preference first.",
      );
    case "UNSAFE_CONTENT":
      return l(
        "请移除敏感信息后再保存。",
        "Remove sensitive details before saving.",
      );
    case "NO_CONSENT":
      return l(
        "先在「我的 → 个人学习」开启片段保存。",
        "Enable saving exchanges in Me → Personal learning first.",
      );
    case "BUSY":
      return l(
        "请在会后操作，并确认已恢复个性化。",
        "Try after the meeting with personalization resumed.",
      );
    case "SOURCE_GONE":
      return l(
        "请选开启学习后、指定了项目资料的评审。核对相邻两句为他人提出交付计划、你主动追问。受提示影响或有缺口的片段不能学习。",
        "Choose a review started after opt-in with project material pinned. Verify the other speaker’s plan and your next question. Assisted or interrupted audio is excluded.",
      );
    case "STALE":
      return l(
        "来源或版本有变化，请返回重新核对。",
        "The version or source changed. Go back to review it again.",
      );
    case "UNSUPPORTED":
      return l(
        "当前版本不支持新增学习。",
        "New learning is unavailable in this build.",
      );
    case "CLEANUP_PENDING":
      return l(
        "正在清理本机副本。请稍后重试。",
        "Cleaning up local copies. Try again shortly.",
      );
    case "BUDGET":
      return l(
        "今日反思额度已用完，明天可重新选择片段。",
        "Daily review limit reached. Select the exchange again tomorrow.",
      );
    case "INDEX_UNAVAILABLE":
      return l(
        "索引不可用，正在尝试从授权原句重建。",
        "Index unavailable. Rebuilding from authorized quotes.",
      );
    case "noKey":
      return l(
        "请先在系统设置中配置 DeepSeek 密钥。",
        "Set a DeepSeek key in Settings first.",
      );
    case "CONFLICT":
      return l(
        "这条方法有相反依据，请先核对原句。",
        "Check the conflicting quotes first.",
      );
    default:
      return errorText(err, l);
  }
}
export function topic(goal: string, l: Localize) {
  return goal === "ROLLBACK"
    ? l("回滚预案", "Rollback")
    : goal === "DEPENDENCY"
      ? l("外部依赖", "Dependencies")
      : l("剩余工作", "Remaining work");
}

export function jobState(job: StudyJob, l: Localize) {
  switch (job.stage) {
    case "local":
      return l("仅存本机", "Saved locally");
    case "queued":
      return l("等待空闲或联网", "Waiting for idle time or network");
    case "sending":
    case "authorized":
      return l("正在反思", "Reviewing");
    case "observed":
      return l("已核对", "Reviewed");
    case "none":
      return l("没有可复用的方法", "No method found");
    case "offline":
      return l("离线，未发送", "Offline, not sent");
    case "budget":
      return l("已达反思上限", "Limit reached");
    case "rejected":
      return l("结果未通过核对", "Unverified output");
    case "cancelled":
      return l("已取消", "Cancelled");
    case "unknown":
      return l(
        "发送结果未知，可能已计费，不会自动重发",
        "Delivery unknown. May be billed. No automatic retry.",
      );
    default:
      return l("请重新核对", "Review required");
  }
}
