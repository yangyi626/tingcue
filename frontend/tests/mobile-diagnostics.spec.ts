import { expect, test } from "@playwright/test";

test("diagnostics show skipped and played turns and export only on request", async ({
  page,
}) => {
  await page.addInitScript(() => {
    let present = true;
    const report = {
      version: "0.1.14",
      session: "ENDED",
      listening: { speechMs: 3200, lastSpeechMs: 4700, longestZeroMs: 3650 },
      recording: "INTERRUPTED",
      recordingMs: 8500,
      cloudCorrection: false,
      deadObjectRestarts: 1,
      silenceRestarts: 0,
      earlierTurnsOmitted: 0,
      turns: [
        {
          turn: 1,
          offsetMs: 0,
          result: "WAIT",
          asr: "LOCAL",
          draftChars: 9,
          finalChars: 9,
          output: null,
          timings: {},
        },
        {
          turn: 2,
          offsetMs: 1500,
          reviewedNote: true,
          result: "PLAYED",
          asr: "FALLBACK",
          draftChars: 15,
          finalChars: 15,
          output: "BLUETOOTH",
          timings: { ttsStartMs: 1850 },
        },
      ],
    };
    window.TingCueNative = {
      call(id, method) {
        if (method === "clearDiagnostics") present = false;
        if (method === "exportDiagnostics") document.body.dataset.saved = "yes";
        const value =
          method === "state"
            ? {
                phase: "idle",
                ui: "zh",
                lang: "zh",
                speechLang: "zh",
                topic: "",
                scene: "discussion",
                pinned: "",
                lines: [],
                refs: [],
                revision: 0,
                working: 0,
                notice: "",
                key: true,
                cloudAsr: false,
                recording: "off",
                recordingSamples: 0,
                cue: "",
                partial: "",
                delay: null,
              }
            : method === "list" || method === "prefs"
              ? []
              : method === "diagnostics" && present
                ? report
                : null;
        window.tingcueReply!({ id, value });
      },
    };
  });
  await page.goto("/");
  await page.getByText("设置", { exact: true }).click();
  await page.getByText("查看上一场").click();
  await expect(page.getByText("#1 模型判断应等待")).toBeVisible();
  await expect(page.getByText("播放器起播 1.85 s · 蓝牙")).toBeVisible();
  await expect(page.getByText("录音保存中断 · 8.5 s")).toBeVisible();
  await expect(page.getByText(/最后人声 0:04/)).toBeVisible();
  await expect(page.getByText(/最长连续全零 3.6/)).toBeVisible();
  await expect(page.getByText("已复核是否需要回复")).toBeVisible();
  await page.getByText("预览导出内容").click();
  await expect(page.locator(".diagnosticCard pre")).toContainText(
    '"ttsStartMs": 1850',
  );
  await expect(page.locator("body")).not.toHaveAttribute("data-saved", "yes");
  await page.getByText("保存诊断文件").click();
  await expect(page.locator("body")).toHaveAttribute("data-saved", "yes");
  await page.getByText("清空诊断").click();
  await page.getByText("查看上一场").click();
  await expect(page.getByText("暂无诊断记录")).toBeVisible();
  await expect(page.locator(".diagnosticCard pre")).toHaveCount(0);
});
