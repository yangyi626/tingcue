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
  await expect(stream.getByText("云端定稿")).toBeVisible();
  await expect(page.locator(".cueText")).toHaveText("先保留离线验票。");
  await expect(page.locator(".transcriptCard .countBadge")).toHaveText("1");
});
