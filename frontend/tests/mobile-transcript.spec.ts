import { expect, test } from "@playwright/test";
import type { MobileState } from "../src/features/mobile/bridge";

test("cloud transcription keeps accepted turns visible during the next upload", async ({
  page,
}) => {
  await page.addInitScript(() => {
    const state: MobileState = {
      phase: "active",
      cue: "",
      delay: null,
      refs: [],
      lines: [],
      recording: "off",
      recordingSamples: 0,
      notice: "",
      key: true,
      ui: "zh",
      lang: "zh",
      topic: "",
      scene: "discussion",
      pinned: "",
      revision: 0,
      working: 0,
    };
    window.TingCueNative = {
      call(id, method) {
        window.tingcueReply!({
          id,
          value: method === "state" ? { ...state } : method === "list" ? [] : 0,
        });
      },
    };
    window.addEventListener("fixture-state", (event) => {
      Object.assign(state, (event as CustomEvent<Partial<MobileState>>).detail);
      window.dispatchEvent(new Event("tingcue-update"));
    });
  });
  await page.goto("/");
  const stream = page.locator(".transcriptStream");

  const question = "如果预算减半，先保留哪项功能？";
  const patch = (detail: Partial<MobileState>) =>
    page.evaluate(
      (detail) =>
        window.dispatchEvent(new CustomEvent("fixture-state", { detail })),
      detail,
    );
  await patch({ turnStatus: "SCREENING" });
  await expect(page.locator(".cuePlaceholder")).toContainText("正在判断");
  await patch({
    lines: [{ role: "room", text: question, asr: "cloud" }],
    cue: "先保留离线验票。",
    turnStatus: "TRANSCRIBING",
  });
  await expect(stream.getByText(question)).toHaveCount(1);
  await expect(stream.getByText("云端定稿")).toHaveCount(0);
  await expect(page.locator(".cueText")).toHaveText("先保留离线验票。");
  await expect(page.locator(".transcriptCard .countBadge")).toHaveText("1");
  await patch({
    lines: [{ role: "room", text: question, asr: "overlap" }],
  });
  await expect(stream.getByText("多人重叠 · 仅本场显示")).toBeVisible();
  await expect(stream.getByText("云端定稿")).toHaveCount(0);
  await patch({
    lines: [{ role: "room", text: "偏保留什么功能？", asr: "partial" }],
    cue: "",
    turnStatus: "PARTIAL",
  });
  await expect(stream.getByText("偏保留什么功能？")).toBeVisible();
  await expect(stream.getByText("可能缺字 · 仅本场显示")).toBeVisible();
  await expect(stream.getByText("云端定稿")).toHaveCount(0);

  const lines = Array.from({ length: 23 }, (_, i) => ({
    role: "room" as const,
    text: "问题 " + i,
  }));
  await patch({
    lines: [...lines, { role: "coach", text: "旧建议" }],
    cue: "旧建议",
    turnStatus: "TRANSCRIBING",
  });
  await expect(page.getByText("上一条建议")).toBeVisible();
  await expect(stream.locator(".bubbleText").first()).toHaveText("问题 22");
  await expect(stream.getByText("旧建议")).toHaveCount(0);
  await page.getByRole("button", { name: "查看更早发言" }).click();
  await expect(stream.locator(".bubbleText").last()).toHaveText("问题 0");
  await expect(page.locator(".isStop")).toBeInViewport();
  await page.getByRole("button", { name: "显示全部" }).click();
  await expect(stream.getByText("旧建议")).toBeVisible();
  await page.getByRole("button", { name: "只看现场" }).click();
  await expect(stream.getByText("旧建议")).toHaveCount(0);
  await patch({ phase: "idle", lines: [], cue: "", turnStatus: undefined });
  await expect(page.locator(".transcriptCard")).toHaveCount(0);
  await expect(page.getByLabel("发言场景")).toBeVisible();
  await page.getByRole("button", { name: "设置", exact: true }).click();
  await page.getByRole("button", { name: "界面语言" }).click();
  await page.getByRole("radio", { name: "English" }).click();
  await page.getByRole("button", { name: "Live", exact: true }).click();
  await expect(
    page.getByRole("button", { name: "Start listening" }),
  ).toBeVisible();
  expect(
    await page.evaluate(
      () => document.documentElement.scrollWidth <= innerWidth,
    ),
  ).toBe(true);
});
