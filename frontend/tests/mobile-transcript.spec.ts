import { expect, test } from "@playwright/test";
import type { MobileState } from "../src/features/mobile/bridge";

test("screening keeps a finished question visible beside the next draft", async ({
  page,
}) => {
  await page.addInitScript(() => {
    const state: MobileState = {
      phase: "active",
      partial: "如果预算减半",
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
      speechLang: "zh",
      cloudAsr: false,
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
  await expect(stream.getByText("如果预算减半")).toBeVisible();
  const question = "如果预算减半，先保留哪项功能？";
  const patch = (detail: Partial<MobileState>) =>
    page.evaluate(
      (detail) =>
        window.dispatchEvent(new CustomEvent("fixture-state", { detail })),
      detail,
    );
  await patch({
    partial: "",
    lines: [{ role: "room", text: question, asr: "pending" }],
  });
  await expect(stream.getByText(question)).toBeVisible();
  await expect(stream.getByText("正在筛选")).toBeVisible();
  await patch({ partial: "有人在旁边说话" });
  await expect(stream.getByText(question)).toBeVisible();
  await patch({
    partial: "",
    lines: [{ role: "room", text: question }],
    cue: "先保留离线验票。",
  });
  await expect(stream.getByText(question)).toHaveCount(1);
  await expect(page.locator(".cueText")).toHaveText("先保留离线验票。");
  await patch({ lines: [{ role: "room", text: question, asr: "unscreened" }] });
  await expect(stream.getByText("筛选失败 · 未保存")).toBeVisible();
  await expect(page.locator(".transcriptCard .countBadge")).toHaveText("0");
});
