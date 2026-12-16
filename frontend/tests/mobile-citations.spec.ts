// SPDX-License-Identifier: AGPL-3.0-only
import { test, expect } from "@playwright/test";

for (const ui of ["zh", "en"])
  test(
    "cited passage, reference inputs, replay and stale protection · " + ui,
    async ({ page }) => {
      await page.addInitScript((ui) => {
        const passage = "先保离线验票";
        const prefix = "资料📘。";
        const source = {
          id: "doc",
          kind: "meeting",
          title: "项目决议",
          text: prefix + passage + "。",
          updated: 12,
          enabled: true,
          speakers: [
            {
              n: 12,
              identity: "OTHER",
              origin: "manual",
              revision: 1,
              text: passage + "。",
            },
          ],
          recording: {
            status: "ready",
            samples: 128000,
            turns: [{ n: 12, text: passage + "。", start: 64000, end: 100000 }],
          },
        };
        const range = { offset: prefix.length, length: passage.length };
        const tip = {
          id: "m",
          title: "阶段复盘",
          kind: "meeting",
          text: "预算讨论",
          updated: 2,
          enabled: true,
        };
        const excerpt = {
          id: "doc",
          turn: 7,
          kind: "doc",
          label: source.title,
          updated: 12,
          cited: true,
          citation: { ...range, passage, answer: "先保离线验票。" },
        };
        let stale = false;
        let duplicate = false;
        window.addEventListener("stale", () => (stale = true));
        window.addEventListener("duplicate", () => (duplicate = true));
        window.TingCueNative = {
          call(id, method, payload) {
            let value: unknown = null;
            if (method === "state")
              value = {
                phase: "idle",
                ui,
                lang: "zh",
                scene: "discussion",
                topic: "",
                pinned: "",
                cue: "先保离线验票。",
                lines: [],
                delay: null,
                refs: [
                  {
                    ...source,
                    text: source.text,
                    offset: 0,
                    page: 1,
                    citation: range,
                  },
                ],
                notice: "",
                revision: 1,
              };
            if (method === "list") value = [{ ...tip, excerpt: tip.text }];
            if (method === "tasks") value = [];
            if (method === "playRecording")
              document.body.dataset.audio = String(JSON.parse(payload).ms);
            if (method === "read") {
              if (JSON.parse(payload).id === "m") {
                value = {
                  ...tip,
                  tipInputs: [
                    stale
                      ? { turn: 7, kind: "doc", label: "", id: "", cited: true }
                      : excerpt,
                    { turn: 7, label: "汇报先讲结论", kind: "style", id: "" },
                    {
                      turn: 7,
                      label: "补充文件",
                      id: "other",
                      kind: "doc",
                      updated: 8,
                    },
                  ],
                };
              } else if (stale)
                value = {
                  ...source,
                  updated: 13,
                  text: "新版不应被标为旧引文",
                };
              else if (duplicate)
                value = {
                  ...source,
                  speakers: [
                    ...source.speakers,
                    { ...source.speakers[0], n: 13 },
                  ],
                };
              else value = source;
            }
            window.tingcueReply!({ id, value });
          },
        };
      }, ui);
      const lang = (zh: string, en: string) => (ui === "zh" ? zh : en);
      const back = page.getByRole("button", {
        name: lang("返回", "Back"),
        exact: true,
      });
      const replay = page.getByRole("button", {
        name: lang("回听这句", "Replay from here"),
        exact: true,
      });
      await page.goto("/");
      await page.locator(".previousReply summary").click();
      await expect(page.locator(".previousReply .refPill")).toContainText(
        lang("引用", "Cited"),
      );
      await page.locator(".previousReply .refPill").click();
      await expect(page.locator(".readerText mark")).toHaveText("先保离线验票");
      await back.click();
      await page.getByRole("navigation").getByRole("button").nth(2).click();
      await page.getByRole("button", { name: "阶段复盘", exact: true }).click();
      await expect(page.locator(".tipCitation")).toContainText(
        lang("提示 7", "Cue 7"),
      );
      await expect(page.locator(".tipCitation")).not.toContainText("补充文件");
      await page.locator(".tipSources summary").last().click();
      await expect(page.locator(".tipInput").first()).toContainText(
        "汇报先讲结论",
      );
      await expect(page.locator(".tipInput").last()).toContainText("补充文件");
      await page.locator(".tipExcerpt").click();
      await expect(page.locator(".readerText mark")).toHaveText("先保离线验票");
      await expect(
        page.locator(".turnReview button[aria-current]"),
      ).toBeInViewport();
      await expect(page.locator("body")).not.toHaveAttribute("data-audio");
      await replay.click();
      await expect(page.locator("body")).toHaveAttribute("data-audio", "3700");
      await back.click();
      await page.evaluate(() => {
        window.dispatchEvent(new Event("duplicate"));
      });
      await page.locator(".tipExcerpt").click();
      await expect(page.locator(".readerText mark")).toHaveText("先保离线验票");
      await expect(replay).toHaveCount(0);
      await back.click();
      await page.evaluate(() => {
        window.dispatchEvent(new Event("stale"));
      });
      await page.locator(".tipExcerpt").click();
      await expect(page.locator(".tipCitation")).toContainText(
        lang("来源已移除或更改", "Source changed or removed"),
      );
      await expect(page.locator(".tipExcerpt")).toHaveCount(0);
      await expect(page.getByText("新版不应被标为旧引文")).toHaveCount(0);
    },
  );
