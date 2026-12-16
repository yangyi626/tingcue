import { test, expect, type Page } from "@playwright/test";
async function setup(page: Page) {
  await page.addInitScript(() => {
    const docs = ["雨季施工方案", "现场巡检.csv", "班组培训.mp4"].map(
      (title, i) => ({
        id: ["web-abc", "sheet", "media-test"][i],
        title,
        kind: "file",
        updated: Date.now() + i,
        enabled: true,
        insightBatches: 1,
        text: "首批试验结束。\n雨天先覆盖物料，防止包装受潮。",
        excerpt: "雨天先覆盖物料，防止包装受潮。",
      }),
    );
    const facts = docs.map((d, i) => ({
      id: d.id,
      updated: d.updated,
      concept: "物料防潮",
      statement: [
        "预计降雨时，先为露天物料加盖防水布。",
        "巡检记录中，露天存放的物料有受潮风险。",
        "交接班时检查防水布是否固定。",
      ][i],
      basis: "包装受潮后不能直接入库。",
      scope: "雨季露天存放",
      method: "先覆盖物料，再检查防水布。",
      offset: 8,
      length: 8,
    }));
    const state = {
      ui: "zh",
      lang: "zh",
      scene: "discussion",
      phase: "idle",
      key: false,
      notice: "",
      lines: [],
      refs: [],
      imageImport: true,
      knowledgeHub: true,
      personal: true,
      twinCenter: true,
      fileInsights: true,
      working: 0,
      recordOnly: false,
      recording: "off",
      recordingSamples: 0,
      revision: 1,
      topic: "",
      pinned: "",
      cue: "",
    };
    const calls: string[] = [];
    Object.assign(window, { calls });
    window.TingCueNative = {
      call(id, method, payload) {
        const args = JSON.parse(payload);
        let value: unknown = [];
        if (method === "state") value = { ...state };
        if (method === "personal.center") value = { items: [], tips: [] };
        if (method === "personal.get")
          value = { fields: {}, flags: {}, revision: 1, welcomed: true };
        if (method === "list") value = docs;
        if (method === "pending") value = 0;
        if (method === "knowledge.graph") value = facts;
        if (method === "read") value = docs.find((d) => d.id === args.id);
        if (method === "link.import" && args.confirmed) value = docs[0].id;
        if (method === "start" && args.recordOnly)
          Object.assign(state, {
            phase: "active",
            recordOnly: true,
            recording: "writing",
            recordingSamples: 32000,
          });
        if (method === "stop")
          Object.assign(state, {
            phase: "idle",
            recordOnly: false,
            recording: "ready",
          });
        if (
          method === "import" ||
          method === "media.pick" ||
          method === "link.import" ||
          method === "start" ||
          method === "stop" ||
          method.includes("voice")
        )
          calls.push(method + ":" + JSON.stringify(args));
        window.tingcueReply!({ id, value });
        if (method === "start" || method === "stop")
          window.dispatchEvent(new Event("tingcue-update"));
      },
    };
  });
  await page.goto("/");
  return (name: string) =>
    page.getByRole("button", { name, exact: true }).click({ timeout: 3500 });
}
async function capture(page: Page, label: string) {
  if (process.env.ME_QA)
    await page.screenshot({
      path:
        process.env.ME_QA +
        "/" +
        label +
        "-" +
        page.viewportSize()?.width +
        ".png",
      animations: "disabled",
    });
}
test("offline recorder sends no coach options or preview", async ({ page }) => {
  const click = await setup(page);
  await click("纯录音");
  await expect(page.getByText("试听播报")).toHaveCount(0);
  await click("开始录音");
  await expect(page.locator(".localRecorder output")).toHaveText("0:02");
  await capture(page, "recorder");
  await click("结束录音");
  await expect(page.getByText("开始录音")).toBeVisible();
  expect(await page.evaluate(() => Reflect.get(window, "calls"))).toEqual([
    'start:{"recordOnly":true}',
    "stop:{}",
  ]);
});
test("library imports and a concept opens its exact source", async ({
  page,
}) => {
  const click = await setup(page);
  await click("我的");
  await expect(page.getByText("分身眼中的我")).toBeVisible();
  await click("知识库");
  await expect(page.locator(".docSwitch button")).toHaveText([
    "会议记录",
    "我的资料",
    "知识图谱",
  ]);
  await expect(page.getByRole("button", { name: "筛选" })).toBeVisible();
  await click("我的资料");
  for (const name of [
    "导入图片",
    "导入文件",
    "网页链接",
    "音视频",
    "数据文件",
    "写笔记",
  ]) {
    await expect(page.getByRole("button", { name, exact: true })).toBeVisible();
  }
  await expect(page.locator(".hubActions")).toBeVisible();
  await capture(page, "hub");
  await click("数据文件");
  await click("音视频");
  await click("网页链接");
  await page.getByPlaceholder("https://…").fill("https://example.org/story");
  await click("读取并保存");
  await expect(page.locator(".documentReader")).toBeVisible();
  await click("返回");
  await click("知识图谱");
  await expect(page.locator(".kmLeaves button")).toHaveCount(3);
  await capture(page, "map");
  await page.locator(".kmLeaves button").last().click();
  await expect(page.locator(".kmFact")).toHaveCount(1);
  await page.locator(".kmFact button").click();
  await expect(page.locator("mark")).toHaveText("雨天先覆盖物料，");
  await click("返回");
  expect((await page.evaluate(() => Reflect.get(window, "calls"))).length).toBe(
    3,
  );
});
