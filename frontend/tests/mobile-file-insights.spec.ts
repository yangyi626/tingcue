// SPDX-License-Identifier: AGPL-3.0-only
import { test, expect, type Page } from "@playwright/test";

async function setup(page: Page, filename: string, mode = "ok") {
  await page.addInitScript(
    ({ filename, mode }) => {
      const quote = "试点期间断网仍需正常验票。";
      const points = [
        "活动前一天核对报名人数，按参与者选择的时段准备各条路线的纸质地图。",
        "每组安排一名领队和一名收队志愿者，两人都要熟悉最近的集合点。",
        "临时改道时，先在入口更新路线图，再通知各组领队说明变化。",
        "沿路的观察点用编号标记，便于回到服务台后核对观测记录。",
        "遇到同一地点的多次记录，先核对观测时间和照片，再决定是否合并。",
        "活动结束时按小组清点望远镜和笔记本，将借还数量填入登记表。",
        "整理观察记录时保留原始编号，遇到难以确认的物种可请志愿者复查。",
        "定期复查步道标识，及时更换褪色或损坏的说明牌。",
        "下次活动前根据实际步行时间调整路线，预留休息和交流时间。",
      ];
      const text =
        mode === "reader"
          ? [
              "# 青溪公园 Nature Walk 观察日",
              "## 周末自然观察活动的路线规划、志愿者分工与记录整理",
              "**志愿者手册**　｜　春季版",
              "> 每个观察点都有一个编号，记下它就能在地图上找到这个位置。",
              "沿西门的木栈道向北走，在第一座石桥旁集合。领队会在这里发放观察地图、铅笔和记录卡。",
              "## 一、活动准备",
              ...points.slice(0, 3),
              "## 二、沿途观察",
              ...points.slice(3, 5),
              "## 三、活动结束后",
              ...points.slice(5),
              ...Array(5).fill(points.join("\n\n")),
            ].join("\n\n")
          : "# 蓝鹭项目试点计划\n\n" + quote + "\n\n上线前必须完成故障演练。";
      const doc = {
        id: "id1",
        title: filename,
        kind: filename.endsWith(".md") ? "markdown" : "file",
        updated: 20,
        project: "",
        enabled: true,
        insightBatches: 2,
        insights:
          mode === "reader"
            ? points.map((statement, index) => ({
                statement,
                quote: statement,
                offset: text.indexOf(statement),
                page: 1,
                chunk: index + 1,
              }))
            : [],
        text,
      };
      const calls: string[] = [];
      Object.assign(window, { calls });
      window.TingCueNative = {
        call(id, method, payload) {
          const args = JSON.parse(payload);
          if (method.startsWith("file.")) calls.push(method);
          let value: unknown = [];
          switch (method) {
            case "state":
              value = {
                ui: "zh",
                lang: "zh",
                scene: "discussion",
                phase: "idle",
                fileInsights: true,
                notice: "",
                topic: "",
                pinned: "",
                revision: doc.updated,
                working: 0,
                key: mode !== "noKey",
                delay: null,
                recording: "off",
                recordingSamples: 0,
                cue: "",
                lines: [],
                refs: [],
              };
              break;
            case "list":
              value = [doc];
              break;
            case "pending":
              value = 0;
              break;
            case "read":
              value = doc;
              break;
            case "file.insights.extract": {
              if (
                !args.confirmed ||
                args.updated !== 20 ||
                args.id !== "id1" ||
                args.text ||
                !args.ticket
              )
                throw Error("unconfirmed");
              if (mode === "pending") return;
              if (
                (mode === "failed" && args.batch === 1) ||
                mode === "invalid" ||
                mode === "format" ||
                (mode === "stale" && args.batch === 1)
              ) {
                window.tingcueReply!({
                  id,
                  value: null,
                  error:
                    mode === "format"
                      ? "insightFormat"
                      : mode === "stale"
                        ? "STALE"
                        : "insightInvalid",
                });
                return;
              }
              const excerpt =
                args.batch === 0 ? quote : "上线前必须完成故障演练。";
              value = {
                skipped: mode === "mixed" && args.batch === 0 ? 1 : 0,
                items: [
                  {
                    statement:
                      args.batch === 0
                        ? "试点优先保障离线验票。"
                        : "上线前须完成故障演练。",
                    quote: excerpt,
                    offset: text.indexOf(excerpt),
                    page: filename.endsWith(".pdf") ? args.batch + 2 : 1,
                    chunk: args.batch + 11,
                  },
                ],
              };
              break;
            }
            case "file.insights.save": {
              if (
                args.id !== doc.id ||
                args.updated !== doc.updated ||
                args.text
              )
                throw Error("stale");
              doc.insights = args.items;
              doc.updated++;
              window.dispatchEvent(new Event("tingcue-update"));
              value = true;
            }
          }
          window.tingcueReply!({ id, value });
        },
      };
    },
    { filename, mode },
  );
  await page.goto("/");
  const click = (name: string) =>
    page.getByRole("button", { name, exact: true }).click({ timeout: 4000 });
  await click("知识库");
  await click("我的资料");
  await click(filename);
  return click;
}
const calls = (page: Page) =>
  page.evaluate(() => (window as unknown as { calls: string[] }).calls);
for (const suffix of ["md", "pdf", "txt"]) {
  test(
    "review and trace " + suffix + " insights without changing source",
    async ({ page }, info) => {
      const click = await setup(page, "试点计划." + suffix);
      await click("提炼知识");
      await expect(page.getByText(/分 2 次发送/)).toBeVisible();
      expect(await calls(page)).toEqual([]);
      await click("发送并提炼");
      await expect(page.locator(".insightDraft")).toHaveCount(2);
      expect(await calls(page)).toEqual([
        "file.insights.extract",
        "file.insights.extract",
      ]);
      if (suffix === "pdf")
        await expect(page.locator(".insightDraft").last()).toContainText(
          "第 3 页",
        );
      if (
        process.env.ME_QA &&
        suffix === "pdf" &&
        info.project.name === "phone"
      )
        await page.screenshot({
          animations: "disabled",
          path: process.env.ME_QA + "/review.png",
        });
      await page
        .getByRole("textbox", { name: "要点 1", exact: true })
        .fill("试点必须支持离线验票。");
      await click("移除要点 2");
      await click("保存要点");
      await expect(page.locator(".fileInsights li")).toHaveCount(1);
      await expect(page.locator(".fileInsights li")).toContainText(
        "试点必须支持离线验票。",
      );
      if (process.env.ME_QA && suffix === "md" && info.project.name === "phone")
        await page.screenshot({
          animations: "disabled",
          path: process.env.ME_QA + "/saved.png",
        });
      await click("查看原文 1");
      await expect(page.locator("p.readerText mark")).toHaveText(
        "试点期间断网仍需正常验票。",
      );
      await expect(page.locator("p.readerText")).toContainText(
        "上线前必须完成故障演练。",
      );
      await click("返回要点 1");
      await click("编辑");
      await click("移除要点 1");
      await click("清除已存要点");
      await expect(
        page.getByRole("button", { name: "提炼知识", exact: true }),
      ).toBeVisible();
      await expect(page.locator("p.readerText mark")).toHaveCount(0);
    },
  );
}
test("unusable responses, source changes and cancellation keep originals intact", async ({
  page,
}) => {
  for (const mode of ["invalid", "format", "stale", "pending", "noKey"]) {
    const click = await setup(page, "试点.txt", mode);
    await click("提炼知识");
    if (mode === "noKey") {
      await expect(
        page.getByRole("button", { name: "发送并提炼" }),
      ).toBeDisabled();
      expect(await calls(page)).toEqual([]);
    } else {
      await click("发送并提炼");
      if (mode === "pending") {
        await click("停止提炼");
        expect(await calls(page)).toEqual([
          "file.insights.extract",
          "file.insights.cancel",
        ]);
      } else {
        await expect(page.getByRole("alert")).toContainText(
          mode === "stale"
            ? "文件已变化"
            : mode === "format"
              ? "格式异常"
              : "均无法定位",
        );
        expect(await calls(page)).toEqual([
          "file.insights.extract",
          "file.insights.extract",
        ]);
      }
    }
    await expect(page.locator(".fileInsights li")).toHaveCount(0);
    await expect(page.locator("p.readerText")).toContainText(
      "试点期间断网仍需正常验票。",
    );
  }
});

for (const mode of ["failed", "mixed"]) {
  test(
    "review partial results without a retry " + mode,
    async ({ page }, info) => {
      const click = await setup(page, "试点.md", mode);
      await click("提炼知识");
      await click("发送并提炼");
      const count = mode === "failed" ? 1 : 2;
      await expect(page.locator(".insightDraft")).toHaveCount(count);
      await expect(page.locator(".insightPartial")).toContainText(
        mode === "failed" ? "第 2 批" : "跳过了 1 条",
      );
      expect(await calls(page)).toEqual([
        "file.insights.extract",
        "file.insights.extract",
      ]);
      if (
        process.env.ME_QA &&
        info.project.name === "phone" &&
        mode === "failed"
      )
        await page.screenshot({
          animations: "disabled",
          path: process.env.ME_QA + "/partial.png",
        });
      await click("保存要点");
      await expect(page.locator(".fileInsights li")).toHaveCount(count);
      expect(await calls(page)).toEqual([
        "file.insights.extract",
        "file.insights.extract",
        "file.insights.save",
      ]);
      await click("查看原文 1");
      await expect(page.locator("p.readerText mark")).toHaveText(
        "试点期间断网仍需正常验票。",
      );
    },
  );
}

test("long documents have a compact reader, outline and reversible source jumps", async ({
  page,
}, info) => {
  const filename =
    "青溪公园 Nature Walk 观察日——周末自然观察活动的路线规划、志愿者分工与记录整理.md";
  const click = await setup(page, filename, "reader");
  const doc = page.locator(".documentReader");
  const scroll = doc.locator(".docScroll");
  const position = () => scroll.evaluate((el) => el.scrollTop);
  const shot = async (name: string) => {
    if (process.env.ME_QA)
      await page.screenshot({
        animations: "disabled",
        path:
          process.env.ME_QA +
          "/reader-" +
          info.project.name +
          "-" +
          name +
          ".png",
      });
  };
  await expect(doc.locator(".mdPage h1")).toBeInViewport();
  await expect(doc.locator(".fileInsights")).toHaveCount(0);
  await expect(doc.locator(".docToolbar")).toHaveCount(1);
  expect((await doc.locator(".docToolbar").boundingBox())!.height).toBeLessThan(
    64,
  );
  await shot("read");
  await click("文档详情");
  await expect(page.locator(".docFilename")).toHaveText(filename);
  await page.keyboard.press("Escape");
  await click("目录");
  await shot("outline");
  await click("三、活动结束后");
  await expect(doc.locator(".mdPage h2").last()).toBeInViewport();
  await expect.poll(position).toBeGreaterThan(100);
  const readPosition = await position();
  await click("知识要点");
  await expect(doc.locator(".fileInsights li")).toHaveCount(9);
  await shot("insights");
  await scroll.evaluate((el) => (el.scrollTop = el.scrollHeight));
  const last = await position();
  await click("查看原文 8");
  await expect(doc.locator("mark")).toBeInViewport();
  await expect(doc.locator("mark")).toContainText("定期复查");
  await shot("source");
  await click("返回要点 8");
  await expect.poll(position).toBe(last);
  await expect(page.getByRole("button", { name: "查看原文 8" })).toBeFocused();
  await click("阅读");
  await expect.poll(position).toBe(readPosition);
  await expect(doc.locator("mark")).toHaveCount(0);
  await click("返回");
  await expect(doc).toHaveCount(0);
  expect(await calls(page)).toEqual([]);
});

test("reviewed decision logic survives editing and keeps the original passage", async ({
  page,
}) => {
  const click = await setup(page, "试点计划.md");
  await click("提炼知识");
  await click("发送并提炼");
  await click("移除要点 2");
  await page.locator(".logicReview summary").click();
  await page.getByLabel("概念", { exact: true }).fill("离线验票");
  await page.getByLabel("适用条件", { exact: true }).fill("试点期间断网");
  await page.getByLabel("具体做法", { exact: true }).fill("保留本机验票能力");
  await click("保存要点");
  await expect(page.locator(".logicLines")).toContainText("试点期间断网");
  await click("编辑");
  await expect(page.getByLabel("概念", { exact: true })).toHaveValue(
    "离线验票",
  );
  await expect(page.locator(".insightDraft blockquote")).toContainText(
    "试点期间断网仍需正常验票",
  );
});
