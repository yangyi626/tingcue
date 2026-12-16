import { native } from "../bridge";
export type Localize = (zh: string, en: string) => string;
export const labels = {
  occupation: ["职业", "Occupation"],
  role: ["当前角色", "Role"],
  duties: ["职责", "Responsibilities"],
  goals: ["目标", "Goals"],
  limits: ["限制", "Constraints"],
} as const;
export type Field = keyof typeof labels;
export type Profile = {
  revision: number;
  fields: Partial<Record<Field | "nickname", string>>;
  shared: Field[];
  avatar: string;
  welcomed: boolean;
  flags: { paused?: boolean; profile?: boolean };
};
export type Usage = {
  since: number;
  meetings: number;
  ms: number;
  tips: number;
  interrupted: number;
};
export function edit(
  method: string,
  profile: Profile,
  args: Record<string, unknown>,
) {
  return native<Profile>(method, {
    ...args,
    expectedRevision: profile.revision,
    opId: crypto.randomUUID(),
  });
}
export function duration(ms: number) {
  return [
    Math.floor(ms / 3600000),
    Math.floor(ms / 60000) % 60,
    Math.floor(ms / 1000) % 60,
  ]
    .map((n) => String(n).padStart(2, "0"))
    .join(":");
}
export function errorText(error: unknown, l: Localize) {
  const code = error instanceof Error ? error.message : "";
  if (code === "DUPLICATE_MEMORY")
    return l(
      "已有相同记忆，请编辑原项或调整适用范围。",
      "This memory already exists. Edit it or change the scope.",
    );
  if (code === "CONFLICT")
    return l(
      "同一范围已有启用的记忆，请先暂停它或修改适用范围。",
      "Pause the conflicting memory first or change the scope.",
    );
  if (code === "STALE")
    return l(
      "内容已更新，请重新打开后再编辑。",
      "The data changed. Reopen to review the latest version.",
    );
  if (code === "LIMIT")
    return l(
      "内容太长或图片过大，请调整后重试。",
      "Shorten the text or choose a smaller image.",
    );
  if (code === "BUSY")
    return l("正在使用中，请稍后重试。", "Busy. Try again shortly.");
  return l(
    "操作失败，请检查可用空间后重试。",
    "Could not complete this action. Check storage and retry.",
  );
}
