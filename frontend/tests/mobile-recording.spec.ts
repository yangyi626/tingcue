import { expect, test } from "@playwright/test";
import type { MobileState } from "../src/features/mobile/bridge";

test("default to recording and denoising, replay a turn, and keep the note after deleting audio", async ({
  page,
}) => {
  await page.addInitScript(() => {
    const state: MobileState = {
      phase: "idle",
      recording: "off",
      recordingSamples: 0,
      recordOnly: false,
      listening: "ZERO",
      turnStatus: "NOTE",
      cue: "",
      delay: null,
      refs: [],
      lines: [],
      notice: "",
      key: true,
      styleOptIn: true,
      ui: "zh",
      lang: "zh",
      topic: "",
      scene: "discussion",
      pinned: "",
      revision: 0,
      working: 0,
    };
    window.addEventListener("qa-faint", () => {
      state.listening = "FAINT";
      window.dispatchEvent(new Event("tingcue-update"));
    });
    const note = {
      id: "example",
      title: "项目讨论",
      kind: "meeting",
      excerpt: "",
      audioMs: 40000,
    };
    let deleted = false;
    window.TingCueNative = {
      call(id, method, payload) {
        const args = JSON.parse(payload);
        let value: unknown = null;
        if (method === "state") value = { ...state };
        if (method === "list")
          value = [{ ...note, audioMs: deleted ? 0 : 40000 }];
        if (method === "recordingWaveform")
          value = args.preview ? null : [0, 3, 160, 40, 0];
        if (method === "renameMeeting") {
          note.title = args.title;
          state.revision++;
          value = true;
          window.dispatchEvent(new Event("tingcue-update"));
        }
        if (method === "pending") value = 0;
        if (method === "start" || method === "stop") {
          if (method === "start")
            document.body.dataset.denoise = String(args.denoise);
          state.phase = method === "start" ? "active" : "idle";
          state.recording = args.keepAudio ? "writing" : "off";
          window.dispatchEvent(new Event("tingcue-update"));
        }
        if (method === "read")
          value = {
            ...note,
            text: "会议笔记保留",
            personalPaused: true,
            speakers: [
              {
                n: 1,
                revision: 1,
                identity: "UNKNOWN",
                origin: "unassigned",
                text: "会议中的测试发言",
              },
              {
                n: 2,
                revision: 2,
                identity: "SELF",
                origin: "manual",
                text: "我汇报时先讲结论。",
              },
            ],
            recording: {
              status: deleted ? "deleted" : "interrupted",
              gaps: deleted
                ? []
                : [
                    { sample: 66560, end: 150272, reason: "DIGITAL_SILENCE" },
                    { sample: 160000, reason: "DEAD_OBJECT" },
                    { sample: 240000, end: 320000, reason: "FAINT" },
                  ],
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
  await expect(toggle).toBeChecked();
  const clean = page.getByRole("checkbox", { name: "AI 降噪", exact: true });
  await expect(clean).toBeChecked();
  await expect(page.locator(".audioOptions")).not.toContainText("实验");
  await expect(page.locator(".cloudHint")).toContainText(
    "上传至 DeepSeek 转写，按量计费",
  );

  await expect(page.getByText(/无法隔离旁人说话/)).toBeVisible();
  const viewport = page.viewportSize();
  if (viewport && viewport.width < 500) {
    await page.setViewportSize({ width: 320, height: 680 });
    await expect
      .poll(() =>
        page.evaluate(
          () =>
            document.querySelector("nav")!.getBoundingClientRect().top -
            document.querySelector(".stageControls")!.getBoundingClientRect()
              .bottom,
        ),
      )
      .toBeGreaterThanOrEqual(0);
    await page.setViewportSize(viewport);
  }

  await page.getByRole("button", { name: "开始聆听" }).click();
  await expect(page.locator("body")).toHaveAttribute("data-denoise", "true");
  await expect(page.getByText(/保存本场录音/)).toBeVisible();
  await expect(
    page.getByText(/听不到声音，请检查麦克风是否静音/),
  ).toBeVisible();
  await page.evaluate(() => window.dispatchEvent(new Event("qa-faint")));
  await expect(page.getByText(/声音较轻，请靠近麦克风/)).toHaveAttribute(
    "data-warn",
    "true",
  );
  await expect(page.locator(".listeningStatus")).not.toContainText("上一段");
  await page.getByRole("button", { name: "结束会话" }).click();
  await expect(toggle).toBeChecked();
  await expect(clean).toBeChecked();
  await toggle.uncheck();
  await clean.uncheck();
  await page.getByRole("button", { name: "开始聆听" }).click();
  await expect(page.locator("body")).toHaveAttribute("data-denoise", "false");
  await expect(page.getByText(/保存本场录音/)).toHaveCount(0);
  await page.getByRole("button", { name: "结束会话" }).click();
  await expect(toggle).toBeChecked();
  await expect(clean).toBeChecked();
  await page.getByRole("button", { name: "知识库", exact: true }).click();
  await page.getByRole("button", { name: "更多操作 · 项目讨论" }).click();
  await page.getByRole("button", { name: "重命名会议" }).click();
  await page.getByLabel("会议标题").fill("  ");
  await expect(
    page.getByRole("button", { name: "保存", exact: true }),
  ).toBeDisabled();
  await page.getByLabel("会议标题").fill("交付计划");
  await page.getByRole("button", { name: "保存", exact: true }).click();
  await page.getByRole("button", { name: "交付计划", exact: true }).click();
  await expect(page.locator(".waveTrack rect")).toHaveCount(5);
  await expect(page.locator(".waveTurns i")).toHaveCSS("left", /px/);
  const slider = page.getByRole("slider", { name: "播放位置" });
  const box = (await slider.boundingBox())!;
  await page.mouse.click(box.x + box.width * 0.5, box.y + box.height / 2);
  await expect
    .poll(async () => Number(await slider.inputValue()))
    .toBeCloseTo(20000, -3);
  await page.getByRole("button", { name: "播放", exact: true }).click();
  await expect
    .poll(async () =>
      Number(await page.locator("body").getAttribute("data-seek")),
    )
    .toBeCloseTo(20000, -3);
  await expect(page.getByText(/麦克风曾重启/)).toBeVisible();
  await expect(page.getByText(/0:15–0:20 · 录音接近静音/)).toBeVisible();
  await page
    .getByText(/0:04–0:09 · 这段录音没有声音/)
    .getByRole("button")
    .click();
  await expect(page.locator("body")).toHaveAttribute("data-seek", "1160");
  await page
    .getByText(/麦克风曾重启/)
    .getByRole("button")
    .click();
  await expect(page.locator("body")).toHaveAttribute("data-seek", "7000");
  await page.getByText(/^逐句转写/).click();
  await page.getByRole("button", { name: "0:30 ▶" }).click();
  await expect(page.locator("body")).toHaveAttribute("data-seek", "29700");
  const review = page.getByText(/^核对发言人/);
  const left = (selector: string) =>
    page.locator(selector).evaluate((el) => el.getBoundingClientRect().left);
  await expect(review).toBeVisible();
  expect(
    Math.abs(
      (await left(".turnReview > summary")) -
        (await left(".timedLines > summary")),
    ),
  ).toBeLessThan(1);
  await review.click();
  await page.getByRole("button", { name: /会议中的测试发言/ }).click();
  const editor = page.getByRole("dialog", { name: "核对原句" });
  await expect(editor).toBeVisible();
  await expect(editor.locator(":scope > .sheetBody")).toHaveCSS("gap", "16px");
  await page.keyboard.press("Escape");
  await expect(editor).toHaveCount(0);
  await page.getByRole("button", { name: /我汇报时先讲结论/ }).click();
  await expect(editor.getByText("个性化已暂停，暂不分析这句。")).toBeVisible();
  await expect(
    editor.getByRole("button", { name: "分析这句习惯" }),
  ).toHaveCount(0);
  await expect(editor.getByLabel("原句", { exact: true })).toBeEditable();
  if (process.env.ME_QA)
    await page.screenshot({
      animations: "disabled",
      path: `${process.env.ME_QA}/paused-${test.info().project.name}.png`,
    });
  await page.keyboard.press("Escape");
  await expect(editor).toHaveCount(0);
  await page.getByRole("button", { name: "仅删除录音" }).click();
  const confirmation = page.getByRole("dialog", { name: "仅删除这段录音？" });
  const insets = await confirmation.locator(".sheetActions").evaluate((el) => {
    const parent = el.closest("dialog")!.getBoundingClientRect();
    const row = el.getBoundingClientRect();
    return Math.min(row.left - parent.left, parent.right - row.right);
  });
  expect(insets).toBeGreaterThanOrEqual(14);
  await expect(confirmation.locator(".sheetClose")).toBeVisible();
  await page.getByRole("button", { name: "确认仅删除录音" }).click();
  await expect(page.getByRole("button", { name: "0:30 ▶" })).toHaveCount(0);
  await expect(page.getByText("回听附近")).toHaveCount(0);
  await expect(page.getByText("核对预算")).toBeVisible();
  await expect(page.getByText("会议笔记保留")).toBeVisible();
  await expect(slider).toHaveCount(0);
});
