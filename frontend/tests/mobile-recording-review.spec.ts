// SPDX-License-Identifier: AGPL-3.0-only
import { test, expect, type Page } from "@playwright/test";
async function setup(page: Page) {
  await page.addInitScript(() => {
    const organizer = {
      revision: 0,
      current: "",
      latest: "",
      auto: false,
      defaults: { summary: true, insights: true, tasks: true },
    };
    const state = {
      ui: "zh",
      lang: "zh",
      scene: "discussion",
      phase: "idle",
      key: true,
      notice: "",
      lines: [],
      refs: [],
      knowledgeHub: true,
      fileInsights: true,
      working: 0,
      recordOnly: false,
      beanPaired: false,
      beanManager: true,
      beanReconnect: true,
      testingBean: false,
      testingMic: false,
      usingBean: false,
      recording: "off",
      recordingSamples: 0,
      revision: 1,
      topic: "",
      pinned: "",
      cue: "",
      organizer,
    };
    const link = {
      rssi: -58,
      weakest: -76,
      lost: 3,
      received: 2250,
      outages: 1,
      retries: 2,
      longestMs: 1520,
      gapCount: 2,
      gaps: [
        { sample: 160000, kind: "loss", ms: 60 },
        { sample: 480000, kind: "outage", ms: 1520 },
      ],
    };
    const quality = {
      samples: 720000,
      rms: -23,
      floor: -62,
      quiet: 72000,
      clipped: 0,
      link,
    };
    let history = [
      {
        time: 1700000000000,
        mode: "mic",
        result: "ok",
        link,
        audio: { ...quality, link: undefined },
      },
    ];
    const old = {
      id: "old",
      kind: "recording",
      audioMs: 45000,
      title: "上周项目讨论",
      text: "已有纪要",
      excerpt: "已有纪要",
      started: Date.now(),
      updated: Date.now(),
      recording: {
        source: "bean",
        quality,
        gaps: [{ sample: 160000, reason: "NO_FRAMES" }],
        samples: 720000,
        status: "ready",
        turns: [],
      },
    };
    if (location.search.includes("recovered")) {
      old.recording.gaps = [];
      Object.assign(link, {
        repair: true,
        restored: 112,
        spans: [{ sample: 160000, end: 195840 }],
        remaining: 0,
        unknownTail: false,
        lost: 112,
        received: 2138,
        gaps: [],
      });
    }
    if (location.search.includes("short-tail")) {
      old.recording.gaps = [];
      Object.assign(link, {
        repair: true,
        restored: 1,
        restoredSamples: 160,
        spans: [{ sample: 160000, end: 160160 }],
        remaining: 2,
        unknownTail: true,
        gaps: [{ sample: 320000, kind: "loss", ms: 40 }],
      });
    }
    const quote = "下周一核对预算";
    const memo = {
      id: "rec-old",
      kind: "file",
      title: "项目整理",
      text: "[00:30] " + quote,
      excerpt: quote,
      updated: Date.now(),
      insightBatches: 1,
      insights: [
        { statement: "核对预算", concept: "预算", page: 2, offset: 8, quote },
      ],
    };
    const calls: { method: string; args: Record<string, unknown> }[] = [];
    let phase = "";
    Object.assign(window, { calls });
    window.TingCueNative = {
      call(id, method, payload) {
        const args = JSON.parse(payload);
        let value: unknown = [];
        let changed = false;
        if (method === "state")
          value = { ...state, organizer: { ...organizer } };
        if (method === "list") value = phase === "saved" ? [old, memo] : [old];
        if (method === "pending") value = 0;
        if (method === "recordingWaveform")
          value = args.preview ? null : [1, 5, 7];
        if (method === "read") value = args.id === old.id ? old : memo;
        if (
          method === "testBean" ||
          method === "beanKey" ||
          method === "playRecording" ||
          method === "start" ||
          (method.startsWith("review.") && method !== "review.list")
        )
          calls.push({ method, args });
        if (method === "bean.clearHistory") history = [];
        if (method === "bean.status")
          value = {
            state: state.testingMic || state.usingBean ? "streaming" : "idle",
            mode: state.testingMic ? "mic" : "capture",
            levels: Array.from({ length: 48 }, (_, i) =>
              Math.round(40 + 22 * Math.sin(i / 3) + 17 * Math.cos(i * 3)),
            ),
            history,
            received: 499,
            lost: 1,
            retries: 0,
            rssi: -54,
            capability: 1,
          };
        if (method === "bean.reconnect") {
          state.beanReconnect = args.enabled;
          changed = true;
        }
        if (method === "bean.mic" || method === "bean.cancel") {
          state.testingBean = state.testingMic = method === "bean.mic";
          changed = true;
        }
        if (method === "beanKey") {
          state.beanPaired = true;
          changed = true;
        }
        if (method === "start") {
          Object.assign(state, {
            phase: "active",
            usingBean: args.bean,
            recordOnly: true,
            recording: "writing",
            recordingSamples: 720000,
          });
          changed = true;
        }
        if (method === "stop") {
          Object.assign(state, {
            phase: "idle",
            recordOnly: false,
            recording: "ready",
          });
          organizer.latest = old.id;
          changed = true;
        }
        if (method === "review.defaults") {
          organizer.auto = args.auto;
          changed = true;
        }
        if (method === "review.list")
          value = phase
            ? [
                {
                  id: old.id,
                  ticket: "v1",
                  phase,
                  done: 1,
                  total: 2,
                  issue: "",
                  doc: memo.id,
                  options: organizer.defaults,
                },
              ]
            : [];
        if (method === "review.start") {
          phase = args.ticket ? "review" : "speech";
          organizer.current = args.ticket ? "" : old.id;
          changed = true;
        }
        if (method === "review.pause") {
          phase = "paused";
          organizer.current = "";
          changed = true;
        }
        if (method === "review.draft")
          value = {
            segments: [{ n: 0, ms: 30000, text: quote }],
            tasks: [{ n: 0, title: quote }],
            summary: "项目讨论",
            insights: [{ n: 0, statement: "需核对预算", concept: "预算" }],
          };
        if (method === "review.save") {
          phase = "saved";
          state.revision++;
          value = memo.id;
          changed = true;
        }
        window.tingcueReply!({ id, value });
        if (changed) {
          organizer.revision++;
          window.dispatchEvent(new Event("tingcue-update"));
        }
      },
    };
  });
  await page.goto("/");
  return (name: string) =>
    page.getByRole("button", { name, exact: true }).click({ timeout: 3500 });
}
const calls = (page: Page) => page.evaluate(() => Reflect.get(window, "calls"));
test("existing recording needs consent, resumes a checkpoint and saves reviewed edits", async ({
  page,
}) => {
  const click = await setup(page);
  await click("知识库");
  await click("录音详情");
  await expect(page.getByText("收音设备 · 蓝牙录音豆")).toBeVisible();
  await click("一键智能整理");
  await click("稍后处理");
  expect(await calls(page)).toEqual([]);
  await click("一键智能整理");
  await click("发送并整理");
  await click("暂停整理");
  await click("继续整理");
  await click("确认继续");
  await click("核对并保存");
  await page.getByLabel("笔记标题").fill("项目整理");
  await page.getByLabel("要点 1").fill("核对预算");
  await page.getByRole("button", { name: "回听 0:30" }).first().click();
  await click("移除待办");
  if (process.env.ME_QA)
    await page.screenshot({
      animations: "disabled",
      path:
        process.env.ME_QA + "/review-" + page.viewportSize()?.width + ".png",
    });
  await click("确认保存到知识库");
  await expect(page.locator(".documentReader")).toBeVisible();
  expect(await calls(page)).toMatchObject([
    { method: "review.start", args: { id: "old", confirmed: true } },
    { method: "review.pause" },
    {
      method: "review.start",
      args: { id: "old", ticket: "v1", confirmed: true },
    },
    { method: "review.draft" },
    { method: "playRecording", args: { id: "old", ms: 30000 } },
    {
      method: "review.save",
      args: {
        id: "old",
        title: "项目整理",
        tasks: [],
        insights: [{ statement: "核对预算" }],
      },
    },
  ]);
  await click("知识要点");
  await click("查看原文 1");
  await click("回听 00:30");
  await expect
    .poll(async () => (await calls(page)).at(-1))
    .toMatchObject({ method: "playRecording", args: { id: "old", ms: 30000 } });
  await expect(page.getByText("查看整理笔记")).toBeVisible();
});
test("record-only completion stays local until requested and automatic processing is opt-in", async ({
  page,
}) => {
  const click = await setup(page);
  await click("纯录音");
  await click("开始录音");
  await click("结束录音");
  await expect(page.getByText("一键智能整理")).toBeVisible();
  expect(await calls(page)).toEqual([
    { method: "start", args: { recordOnly: true } },
  ]);
  await page.locator(".reviewPrefs").click();
  await page.getByLabel("今后纯录音结束后自动整理").check();
  await click("同意并开启");
  await expect(page.getByText(/结束后自动发送/)).toBeVisible();
  expect(await calls(page)).toMatchObject([
    { method: "start" },
    { method: "review.defaults", args: { auto: true, confirmed: true } },
  ]);
});

test("Bean pairing and self-test do not start a session", async ({ page }) => {
  const click = await setup(page);
  await click("收音设备");
  await page.getByRole("radio", { name: "蓝牙录音豆" }).click();
  await expect(page.getByRole("button", { name: "开始聆听" })).toBeDisabled();
  await click("输入录音豆配对码");
  await click("连接自检");
  await expect(page.getByText("自检只传测试音，不开启麦克风。")).toBeVisible();
  await click("纯录音");
  await click("开始录音");
  await expect(page.getByText("蓝牙录音豆 · 正在收音")).toBeVisible();
  await expect(page.getByText(/丢包 0.20%/)).toBeVisible();
  expect(await calls(page)).toEqual([
    { method: "beanKey", args: {} },
    { method: "testBean", args: {} },
    { method: "start", args: { recordOnly: true, bean: true } },
  ]);
});
test("live cues honor the selected Bean input", async ({ page }) => {
  const click = await setup(page);
  await click("收音设备");
  await page.getByRole("radio", { name: "蓝牙录音豆" }).click();
  await click("输入录音豆配对码");
  await click("开始聆听");
  expect((await calls(page)).at(-1)).toMatchObject({
    method: "start",
    args: { bean: true },
  });
});

test("Bean management separates pairing, test, local mic level and reconnect preference", async ({
  page,
}, testInfo) => {
  const click = await setup(page);
  await click("我的");
  await page.getByRole("button", { name: /我的设备/ }).click();
  await click("输入录音豆配对码");
  await expect(page.getByText("已配对 · 待机")).toBeVisible();
  const toggle = page.getByRole("switch", { name: "断线自动重连" });
  await expect(toggle).toBeChecked();
  await toggle.click();
  await expect(toggle).not.toBeChecked();
  await toggle.click();
  if (process.env.BEAN_QA)
    await page.screenshot({
      path: process.env.BEAN_QA + "/" + testInfo.project.name + "-manage.png",
    });
  await click("麦克风测试");
  await expect(page.getByText("麦克风测试中")).toBeVisible();
  await expect(toggle).toBeDisabled();
  await expect(page.getByText("-54 dBm")).toBeVisible();
  await expect(page.getByText("0.20%")).toBeVisible();
  if (process.env.BEAN_QA)
    await page.screenshot({
      path: process.env.BEAN_QA + "/" + testInfo.project.name + ".png",
    });
  await click("停止测试");
  await expect(page.getByText("已配对 · 待机")).toBeVisible();
  await expect(toggle).toBeEnabled();
  await click("麦克风测试");
  await expect(page.getByText("麦克风测试中")).toBeVisible();
  await click("返回");
  await expect(page.getByText("录音豆已配对")).toBeVisible();
  expect(await calls(page)).toEqual([{ method: "beanKey", args: {} }]);
});

test("quality separates BLE loss and interruptions, with saved-time replay", async ({
  page,
}, testInfo) => {
  const click = await setup(page);
  await click("知识库");
  await click("录音详情");
  const report = page.locator(".qualityBox");
  await report.locator("summary").click();
  await expect(report.getByText("-62 dBFS")).toBeVisible();
  await expect(report.getByText("10.00%")).toBeVisible();
  await expect(report.getByText("0.13%")).toBeVisible();
  await expect(report.getByText("1.52 s", { exact: true })).toBeVisible();
  await expect(report.getByRole("button")).toHaveCount(2);
  await expect(report.getByText("丢帧 · 60 ms")).toBeVisible();
  expect(
    await report.evaluate((e) => e.scrollWidth <= e.clientWidth + 1),
  ).toBeTruthy();
  if (process.env.QA41)
    await page.screenshot({
      animations: "disabled",
      path: process.env.QA41 + "/" + testInfo.project.name + "-quality.png",
    });
  await report.getByRole("button", { name: /断线，收帧间隔 1.52 s/ }).click();
  expect(await calls(page)).toEqual([
    { method: "playRecording", args: { id: "old", ms: 27000 } },
  ]);
});

test("check history is local, requires confirmation to clear", async ({
  page,
}, testInfo) => {
  const click = await setup(page);
  await click("我的");
  await page.getByRole("button", { name: /我的设备/ }).click();
  await click("输入录音豆配对码");
  const report = page.locator(".qualityBox");
  await report.locator("summary").click();
  await expect(report.getByText("-76 dBm")).toBeVisible();
  await report.scrollIntoViewIfNeeded();
  if (process.env.QA41)
    await page.screenshot({
      animations: "disabled",
      path: process.env.QA41 + "/" + testInfo.project.name + "-history.png",
    });
  await click("清空测试记录");
  await click("确认清空");
  await expect(report).toHaveCount(0);
});

test("offline mic permission is explicit and limited to one local Bean session", async ({
  page,
}) => {
  const click = await setup(page);
  await click("收音设备");
  await page.getByRole("radio", { name: "蓝牙录音豆" }).click();
  await click("输入录音豆配对码");
  const optIn = page.getByRole("checkbox", { name: /本次允许断线补传/ });
  await expect(optIn).toHaveCount(0);
  await click("纯录音");
  await expect(optIn).not.toBeChecked();
  await optIn.check();
  await click("开始录音");
  expect((await calls(page)).at(-1)).toEqual({
    method: "start",
    args: { recordOnly: true, bean: true, repair: true },
  });
  await click("结束录音");
  await expect(optIn).not.toBeChecked();
});

test("repaired link gaps are not counted again as missing audio", async ({
  page,
}, testInfo) => {
  const click = await setup(page);
  await page.goto("/?recovered");
  await click("知识库");
  await click("录音详情");
  const report = page.locator(".qualityBox");
  await expect(report.getByText("补回 2.24 s · 仍缺失 0 ms")).toBeVisible();
  await report.locator("summary").click();
  await expect(report.getByText("成功补回")).toBeVisible();
  await expect(report.getByText("补传前缺帧率", { exact: true })).toBeVisible();
  await expect(
    report.getByRole("button", { name: /已补回 · 2.24 s/ }),
  ).toBeVisible();
  if (process.env.QA42)
    await page.screenshot({
      path: process.env.QA42 + "/" + testInfo.project.name + "-report.png",
      animations: "disabled",
    });
});

test("short repairs and an unconfirmed tail retain saved playback coordinates", async ({
  page,
}) => {
  const click = await setup(page);
  await page.goto("/?short-tail");
  await click("知识库");
  await click("录音详情");
  const report = page.locator(".qualityBox");
  await expect(report.getByText("尾部未确认，请回听核对")).toBeVisible();
  await report.locator("summary").click();
  await expect(
    report.getByRole("button", { name: /已补回 · 0.01 s/ }),
  ).toBeVisible();
  await expect(
    report.getByRole("button", { name: /丢帧 · 40 ms/ }),
  ).toBeVisible();
  await report.getByRole("button", { name: /尾部未确认/ }).click();
  expect(await calls(page)).toEqual([
    { method: "playRecording", args: { id: "old", ms: 42000 } },
  ]);
});
