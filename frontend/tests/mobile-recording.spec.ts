import { expect, test } from "@playwright/test";
import type { MobileState } from "../src/features/mobile/bridge";

test("opt in for one meeting, replay a turn, and keep the note after deleting audio", async ({
  page,
}) => {
  await page.addInitScript(() => {
    const state: MobileState = {
      phase: "idle",
      recording: "off",
      recordingSamples: 0,
      listening: "ZERO",
      turnStatus: "NOTE",
      partial: "",
      cue: "",
      delay: null,
      refs: [],
      lines: [],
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
    const note = {
      id: "example",
      title: "项目讨论",
      kind: "meeting",
      excerpt: "",
    };
    let deleted = false;
    window.TingCueNative = {
      call(id, method, payload) {
        const args = JSON.parse(payload);
        let value: unknown = null;
        if (method === "state") value = { ...state };
        if (method === "list") value = [note];
        if (method === "pending") value = 0;
        if (method === "start" || method === "stop") {
          state.phase = method === "start" ? "active" : "idle";
          state.recording = args.keepAudio ? "writing" : "off";
          window.dispatchEvent(new Event("tingcue-update"));
        }
        if (method === "read")
          value = {
            ...note,
            text: "会议笔记保留",
            recording: {
              status: deleted ? "deleted" : "interrupted",
              gaps: deleted ? [] : [{ sample: 160000, reason: "DEAD_OBJECT" }],
              samples: deleted ? 0 : 640000,
              turns: [{ n: 1, text: "核对预算", start: 480000, end: 496000 }],
            },
          };
        if (method === "playRecording")
          document.body.dataset.seek = String(args.ms);
        if (method === "deleteRecording") deleted = true;
        window.tingcueReply!({ id, value });
      },
    };
  });
  await page.goto("/");
  const toggle = page.getByRole("checkbox", { name: "保留本场录音" });
  await expect(toggle).not.toBeChecked();
  await toggle.check();
  await page.getByRole("button", { name: "开始聆听" }).click();
  await expect(page.getByText(/保存本场录音/)).toBeVisible();
  await expect(page.getByText(/输入持续全零/)).toBeVisible();
  await expect(page.getByText(/上一段 · 只记录，不播报/)).toBeVisible();
  await page.getByRole("button", { name: "结束会话" }).click();
  await expect(toggle).not.toBeChecked();
  await page.getByRole("button", { name: "知识库", exact: true }).click();
  await page.getByRole("button", { name: "项目讨论" }).click();
  await expect(page.getByText(/麦克风曾重启/)).toBeVisible();
  await page.getByText("回听附近").click();
  await expect(page.locator("body")).toHaveAttribute("data-seek", "7000");
  await page.getByRole("button", { name: "0:30 ▶" }).click();
  await expect(page.locator("body")).toHaveAttribute("data-seek", "29700");
  await page.getByRole("button", { name: "仅删除录音" }).click();
  await page.getByRole("button", { name: "确认仅删除录音" }).click();
  await expect(page.getByRole("button", { name: "0:30 ▶" })).toHaveCount(0);
  await expect(page.getByText("核对预算")).toBeVisible();
  await expect(page.getByText("会议笔记保留")).toBeVisible();
});
