import { test, expect } from "@playwright/test";

test("preparing notes never sends audio until confirmed and can be cleared", async ({
  page,
}) => {
  await page.addInitScript(() => {
    const draftId = "native-ticket";
    let draft: string | null = null;
    let armed: string | null = null;
    const item = {
      text: "保留什么？",
      answer: "先保留离线验票。",
      source: 1,
      quote: "保留离线验票",
    };
    window.TingCueNative = {
      call(id, method, payload) {
        let value: unknown = null;
        if (method === "state")
          value = {
            phase: "idle",
            voiceDraftId: armed,
            prepId: draft,
            ui: "zh",
            lang: "zh",
            topic: "",
            scene: "discussion",
            pinned: "",
            lines: [],
            refs: [],
            revision: 1,
            working: 0,
            notice: "",
            key: true,
            recording: "off",
            recordingSamples: 0,
            cue: "",
            delay: null,
          };
        if (method === "list") value = [];
        if (method === "prepare") draft = draftId;
        if (method === "prepare")
          value = {
            draftId,
            opening: { ...item, text: "先谈取舍。" },
            questions: [
              item,
              {
                ...item,
                text: "何时提交？",
                answer: "周五提交初稿。",
                quote: "周五提交初稿",
              },
            ],
            sources: [{ title: "试点决定" }],
          };
        if (method === "confirmVoice") {
          const fields = JSON.parse(payload);
          if (Object.keys(fields).length !== 1 || fields.draftId !== draftId)
            throw Error("Unexpected voice request");
          document.body.dataset.confirmed = "yes";
          armed = draftId;
        }
        if (method === "clearVoice") {
          armed = null;
          draft = null;
        }
        window.tingcueReply!({ id, value });
      },
    };
  });
  await page.goto("/");
  await page.getByRole("button", { name: /会前准备/ }).click();
  await page.getByText("根据笔记准备发言").click();
  await expect(page.getByText(/先保留离线验票。/)).toBeVisible();
  await expect(page.getByText(/可能产生费用/)).toBeVisible();
  await expect(page.locator("body")).not.toHaveAttribute(
    "data-confirmed",
    "yes",
  );
  await page.getByText("确认并预合成两条回答").click();
  await expect(page.getByText("两条备稿语音已就绪")).toBeVisible();
  await page.getByText("清除备稿语音").click();
  await expect(page.getByText("两条备稿语音已就绪")).toHaveCount(0);
  await expect(page.getByText("确认并预合成两条回答")).toHaveCount(0);
});

test("a pinned quote needs fresh opt-in every meeting and passes only a ticket", async ({
  page,
}) => {
  await page.addInitScript(() => {
    let phase = "idle";
    window.TingCueNative = {
      call(id, method, payload) {
        let value: unknown = null;
        if (method === "state")
          value = {
            phase,
            quoteRequested:
              JSON.parse(document.body.dataset.sent ?? "{}").quoteTickets
                ?.length ?? 0,
            quoteReady: 1,
            quoteStatus: "IDLE",
            ui: "zh",
            lang: "zh",
            topic: "试点",
            scene: "discussion",
            pinned: "a",
            lines: [],
            refs: [],
            revision: 1,
            working: 0,
            notice: "",
            key: true,
            recording: "off",
            recordingSamples: 0,
            cue: "",
            delay: null,
          };
        if (method === "list")
          value = [
            {
              id: "a",
              title: "试点记录",
              enabled: true,
              kind: "meeting",
              excerpt: "预算减半时只保留验票。",
              voiceQuotes: [
                {
                  ticket: "verified",
                  text: "预算减半时只保留验票。",
                  lang: "zh",
                },
                { ticket: "deadline", text: "周四交付样机。", lang: "zh" },
              ],
            },
          ];
        if (method === "start") {
          document.body.dataset.sent = payload;
          phase = "active";
        }
        if (method === "stop") phase = "idle";
        if (method === "start" || method === "stop")
          window.dispatchEvent(new Event("tingcue-update"));
        window.tingcueReply!({ id, value });
      },
    };
  });
  await page.goto("/");
  const opt = page.getByRole("checkbox", { name: "预算减半时只保留验票。" });
  const date = page.getByRole("checkbox", { name: "周四交付样机。" });
  await expect(opt).toBeVisible();
  await expect(page.locator(".pinnedPill")).toBeInViewport();
  const layout = await page.evaluate(() => ({
    width: document.documentElement.scrollWidth,
    viewport: innerWidth,
    pinned: document.querySelector(".pinnedPill")?.clientHeight,
  }));
  expect(layout.width).toBeLessThanOrEqual(layout.viewport);
  expect(layout.pinned).toBeLessThanOrEqual(44);
  await expect(page.locator(".stagePrimary")).toBeInViewport({ ratio: 1 });
  await expect(opt).not.toBeChecked();
  await expect(page.getByText(/即使没用到也可能计费/)).toBeVisible();
  const start = page.getByRole("button", { name: "开始聆听" });
  await start.click();
  await expect(page.locator("body")).toHaveAttribute(
    "data-sent",
    JSON.stringify({ keepAudio: true, denoise: true }),
  );
  const stop = page.locator(".isStop");
  await stop.click();
  await opt.check();
  await start.click();
  await expect(page.locator("body")).toHaveAttribute(
    "data-sent",
    JSON.stringify({
      keepAudio: true,
      denoise: true,
      quoteTickets: ["verified"],
    }),
  );
  await stop.click();
  await expect(opt).not.toBeChecked();
  await date.check();
  await opt.check();
  await start.click();
  await expect(page.locator("body")).toHaveAttribute(
    "data-sent",
    JSON.stringify({
      keepAudio: true,
      denoise: true,
      quoteTickets: ["verified", "deadline"],
    }),
  );
  await expect(page.getByText("置顶语音已就绪 1/2")).toBeVisible();
  await stop.click();
  await expect(date).not.toBeChecked();
  await expect(opt).not.toBeChecked();
  await date.check();
  await start.click();
  await expect(page.locator("body")).toHaveAttribute(
    "data-sent",
    JSON.stringify({
      keepAudio: true,
      denoise: true,
      quoteTickets: ["deadline"],
    }),
  );
});
