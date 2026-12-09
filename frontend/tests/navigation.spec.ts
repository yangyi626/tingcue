import { silentWav } from "./audio-fixture";
import { expect, test } from "@playwright/test";
const seed = {
  id: "00000000-0000-4000-8000-000000000001",
  topic: "支付复盘",
  started: 10,
  scene: "briefing",
  note: "保留原笔记",
  lines: [{ role: "room", text: "原始转写" }],
};
test("legacy records merge with archived notes, remain searchable and reusable", async ({
  page,
  isMobile,
}) => {
  await page.route("**/api/knowledge/notes?*", (route) =>
    route.fulfill({
      json: {
        notes: [
          {
            session_id: seed.id,
            knowledge_id: "archive",
            scene: "briefing",
            topic: seed.topic,
            day: "2026-01-01",
            note: "归档正文",
          },
        ],
        next_page: null,
      },
    }),
  );
  await page.goto("/#session");
  await expect(page.locator("#start")).toBeVisible();
  await page.evaluate(async (row) => {
    const db = await new Promise<IDBDatabase>((resolve, reject) => {
      const req = indexedDB.open("tingcue", 1);
      req.onupgradeneeded = () =>
        req.result.createObjectStore("sessions", { keyPath: "id" });
      req.onsuccess = () => resolve(req.result);
      req.onerror = () => reject(req.error);
    });
    await new Promise<void>((resolve, reject) => {
      const tx = db.transaction("sessions", "readwrite");
      tx.objectStore("sessions").put(row);
      tx.oncomplete = () => resolve();
      tx.onerror = () => reject(tx.error);
    });
    db.close();
  }, seed);
  await page.reload();
  await page.locator("#libTab").click();
  await expect(page.locator(".noteCard")).toHaveCount(1);
  await page.locator("#search").fill("原始转写");
  await page.locator("#mapMode").click();
  await page.locator(".branch summary").click();
  await page.locator(".leaf").click();
  await expect(page.getByRole("dialog")).toContainText("保留原笔记");
  await page.locator(".sourceLines summary").click();
  await expect(page.locator(".sourceLines")).toContainText("原始转写");
  await page.locator(".readerActions button").click();
  await expect(page.locator("#reference")).toHaveValue(seed.id);
  await expect(page.locator("#topic")).toHaveValue(seed.topic);
  const consoleBox = await page.locator(".console").boundingBox();
  const settings = await page.locator(".settings").boundingBox();
  expect(
    isMobile ? settings!.y > consoleBox!.y : settings!.x > consoleBox!.x,
  ).toBe(true);
  expect(
    await page.evaluate(
      () => document.documentElement.scrollWidth <= innerWidth,
    ),
  ).toBe(true);
  await page.locator("#ui").selectOption("en");
  await page.locator("#libTab").click();
  await page.locator("#add").click();
  await page.locator("#noteTopic").fill("My note");
  await page.locator("#noteText").fill("A local decision");
  await page.locator("#noteForm button").click();
  await expect(page.getByRole("dialog")).toContainText("My note");
  await page.keyboard.press("Escape");
  await page.reload();
  await expect(
    page.locator(".noteCard").filter({ hasText: "My note" }),
  ).toBeVisible();
  await expect(page.locator("#ui")).toHaveValue("en");
  await page.locator("#liveTab").click();
  await expect(page.locator("#output")).toHaveValue("zh");
});
test("capture survives navigation and extracts room speech after ending", async ({
  page,
}) => {
  let extracted = "";
  let archived = "";
  await page.route("**/api/**", async (route) => {
    const path = new URL(route.request().url()).pathname;
    if (path.endsWith("/speak")) {
      await route.fulfill({ contentType: "audio/wav", body: silentWav() });
      return;
    }
    const bodies: Record<string, unknown> = {
      "/api/status": { ready: true, provider: "deepseek" },
      "/api/knowledge/recall": { notes: [] },
      "/api/knowledge/notes": { notes: [], next_page: null },
      "/api/transcribe": { text: "先做哪一步？" },
      "/api/cue": { cue: "先验证需求。" },
      "/api/extract": { note: "会议笔记" },
      "/api/knowledge/save": { id: "archived" },
    };
    if (path === "/api/extract")
      extracted = route.request().postDataJSON().transcript;
    if (path === "/api/knowledge/save")
      archived = route.request().postDataJSON().note;
    await route.fulfill({ json: bodies[path] });
  });
  await page.addInitScript(() => {
    navigator.mediaDevices.getUserMedia = async () => {
      const ctx = new AudioContext();
      await ctx.resume();
      const mic = ctx.createMediaStreamDestination();
      window.addEventListener(
        "test-speech",
        () => {
          const osc = ctx.createOscillator();
          osc.connect(mic);
          osc.start();
          osc.stop(ctx.currentTime + 0.35);
        },
        { once: true },
      );
      return mic.stream;
    };
  });
  await page.goto("/#session");
  await page.locator("#start").click();
  await expect(page.locator("#state")).toHaveText("聆听中");
  await page.locator("#libTab").click();
  await page.evaluate(() => window.dispatchEvent(new Event("test-speech")));
  await page.waitForResponse((r) => r.url().endsWith("/api/speak"));
  await page.locator("#liveTab").click();
  await expect(page.locator("#state")).toHaveText("聆听中");
  await expect(page.locator("#cue")).toHaveText("先验证需求。");
  await expect(page.locator("#playbackDelay")).toBeVisible();
  await page.locator("#start").click();
  await expect.poll(() => archived).toBe("会议笔记");
  expect(extracted).toBe("先做哪一步？");
});

test("WebRTC mode keeps recording across routes and applies late knowledge", async ({
  page,
}) => {
  let release!: () => void;
  const waitForRecall = new Promise<void>((resolve) => {
    release = resolve;
  });
  await page.route("**/api/**", async (route) => {
    const path = new URL(route.request().url()).pathname;
    if (path === "/api/status")
      return route.fulfill({ json: { ready: true, provider: "openai" } });
    if (path === "/api/session")
      return route.fulfill({
        contentType: "application/sdp",
        body: "v=0 answer",
      });
    if (path === "/api/knowledge/recall") {
      await waitForRecall;
      return route.fulfill({
        json: {
          notes: [{ id: "old", title: "上次决定", text: "先做用户访谈" }],
        },
      });
    }
    if (path === "/api/knowledge/notes")
      return route.fulfill({ json: { notes: [], next_page: null } });
    return route.fulfill({
      json:
        path === "/api/extract" ? { note: "先做用户访谈" } : { id: "archived" },
    });
  });
  await page.addInitScript(() => {
    navigator.mediaDevices.getUserMedia = async () =>
      new AudioContext().createMediaStreamDestination().stream;
    class FakePeer {
      channel = {
        readyState: "open",
        onopen: () => {},
        onmessage: (_event: { data: string }) => {},
        send: (data: string) => {
          document.documentElement.dataset.sentReference = data;
        },
      };
      addTrack() {}
      createDataChannel() {
        return this.channel;
      }
      async createOffer() {
        return { sdp: "v=0 offer" };
      }
      async setLocalDescription() {}
      async setRemoteDescription() {
        this.channel.onopen();
        this.channel.onmessage({
          data: JSON.stringify({
            type: "conversation.item.input_audio_transcription.completed",
            item_id: "q",
            transcript: "我们上次决定了什么？",
          }),
        });
        this.channel.onmessage({
          data: JSON.stringify({
            type: "response.output_audio_transcript.done",
            item_id: "a",
            transcript: "先做用户访谈。",
          }),
        });
      }
      close() {}
    }
    Object.defineProperty(window, "RTCPeerConnection", { value: FakePeer });
  });
  await page.goto("/#session");
  await page.locator("#start").click();
  await expect(page.locator("#state")).toHaveText("聆听中");
  release();
  await expect(page.locator("#recallStatus")).toContainText("上次决定");
  await expect(page.locator("html")).toHaveAttribute(
    "data-sent-reference",
    /先做用户访谈/,
  );
  await page.locator("#libTab").click();
  await page.locator("#liveTab").click();
  await expect(page.locator("#cue")).toHaveText("先做用户访谈。");
  await page.locator("#start").click();
  await expect(page.locator("#state")).toHaveText("待机");
});

test("Hermes preparation shows cited notes and lets the user start listening immediately", async ({
  page,
}) => {
  let release!: () => void;
  const gate = new Promise<void>((resolve) => {
    release = resolve;
  });
  await page.route("**/api/preparation", async (route) => {
    expect(route.request().postDataJSON()).toMatchObject({
      lang: "en",
      topic: "试点",
    });
    await gate;
    const item = {
      text: "Start with three stores.",
      source: 1,
      quote: "三个门店",
    };
    await route.fulfill({
      json: {
        opening: item,
        questions: [
          { ...item, text: "Which stores?" },
          { ...item, text: "Why three?" },
        ],
        sources: [
          { id: "test", title: "试点笔记", text: "试点覆盖三个门店。" },
        ],
      },
    });
  });
  await page.goto("/#session");
  await page.locator("#topic").fill("试点");
  await page.locator("#output").selectOption("en");
  await page.getByRole("button", { name: "准备发言 · Hermes" }).click();
  await expect(page.locator("#start")).toBeEnabled();
  await expect(
    page.getByText("正在根据笔记准备发言", { exact: false }),
  ).toBeVisible();
  release();
  await expect(page.getByText("Start with three stores.")).toBeVisible();
  await page.getByText("查看笔记原文 · 试点笔记").first().click();
  await expect(
    page.getByText("三个门店", { exact: true }).first(),
  ).toBeVisible();
  await page.locator("#topic").fill("新议题");
  await expect(page.getByText("Start with three stores.")).toHaveCount(0);
});
