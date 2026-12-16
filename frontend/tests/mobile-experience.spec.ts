import { test, expect } from "@playwright/test";

for (const zh of [true, false])
  test(
    "Review delivery evidence " + (zh ? "zh" : "en"),
    async ({ page }, testInfo) => {
      await page.setViewportSize(
        testInfo.project.name === "desktop"
          ? { width: 1024, height: 800 }
          : zh
            ? { width: 360, height: 800 }
            : { width: 393, height: 852 },
      );
      await page.addInitScript(
        (ui) => {
          const kind = "meeting";
          const docs = ["m1", "m2"].map((id, i) => ({
            id,
            kind,
            title: "Review " + id,
            enabled: true,
            updated: 123,
            excerpt: "QA",
            text: "QA",
            speakers: [
              {
                n: 1,
                revision: 2,
                identity: "OTHER",
                origin: "manual",
                text: "We ship Friday.",
              },
              {
                n: 2,
                revision: 2,
                identity: "SELF",
                origin: "manual",
                text: i ? "Who owns rollback?" : "Who will verify rollback?",
              },
            ],
          }));
          const card = {
            id: "x",
            revision: 1,
            project: "QA",
            scene: "discussion",
            lang: "en",
            status: "pending",
            judgment: "Check rollback",
            method: "Who owns rollback?",
            reasoning: "Two reviews",
            boundary: "Skip if resolved",
            expires: 0,
            history: [],
            events: [] as { revision: number; kind: string; round: number }[],
            sources: docs.map((d) => ({
              doc: d.id,
              version: 123,
              title: d.title,
              n: 2,
              revision: 2,
              signal: d.speakers[0].text,
              response: d.speakers[1].text,
              role: "support",
              started: 123,
            })),
          };
          const board = { cards: [card], jobs: [] };
          window.TingCueNative = {
            call(id, method, payload) {
              const a = JSON.parse(payload);
              let value: unknown = [];
              if (method === "state")
                value = {
                  ui,
                  deliveryLab: true,
                  styleOptIn: true,
                  phase: "idle",
                  lang: "en",
                  scene: "discussion",
                  key: true,
                  topic: "",
                  pinned: "",
                  lines: [],
                  refs: [],
                  cue: "",
                  notice: "",
                  working: 0,
                  revision: 1,
                  recording: "off",
                  recordingSamples: 0,
                };
              if (method === "list") value = docs;
              if (method === "read") value = docs.find((d) => d.id === a.id);
              if (method === "experience.list") value = board;
              if (
                method === "experience.trail" &&
                a.project === "QA" &&
                a.query === "date"
              )
                value = [
                  {
                    doc: "m1",
                    title: "Review m1",
                    quote: "New date is Friday.",
                    offset: 0,
                    version: 123,
                    changes: 1,
                  },
                ];
              if (method === "experience.feedback") {
                card.events = a.undo
                  ? []
                  : [{ kind: a.kind, round: 0, revision: card.revision }];
                value = board;
              }
              if (method === "experience.preview")
                value = {
                  ticket: "preview",
                  consent: 3,
                  project: "QA",
                  S: "We ship Friday.",
                  A: "Who owns rollback?",
                };
              if (method === "experience.queue") {
                if (
                  a.ticket !== "preview" ||
                  !a.confirmed ||
                  a.consent !== 3 ||
                  a.n !== 2 ||
                  a.revision !== 2 ||
                  a.meeting !== "m2"
                )
                  throw Error("incorrect authorization");
                document.body.dataset.sent = "yes";
                value = true;
              }
              if (method === "experience.review") {
                if (
                  a.id !== "x" ||
                  a.expectedRevision !== card.revision ||
                  !a.opId
                )
                  throw Error("stale");
                card.revision++;
                card.method = a.method;
                card.status = a.action === "pause" ? "paused" : "active";
                if (a.action === "forget" && a.confirmed) board.cards = [];
                value = board;
              }
              window.tingcueReply!({
                id,
                value: JSON.parse(JSON.stringify(value)),
              });
            },
          };
        },
        zh ? "zh" : "en",
      );
      await page.goto("/");
      await page.addStyleTag({ content: "html{font-size:130% !important}" });
      const button = (name: string | RegExp) =>
        page.getByRole("button", { name, exact: typeof name === "string" });
      await button(zh ? "知识库" : "Library").click();
      await button(/我的经验|My methods/).click();
      const pane = page.locator("dialog.methods");
      await pane
        .locator("summary")
        .filter({ hasText: /经验图谱|Method history/ })
        .click();
      await expect(pane.getByText("We ship Friday.")).toHaveCount(2);
      await expect
        .poll(() => pane.evaluate((p) => p.scrollWidth <= p.clientWidth + 1))
        .toBe(true);
      await button(zh ? "修改" : "Edit").click();
      await pane
        .getByRole("textbox", { name: zh ? "动作" : "Action", exact: true })
        .fill("Who checks rollback?");
      await button(zh ? "保存并确认" : "Save and confirm").click();
      await expect(pane.getByText("Who checks rollback?")).toBeVisible();
      await pane.getByRole("button", { name: zh ? "暂停" : "Pause" }).click();
      await button(zh ? "恢复" : "Resume").click();
      await pane
        .locator("summary")
        .filter({ hasText: /个人复盘|Personal review/ })
        .click();
      await button(zh ? "采用过" : "Adopted").click();
      await expect(
        pane.getByText(zh ? "结果未知" : "Outcome unknown"),
      ).toBeVisible();
      await button(zh ? "撤销" : "Undo").click();
      await pane
        .locator("summary")
        .filter({ hasText: /查找项目决定|Find decisions/ })
        .click();
      await pane
        .getByRole("textbox", {
          name: zh ? "完整项目名" : "Exact project name",
        })
        .fill("QA");
      await pane
        .getByRole("textbox", { name: zh ? "决定关键词" : "Decision keyword" })
        .fill("date");
      await button(zh ? "查找来源" : "Find sources").click();
      await expect(pane.getByText("New date is Friday.")).toBeVisible();
      if (!zh) {
        await button("Forget").click();
        await button("Forget method").click();
        await expect(pane.getByText(/No cards yet/)).toBeVisible();
        return;
      }
      await pane
        .locator("summary")
        .filter({ hasText: /经验图谱|Method history/ })
        .click();
      await pane.getByRole("button", { name: /Review m2/ }).click();
      await expect(page.locator(".turnReview mark")).toHaveText(
        "Who owns rollback?",
      );
      await page.locator(".turnReview mark").click();
      await button("预览交付评审片段").click();
      await expect(page.locator("section.deliveryPair")).toContainText(
        "We ship Friday.",
      );
      await expect(page.locator("body")).not.toHaveAttribute(
        "data-sent",
        "yes",
      );
      await button("确认并授权分析这两句").click();
      await expect(page.locator("body")).toHaveAttribute("data-sent", "yes");
    },
  );
