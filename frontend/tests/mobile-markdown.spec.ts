// SPDX-License-Identifier: AGPL-3.0-only
import { expect, test, type Page } from "@playwright/test";

async function library(page: Page, ui: string, text: string) {
  await page.addInitScript(
    ({ ui, text }) => {
      const doc = {
        kind: "markdown",
        title: "Pilot.md",
        id: "md-1",
        text,
        enabled: true,
        project: "",
        updated: 100,
      };
      let imported = false;
      window.TingCueNative = {
        call(id, method) {
          let value: unknown = [];
          switch (method) {
            case "state":
              value = {
                ui,
                lang: ui,
                phase: "idle",
                imageImport: true,
                notice: "",
                scene: "discussion",
                topic: "",
                pinned: "",
                revision: Number(imported),
                working: 0,
                key: false,
                delay: null,
                recording: "off",
                recordingSamples: 0,
                cue: "",
                lines: [],
                refs: [],
              };
              break;
            case "pending":
              value = 0;
              break;
            case "import":
              imported = true;
              window.dispatchEvent(new Event("tingcue-update"));
              break;
            case "list":
              value = imported ? [doc] : [];
              break;
            case "read":
              value = doc;
              break;
            case "search":
              value = [
                { ...doc, text: "周五", offset: text.indexOf("周五"), page: 1 },
              ];
              break;
          }
          window.tingcueReply!({ id, value });
        },
      };
    },
    { ui, text },
  );
  await page.goto("/");
  const click = (name: string) =>
    page.getByRole("button", { name, exact: true }).click();
  await click(ui === "zh" ? "知识库" : "Library");
  await click(ui === "zh" ? "我的资料" : "My files");
  await page.getByRole("button", { name: /MD · TXT · PDF/ }).click();
  await click("Pilot.md");
  return click;
}

test("markdown imports locally, switches to exact source and preserves search highlights", async ({
  page,
}) => {
  const text =
    "# 试点交付\n\n**一期范围** 只保留离线验票。\n\n|阶段|日期|\n|---|---|\n|演示|周五|\n\n- [x] 完成原型\n- [ ] 安排试用\n\n> 先确认范围，再调整排期。\n\n```ts\nconst answer = 42;\n```\n\n![图](https://example.invalid/img) [点我](javascript:alert(1))\n\n<img src=https://example.invalid/test onerror=alert(1)>";
  const requests: string[] = [];
  page.on("request", (r) => {
    if (r.url().includes("example.invalid")) requests.push(r.url());
  });
  const click = await library(page, "zh", text);
  const article = page.locator("article.mdPage");
  await expect(article.locator("h1")).toHaveText("试点交付");
  await expect(article.locator("strong")).toHaveText("一期范围");
  await expect(article.locator("td").last()).toHaveText("周五");
  await expect(article.locator("pre code")).toHaveText("const answer = 42;");
  await expect(article.getByRole("checkbox").first()).toBeChecked();
  await expect(article.getByRole("checkbox").last()).toBeDisabled();
  await expect(article.locator("img,a,iframe,script")).toHaveCount(0);
  expect(requests).toEqual([]);
  expect(
    await article.evaluate((el) => el.scrollWidth <= el.clientWidth + 1),
  ).toBe(true);
  if (process.env.ME_QA)
    await page.screenshot({
      path: process.env.ME_QA + "/md-" + test.info().project.name + ".png",
    });
  await click("原文");
  expect(await page.locator("p.readerText").textContent()).toBe(text);
  await click("阅读");
  await expect(article).toBeVisible();
  await click("返回");
  await page.getByLabel("搜索原文").fill("周五");
  await page.locator(".hitItem .docTitle").click();
  await expect(page.locator("p.readerText mark")).toHaveText("周五");
  await expect(
    page.getByRole("button", { name: "原文", exact: true }),
  ).toHaveAttribute("aria-pressed", "true");
});
test("large Markdown keeps the complete source accessible", async ({
  page,
}) => {
  const text = "# Report\n" + "hello ".repeat(17000) + "End.";
  await library(page, "en", text);
  await expect(page.locator(".mdFallback")).toContainText("full source");
  expect(await page.locator("p.readerText").textContent()).toBe(text);
});
