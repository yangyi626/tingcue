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
    counterpart?: unknown,
    denied?: string,
    standalone = !counterpart,
    verifiedAlias = false,
  ) {
    await page.evaluate(
      (args) => Reflect.get(window, "render")(...args),
      [
        { ...data.card, ...patch },
        cap,
        en,
        replies,
        counterpart,
        denied,
        standalone,
        verifiedAlias,
      ],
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
      await expect(
        page.getByText(l("有冲突", "Conflict"), { exact: true }),
      ).toBeVisible();
      await expect(page.getByText(l("暂定", "Tentative"))).toBeVisible();
      await expect(page.getByText(l("否定", "Negated"))).toBeVisible();
      await expect(page.getByText("120.50 CNY")).toBeVisible();
      expect(
        await page.evaluate(
          () => document.documentElement.scrollWidth <= innerWidth,
        ),
      ).toBe(true);
      const confirm = page.getByText(l("确认", "Confirm"), { exact: true });
      const reject = page.getByText(l("否决", "Reject"), { exact: true });
      expect(await confirm.count()).toBe(0);
      expect(await reject.count()).toBe(0);
      await expect(page.getByRole("button")).toHaveCount(1);
      await page.getByText(l("刷新", "Refresh"), { exact: true }).click();
      await mount(page, { revision: 8 }, [data.stale]);
      await expect(reject).toBeVisible();
      expect(await confirm.count()).toBe(0);
      await reject.click();
      await expect(page.getByRole("status")).toContainText(
        l("已过期", "out of date"),
      );
      await page.getByText(l("刷新", "Refresh"), { exact: true }).click();
      const first = [
        "refresh",
        {
          ...data.review,
          expectedRevision: 8,
          action: "reject",
          requestId: "id-1",
        },
        "refresh",
      ];
      expect(await events(page)).toEqual(first);
      await mount(page, { revision: 9, tentative: false }, [
        { schemaVersion: 1, status: "active", revision: 10 },
      ]);
      await expect(confirm).toBeVisible();
      expect(await events(page)).toEqual(first);
      await confirm.click();
      await expect(page.getByRole("status")).toContainText(
        l("已生效", "Active"),
      );
      expect(await events(page)).toEqual([
        ...first,
        { ...data.review, expectedRevision: 9, requestId: "id-2" },
      ]);
    },
  );
  test(
    l("取代须同时核对新旧排期", "Review both dates before replacement"),
    async ({ page }) => {
      const next = {
        status: "draft",
        subject: "星河",
        kind: "date",
        predicate: "上线日期",
        value: "下周一",
        unit: null,
        tentative: false,
      };
      const previous = {
        ...data.card,
        ...next,
        factId: "monday",
        status: "active",
        value: "周五",
        revision: 3,
      };
      await mount(page, next, [data.applied], enabled, previous);
      await expect(page.getByText("周五", { exact: true })).toBeVisible();
      await expect(page.getByText("下周一", { exact: true })).toBeVisible();
      const confirm = page.getByRole("button", {
        name: l("确认此候选", "Confirm this candidate"),
      });
      await expect(confirm).toHaveCount(0);
      await page.getByText(view).first().click();
      await expect(page.getByRole("checkbox")).toBeDisabled();
      await page.getByText(view).last().click();
      await page.getByRole("checkbox").check();
      await confirm.click();
      expect(await events(page)).toEqual([
        ["project-a", "fact-a", 7, 0],
        ["project-a", "monday", 3, 0],
        { ...data.review, requestId: "id-1" },
      ]);
    },
  );
  test(
    l(
      "缺前次记录、可信改名与同名隔离",
      "Missing predecessor, verified rename and scope isolation",
    ),
    async ({ page }) => {
      const draft = { tentative: false };
      const renamed = { ...other, subject: "Original" };
      for (const [prior, alias] of [
        [undefined, false],
        [renamed, false],
        [{ ...renamed, projectId: "foreign" }, true],
        [{ ...renamed, predicate: "limit" }, true],
      ] as const) {
        await mount(page, draft, [], enabled, prior, undefined, false, alias);
        await expect(
          page.getByRole("button", { name: l("刷新", "Refresh") }),
        ).toBeVisible();
        await expect(page.getByRole("button")).toHaveCount(1);
        await expect(page.getByText("102.00 CNY")).toHaveCount(0);
      }
      await mount(page, draft, [], enabled, renamed, undefined, false, true);
      await expect(page.getByText("Original", { exact: true })).toBeVisible();
      await expect(page.getByText("102.00 CNY")).toBeVisible();
      await expect(page.getByRole("checkbox")).toBeDisabled();
      expect(await events(page)).toEqual([]);
    },
  );
  const other = {
    ...data.card,
    status: "active",
    factId: "other",
    value: "102.00",
    tentative: false,
  };
  const conflict = { status: "conflict", tentative: false };
  const view = l("查看依据", "View evidence");
  test(
    l(
      "首次确认只登记争议，逐条核对",
      "Register conflict then check every source",
    ),
    async ({ page }) => {
      await mount(page, { tentative: false }, [
        { ...data.applied, status: "conflict" },
      ]);
      await page
        .getByRole("button", { name: l("确认", "Confirm"), exact: true })
        .click();
      await expect(page.getByRole("status")).toContainText(
        l("争议已登记", "Conflict recorded"),
      );
      await page.getByRole("button", { name: l("刷新", "Refresh") }).click();
      await mount(
        page,
        { ...conflict, revision: 8, evidenceCount: 2 },
        [],
        enabled,
        other,
      );
      const check = page.getByRole("checkbox");
      await page.getByText(view).first().click();
      await page.getByText(view).first().click();
      await page.getByText(view).last().click();
      await expect(check).toBeDisabled();
      await page.getByText(l("下一条", "Next")).click();
      await page.getByText(view).first().click();
      await check.check();
      await check.uncheck();
      await expect(
        page.getByRole("button", {
          name: l("确认此候选", "Confirm this candidate"),
        }),
      ).toHaveCount(0);
      expect(await events(page)).toEqual([
        { ...data.review, requestId: "id-1" },
        "refresh",
        ["project-a", "fact-a", 8, 0],
        ["project-a", "fact-a", 8, 0],
        ["project-a", "other", 7, 0],
        ["project-a", "fact-a", 8, 1],
      ]);
    },
  );
  for (const action of ["confirm", "reject"]) {
    test(
      l("双方核对后才可操作", "Compare both sources first") + " " + action,
      async ({ page }) => {
        await mount(
          page,
          conflict,
          [
            {
              ...data.applied,
              status: action === "confirm" ? "active" : "rejected",
            },
          ],
          enabled,
          other,
        );
        const choose = page.getByRole("button", {
          exact: true,
          name:
            action === "confirm"
              ? l("确认此候选", "Confirm this candidate")
              : l("否决此候选", "Reject this candidate"),
        });
        await expect(page.getByText("102.00 CNY")).toBeVisible();
        await expect(choose).toHaveCount(0);
        const check = page.getByRole("checkbox");
        await expect(check).toBeDisabled();
        await page.getByText(view).first().click();
        await expect(check).toBeDisabled();
        await page.getByText(view).last().click();
        await expect(choose).toHaveCount(0);
        await check.check();
        await choose.click();
        await expect(page.getByRole("status")).toContainText(
          action === "confirm"
            ? l("已生效", "Active")
            : l("已否决", "Rejected"),
        );
        expect(await events(page)).toEqual([
          ["project-a", "fact-a", 7, 0],
          ["project-a", "other", 7, 0],
          { ...data.review, action, requestId: "id-1" },
        ]);
      },
    );
  }
  test(
    l("跨项目、对方改版和撤权", "Scope, counterpart version and denial"),
    async ({ page }) => {
      await mount(page, conflict, [], enabled, {
        ...other,
        projectId: "other-project",
      });
      await expect(page.getByRole("button")).toHaveCount(1);
      await expect(page.getByText("102.00 CNY")).toHaveCount(0);
      await mount(page, conflict, [], enabled, other);
      await page.getByText(view).first().click();
      await page.getByText(view).last().click();
      await page.getByRole("checkbox").check();
      await mount(
        page,
        conflict,
        [],
        enabled,
        { ...other, revision: 8, value: "50.00" },
        "other",
      );
      await expect(page.getByText("50.00 CNY")).toBeVisible();
      await expect(page.getByRole("checkbox")).toBeDisabled();
      await page.getByText(view).last().click();
      await expect(page.getByRole("button")).toHaveCount(1);
      await page.getByText(l("刷新", "Refresh"), { exact: true }).click();
      expect(await events(page)).toEqual([
        ["project-a", "fact-a", 7, 0],
        ["project-a", "other", 7, 0],
        ["project-a", "other", 8, 0],
        "refresh",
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
