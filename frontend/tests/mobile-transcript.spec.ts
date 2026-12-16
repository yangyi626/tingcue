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
      call(id, method, payload) {
        if (method === "turn.saved") {
          const { after, meeting } = JSON.parse(payload);
          if (meeting !== "long") throw Error("unexpected meeting");
          const lines = Array.from({ length: 26 }, (_, i) => ({
            text:
              i === 0 ? "今天先把交付范围确认下来。" : "现场发言 " + (i + 1),
            n: 3 * i + 1,
            start: i === 25 ? null : 160000 * i,
          })).filter((r) => r.n > after);
          window.tingcueReply!({
            id,
            value: { lines: lines.slice(0, 25), more: lines.length > 25 },
          });
          return;
        }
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
  await patch({ turnStatus: "TRANSCRIBING" });
  await expect(page.locator(".cuePlaceholder")).toContainText("正在转写");
  await patch({ turnStatus: "GENERATING" });
  await expect(page.locator(".cuePlaceholder")).toContainText(
    "正在生成回复建议",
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
  const warning = page.locator(".mobileNotice[role=status]");
  for (const [notice, zh, en] of [
    ["asrNetwork", "这段未能转写", "This segment was missed"],
    ["balance", "账户余额不足", "insufficient balance"],
    ["busy", "请求过于频繁", "rate limit"],
    ["keyDenied", "密钥或权限无效", "Check your key"],
    ["turnBacklog", "处理积压", "Processing fell behind"],
    ["cueNetwork", "这一轮未生成建议", "No reply for this turn"],
    ["cueUnavailable", "请查看转写", "Check the transcript"],
  ] as const) {
    await patch({ notice, ui: "zh" });
    await expect(warning).toContainText(zh);
    await patch({ ui: "en" });
    await expect(warning).toContainText(en);
    await expect(page.locator(".isStop")).toBeInViewport();
    await expect(stream.getByText(question)).toHaveCount(1);
  }
  await patch({ ui: "zh", notice: "" });
  await expect(warning).toHaveCount(0);
  const notice = page.locator(".cueNotice");
  await expect(notice).toHaveCount(0);
  await patch({ cueStatus: "YIELDED" });
  await expect(notice).toHaveText("检测到持续发言，已取消播报");
  await patch({ delay: 1.45 });
  await expect(notice).toHaveText("检测到持续发言，已停止播报");
  await expect(page.locator(".cueMeta")).not.toContainText(/播放器起播|1\.45/);
  await patch({ cueStatus: "SYNTHESIS_FAILED" });
  await expect(notice).toHaveText("语音传输中断，请查看文字");
  await patch({ delay: null });
  await expect(notice).toHaveText("语音生成失败，未播出");
  await patch({ turnStatus: "NOTE" });
  await expect(notice).toHaveText("语音生成失败，未播出");
  await expect(page.locator(".cueText")).toHaveText("先保留离线验票。");
  for (const [cueIssue, text] of [
    ["noKey", "检查模型密钥"],
    ["keyDenied", "检查模型密钥"],
    ["balance", "检查 DeepSeek 余额"],
    ["busy", "语音请求过于频繁"],
    ["voiceNetwork", "检查网络连接"],
  ] as const) {
    await patch({ cueIssue });
    await expect(notice).toContainText(text);
    await expect(page.locator(".cueText")).toHaveText("先保留离线验票。");
  }
  if (process.env.ME_QA)
    await page.screenshot({
      path: `${process.env.ME_QA}/offline-${test.info().project.name}.png`,
    });
  await patch({ cueStatus: "EXPIRED" });
  await expect(notice).toHaveText("建议已过时，未播出");
  await patch({ ui: "en", cueStatus: "PLAYBACK_FAILED", delay: 1.68 });
  await expect(notice).toHaveText("Playback interrupted. Check media output.");
  await patch({ delay: null });
  await expect(notice).toHaveText("Playback unconfirmed. Check media output.");
  await expect(page.locator(".isStop")).toBeInViewport();
  await expect(page.locator(".cueBox")).toHaveJSProperty(
    "scrollWidth",
    await page.locator(".cueBox").evaluate((e) => e.clientWidth),
  );
  if (process.env.ME_QA)
    await page.screenshot({
      path: `${process.env.ME_QA}/playback-${test.info().project.name}.png`,
    });
  await patch({
    ui: "zh",
    cueTurn: 3,
    cueStatus: "PLAYED",
    delay: null,
    turnStatus: "TRANSCRIBING",
  });
  await expect(notice).toHaveCount(0);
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
  await patch({ historyTrimmed: true, meetingId: "long" });
  await expect(page.locator(".countBadge").first()).toHaveText("最近 23");
  const saved = page.getByRole("button", { name: "从头查看已保存的发言" });
  await saved.click();
  const sheet = page.getByRole("dialog", { name: "已保存的发言" });
  const forward = sheet.getByRole("button", { name: "下一页" });
  await expect(sheet.getByText("今天先把交付范围确认下来。")).toBeVisible();
  await expect(sheet.getByText("0:10", { exact: true })).toBeVisible();
  await expect(sheet.locator(".savedTurnsList p")).toHaveCount(25);
  await expect(forward).toBeInViewport();
  const hint = sheet.locator(".sheetHint");
  await expect(hint).toHaveJSProperty(
    "scrollHeight",
    await hint.evaluate((el) => el.clientHeight),
  );
  if (process.env.ME_QA)
    await page.screenshot({
      animations: "disabled",
      path: `${process.env.ME_QA}/saved-${test.info().project.name}.png`,
    });
  await forward.click();
  await expect(sheet.getByText("现场发言 26")).toBeVisible();
  await expect(sheet.getByText("#26")).toBeVisible();
  await expect(forward).toBeDisabled();
  await sheet.getByRole("button", { name: "上一页" }).click();
  await expect(sheet.locator(".savedTurnsList p")).toHaveCount(25);
  await page.keyboard.press("Escape");
  await expect(saved).toBeFocused();
  await patch({ phase: "ending" });
  await expect(page.getByText("正在结束聆听并保存转写，请稍候…")).toBeVisible();
  await expect(page.locator(".stagePrimary")).toBeDisabled();
  await expect(page.locator(".cueText")).toHaveCount(0);
  await patch({ ui: "en", phase: "idle", notice: "transcriptSaveFailed" });
  await expect(warning).toContainText("could not be saved");
  await page
    .getByRole("button", { name: "Read saved speech from the start" })
    .click();
  await expect(
    page.getByRole("dialog", { name: "Saved speech" }),
  ).toBeVisible();
  await patch({
    ui: "zh",
    historyTrimmed: false,
    meetingId: "other",
    notice: "",
  });
  await expect(page.getByRole("dialog")).toHaveCount(0);
  await patch({ phase: "idle", lines: [], cue: "", turnStatus: undefined });
  await expect(page.locator(".transcriptCard")).toHaveCount(0);
  await expect(page.getByLabel("发言场景")).toBeVisible();
  await page.getByRole("button", { name: "我的", exact: true }).click();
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
