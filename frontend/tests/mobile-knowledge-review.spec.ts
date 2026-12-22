// SPDX-License-Identifier: AGPL-3.0-only
import { expect, test, type Page } from "@playwright/test";
import { readFileSync } from "node:fs";
import { build } from "vite";

const data = JSON.parse(
  readFileSync("../android/qa/memory-contract.json", "utf8"),
);
const enabled = { schemaVersion: 1, operations: ["memory.review"] };
let script = "",
  style = "";
test.beforeAll(async () => {
  const result = await build({
    configFile: false,
    logLevel: "error",
    esbuild: { jsx: "automatic" },
    build: {
      write: false,
      lib: {
        entry: "tests/knowledge-review.fixture.tsx",
        formats: ["iife"],
        name: "TestReview",
      },
    },
    define: { "process.env.NODE_ENV": JSON.stringify("production") },
  });
  if ("close" in result) throw new Error("unexpected watcher");
  for (const item of [result].flat().flatMap((out) => out.output)) {
    if (item.type === "chunk") script = item.code;
    else if (item.fileName.endsWith(".css")) style = String(item.source);
  }
});
test.beforeEach(async ({ page }) => {
  await page.setContent(
    '<meta name="viewport" content="width=device-width"><main id="fixture"></main>',
  );
  await page.addStyleTag({ content: style });
  await page.addScriptTag({ content: script });
});
const events = (page: Page) =>
  page.evaluate(() => Reflect.get(window, "events"));
for (const en of [false, true]) {
  const l = (zh: string, english: string) => (en ? english : zh);
  async function mount(
    page: Page,
    patch = {},
    replies: unknown[] = [],
    cap: unknown = enabled,
  ) {
    await page.evaluate(
      (args) => Reflect.get(window, "render")(...args),
      [{ ...data.card, ...patch }, cap, en, replies],
    );
  }
  test(
    l("依据、冲突、过期后重新判断", "Evidence, conflict and stale revision"),
    async ({ page }) => {
      await mount(
        page,
        {
          status: "conflict",
          evidenceCount: 2,
          negated: true,
          subject: "Pilot".repeat(40),
        },
        [data.stale],
      );
      await expect(page.getByText(l("有冲突", "Conflict"))).toBeVisible();
      await expect(page.getByText(l("暂定", "Tentative"))).toBeVisible();
      await expect(page.getByText(l("否定", "Negated"))).toBeVisible();
      await expect(page.getByText("120.50 CNY")).toBeVisible();
      expect(
        await page.evaluate(
          () => document.documentElement.scrollWidth <= innerWidth,
        ),
      ).toBe(true);
      await page.getByText(l("下一条", "Next")).click();
      await page.getByText(l("查看依据", "View evidence")).click();
      await page.getByText(l("否决", "Reject")).click();
      await expect(page.getByRole("status")).toContainText(
        l("已过期", "out of date"),
      );
      await page.getByText(l("刷新", "Refresh"), { exact: true }).click();
      const first = [
        ["project-a", "fact-a", 7, 1],
        { ...data.review, action: "reject", requestId: "id-1" },
        "refresh",
      ];
      expect(await events(page)).toEqual(first);
      await mount(page, { revision: 8, tentative: false }, [
        { schemaVersion: 1, status: "active", revision: 9 },
      ]);
      const confirm = page.getByText(l("确认", "Confirm"), { exact: true });
      await expect(confirm).toBeVisible();
      expect(await events(page)).toEqual(first);
      await confirm.click();
      await expect(page.getByRole("status")).toContainText(
        l("已生效", "Active"),
      );
      expect(await events(page)).toEqual([
        ...first,
        { ...data.review, expectedRevision: 8, requestId: "id-2" },
      ]);
    },
  );
  test(l("撤销和重试", "Revoke and retry"), async ({ page }) => {
    await mount(page, { status: "active", tentative: false }, [
      { ...data.applied, error: "STALE" },
      { ...data.applied, status: "revoked" },
    ]);
    await page.getByText(l("撤销", "Revoke"), { exact: true }).click();
    await page.getByText(l("重试", "Retry"), { exact: true }).click();
    await expect(page.getByRole("status")).toContainText(
      l("已撤销", "Revoked"),
    );
    const request = { ...data.review, requestId: "id-1", action: "revoke" };
    expect(await events(page)).toEqual([request, request]);
  });
  test(
    l("无能力和非法卡片", "Unavailable capability and invalid cards"),
    async ({ page }) => {
      for (const [i, cap] of [
        null,
        data.capabilities,
        { ...enabled, schemaVersion: 2 },
      ].entries()) {
        await mount(page, { subject: "Hidden-" + i }, [], cap);
        await expect(
          page.getByText("Hidden-" + i, { exact: false }),
        ).toBeVisible();
        await expect(page.locator("button:enabled")).toHaveCount(0);
      }
      await mount(page, { raw: "private" });
      await expect(page.locator("article")).toHaveCount(0);
      expect(await events(page)).toEqual([]);
    },
  );
}
