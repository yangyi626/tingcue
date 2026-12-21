// SPDX-License-Identifier: AGPL-3.0-only
import { expect, test, type Page } from "@playwright/test";

import { groupsFor, timeline } from "../src/features/mobile/KnowledgeTimeline";

async function setup(page: Page, en: boolean, retry = false, mode = "full") {
  await page.addInitScript(
    ({ en, retry, mode }) => {
      const labels = [
        "plan.md",
        "minutes",
        "sync",
        "report.pdf",
        "scan.pdf",
        "photo",
        "memo.txt",
        "cost.csv",
        "cost.tsv",
        "cost.json",
        "news",
        "audio",
        "video",
        "notes",
      ];
      const docs = Array.from({ length: 24 }, (_, i) => {
        const title =
          i === 2 ? "release".repeat(23) : labels[i % labels.length] + i;
        const project = i === 3 ? "atlas" : "Atlas";
        const statement =
          [
            "Release on 2026-03-01.",
            "Release moved to 2026-03-08.",
            "Release moved to 2026-03-08.",
            "Release on 2099-01-01.",
            "Disabled",
            "Stale",
            "Recording",
            "Draft",
            "验收定于周五。",
            "验收定于周六。",
            "验收不在周六。",
          ][i] ?? "Reference " + i;
        return {
          title,
          project,
          text: "🔎\n" + statement,
          excerpt: statement,
          id: (i === 10 ? "web-" : i === 11 || i === 12 ? "media-" : "id") + i,
          kind:
            i === 6
              ? "recording"
              : i === 5 || i === 19
                ? "image"
                : i === 1 || i === 2 || i === 10
                  ? "meeting"
                  : i === 0
                    ? "markdown"
                    : "file",
          enabled: i !== 4,
          updated: 1700000000000 + i,
        };
      });
      const facts = docs
        .map((d, i) => ({
          id: d.id,
          updated: d.updated - (i === 5 ? 1 : 0),
          statement: d.excerpt,
          concept: i < 8 ? "Release" : i < 11 ? "验收" : "Cost",
          offset: 3,
          length: d.excerpt.length,
          quote: d.excerpt,
          page: i === 0 ? 2 : 1,
          stamp: i === 12 ? "00:20" : undefined,
        }))
        .filter((_, i) => i !== 7);
      facts.push({ ...facts[0], id: "deleted", statement: "Missing" });
      if (mode === "empty") docs.length = 0;
      let fail = retry;
      window.TingCueNative = {
        call(id, method, payload) {
          let value: unknown = [];
          if (method === "state")
            value = {
              phase: "idle",
              ui: en ? "en" : "zh",
              lang: "zh",
              scene: "discussion",
              topic: "",
              pinned: "",
              lines: [],
              refs: [],
              cue: "",
              key: false,
              notice: "",
              revision: 1,
              working: 0,
              recording: "off",
              recordingSamples: 0,
              knowledgeHub: true,
              fileInsights: true,
              sourceDeletion: true,
            };
          if (method === "list") value = docs;
          if (method === "pending") value = 0;
          if (method === "knowledge.graph") {
            if (fail) {
              fail = false;
              window.tingcueReply!({ id, error: "BUSY", value: null });
              return;
            }
            value = facts;
          }
          if (method === "delete.preview")
            value = {
              token: "test",
              insights: 2,
              meeting: true,
              title: "Review".repeat(25),
            };
          if (method === "delete") {
            const args = JSON.parse(payload);
            if (!args.confirmed || args.token !== "test")
              throw Error("missing preview");
            docs.splice(
              docs.findIndex((d) => d.id === args.id),
              1,
            );
            value = { audioPending: false };
            document.body.dataset.removed = args.id;
          }
          if (method === "read") {
            const source = docs.find((d) => d.id === JSON.parse(payload).id);
            value =
              mode === "changed"
                ? { ...source, text: "🔎\nChanged passage." }
                : source;
          }
          window.tingcueReply!({ id, value });
        },
      };
    },
    { en, retry, mode },
  );
  await page.goto("/");
  const click = (name: string) =>
    page.getByRole("button", { name, exact: true }).click({ timeout: 3500 });
  await click(en ? "Library" : "知识库");
  await click(en ? "Map" : "知识图谱");
  return click;
}

for (const en of [true, false]) {
  test(
    "scoped map, revisions, conflicts and citation " + (en ? "en" : "zh"),
    async ({ page }) => {
      await setup(page, en);
      await expect(page.locator(".km")).toBeVisible();
      await expect(page.locator(".km")).not.toContainText(
        /2099|Disabled|Stale|Draft|Missing|Recording/,
      );
      const search = page.locator(".km input[type=search]");
      await search.fill("release", { timeout: 2500 });
      const cards = page.locator(".kmFact");
      await expect(cards).toHaveCount(2);
      await expect(cards.first()).toContainText(
        en ? "Latest correction" : "最新更正",
      );
      await expect(cards.first()).toContainText("2026-03-08");
      await expect(cards.first().locator("button")).toHaveCount(2);
      await expect(cards.last()).toContainText(en ? "Earlier" : "早期记录");
      await search.fill("验收");
      await expect(cards).toHaveCount(3);
      await expect(cards.first()).toContainText(
        en ? "Check conflict" : "冲突待核对",
      );
      await search.fill("Reference 12");
      await expect(cards).toHaveCount(1);
      await expect(cards.first()).toContainText("00:20");
      await expect(page.locator(".kmLeaves button")).toHaveCount(1);
      await search.fill("nonexistent");
      await expect(cards).toHaveCount(0);
      await expect(
        page.getByText(en ? "No matching insights" : "没有匹配的要点"),
      ).toBeVisible();
      await search.fill("Release");
      expect(
        await page
          .locator(".km")
          .evaluate((el) => el.scrollWidth - el.clientWidth),
      ).toBeLessThanOrEqual(1);
      if (process.env.ME_QA)
        await page.screenshot({
          path:
            process.env.ME_QA +
            "/timeline-" +
            (en ? "en" : "zh") +
            "-" +
            page.viewportSize()?.width +
            ".png",
          animations: "disabled",
        });
      await cards.first().locator("button").first().click();
      await expect(page.locator("mark")).toHaveText(
        "Release moved to 2026-03-08.",
      );
    },
  );
  test("empty map " + (en ? "en" : "zh"), async ({ page }) => {
    const click = await setup(page, en, false, "empty");
    await expect(page.locator(".mapEmpty")).toContainText(
      en ? "Start with a source" : "从一份资料开始",
    );
    await click(en ? "Browse my files" : "查看我的资料");
    await expect(page.locator(".hubActions")).toBeVisible();
  });
  test("refuse changed citation " + (en ? "en" : "zh"), async ({ page }) => {
    await setup(page, en, false, "changed");
    await page.locator(".kmFact button").first().click();
    await expect(
      page.getByText(en ? "Source changed or removed" : "来源已移除或更改"),
    ).toBeVisible();
    await expect(page.locator("mark")).toHaveCount(0);
  });
  test("review deletion impact " + (en ? "en" : "zh"), async ({ page }) => {
    const click = await setup(page, en);
    await click(en ? "Meetings" : "会议记录");
    await page.locator(".docMore").first().click();
    await click(en ? "Delete" : "删除");
    const dialog = page.locator("dialog.sourceDelete");
    await expect(
      dialog.getByText(en ? "Saved insights" : "已保存的知识要点"),
    ).toBeVisible();
    expect(
      await dialog.evaluate((el) => el.scrollWidth - el.clientWidth),
    ).toBeLessThanOrEqual(1);
    await click(en ? "Cancel" : "取消");
    await expect(page.locator("body")).not.toHaveAttribute(
      "data-removed",
      /.+/,
    );
    await click(en ? "Delete" : "删除");
    await click(en ? "Confirm deletion" : "确认删除");
    await expect(page.locator("body")).toHaveAttribute("data-removed", /.+/);
  });
  test("map retries " + (en ? "en" : "zh"), async ({ page }) => {
    const click = await setup(page, en, true);
    await click(en ? "Retry" : "重试");
    await expect(page.locator(".kmFact").first()).toBeVisible();
  });
}

test("timestamps, uncertain changes, equal revisions and scope stay independent", () => {
  function statuses(
    lines: string[],
    options: { scope?: string; tie?: boolean; unassigned?: boolean } = {},
  ) {
    const docs = lines.map((excerpt, i) => ({
      id: String(i),
      updated: 20 - i,
      started: options.tie ? 1 : i + 1,
      project: options.unassigned ? "" : "P",
      kind: "meeting",
      title: "Sync",
      excerpt,
    }));
    const facts = docs.map((d, i) => ({
      ...d,
      concept: "验收",
      scope: i === 1 ? options.scope : "",
      statement: d.excerpt,
      offset: 0,
      length: d.excerpt.length,
    }));
    return timeline(groupsFor(docs, facts, (zh) => zh)[0]).map((e) => e.status);
  }
  const move = ["验收定于周五。", "验收改到周六。"];
  expect(statuses(move)).toEqual(["correction", "earlier"]);
  for (const options of [{ tie: true }, { unassigned: true }])
    expect(statuses(move, options)).toEqual(["conflict", "conflict"]);
  expect(statuses(move, { scope: "华东" })).toEqual([undefined, undefined]);
  expect(statuses([move[0], "验收可能改到周六。"])).toEqual([
    "conflict",
    "conflict",
  ]);
  expect(statuses([move[0], "验收改到周六，培训定于周日。"])).toEqual([
    "conflict",
    "conflict",
  ]);
  expect(statuses(["验收通过。", "验收未通过。"])).toEqual([
    "conflict",
    "conflict",
  ]);
});
