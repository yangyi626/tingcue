import { expect, test, type Page } from "@playwright/test";

async function fixture(
  page: Page,
  language = "zh",
  key = true,
  cloudOcr = true,
  scan: boolean | "ask" = false,
) {
  await page.addInitScript(
    ({ language, key, cloudOcr, scan }) => {
      const state = {
        imageImport: true,
        imageRefine: true,
        version: "0.2.23",
        phase: "idle",
        notice: "",
        ui: language,
        lang: "zh",
        topic: "",
        scene: "discussion",
        pinned: "",
        revision: 0,
        working: scan ? 1 : 0,
        cloudOcr,
        scan:
          scan === "ask"
            ? { ticket: "pdf", pages: [2, 5], total: 8 }
            : scan
              ? { page: 3, total: 8, stopping: false }
              : null,
        key,
        delay: null,
        recording: "off",
        recordingSamples: 0,
        cue: "",
        lines: [],
        refs: [],
      };
      const source = {
        id: "old",
        kind: "image",
        title: "试点讨论截图",
        text: "这是一张聊天截图，顶部是时间。",
        updated: 500,
        project: "",
        enabled: true,
      };
      const calls: string[] = [];
      Object.assign(window, { calls });
      window.TingCueNative = {
        call(id, method, payload) {
          let value: unknown = 0;
          const a = JSON.parse(payload);
          if (method.startsWith("image.")) calls.push(method);
          switch (method) {
            case "state":
              value = structuredClone(state);
              break;
            case "list":
              value = [source];
              break;
            case "read":
              value = source;
              break;
            case "image.refine":
              if (
                !a.confirmed ||
                a.id !== "old" ||
                a.updated !== 500 ||
                !a.ticket ||
                a.text
              )
                throw Error("unexpected refine");
              value = {
                title: "试点交付优先级",
                text: "优先完成离线验票。",
                evidence: ["核对专用摘录"],
              };
              break;
            case "revise":
              if (
                a.id !== "old" ||
                a.updated !== 500 ||
                a.evidence ||
                a.project !== "" ||
                a.enabled !== true
              )
                throw Error("unexpected revision");
              Object.assign(source, {
                title: a.imageTitle,
                text: a.text,
                updated: 501,
              });
              state.revision++;
              window.dispatchEvent(new Event("tingcue-update"));
              calls.push("revise");
              value = true;
              break;
            case "tasks":
            case "prefs":
            case "search":
              value = [];
              break;
            case "image.pick": {
              const canvas = document.createElement("canvas");
              canvas.width = 880;
              canvas.height = 360;
              const c = canvas.getContext("2d")!;
              c.fillStyle = "#fff";
              c.fillRect(0, 0, 880, 360);
              c.fillStyle = "#2855ef";
              c.fillRect(0, 0, 16, 360);
              c.font = "bold 44px sans-serif";
              c.fillText("蓝鹭项目  /  试点交付", 56, 88);
              c.fillStyle = "#26334b";
              c.font = "34px sans-serif";
              c.fillText("一期范围     离线验票", 56, 175);
              c.fillText("交付时间     周五", 56, 252);
              value = {
                ticket: "transient",
                preview: canvas.toDataURL("image/jpeg"),
              };
              break;
            }
            case "import.confirm":
              if (a.ticket !== "pdf" || !a.confirmed) throw Error("bad ticket");
              calls.push(method);
              state.scan = { page: 2, total: 8, stopping: false };
              window.dispatchEvent(new Event("tingcue-update"));
              break;
            case "import.cancel":
              calls.push(method);
              state.scan!.stopping = true;
              window.dispatchEvent(new Event("tingcue-update"));
              break;
            case "image.ocr":
              if (
                !a.confirmed ||
                Object.keys(a).length !== 2 ||
                a.ticket !== "transient"
              )
                throw Error("unexpected OCR");
              value = { title: "蓝鹭项目", text: "一期范围 离线验票" };
              break;
            case "image.analyze":
              if (
                !a.confirmed ||
                a.ticket !== "transient" ||
                Object.keys(a).length !== 2
              )
                throw Error("unexpected payload");
              value = {
                title: "蓝鹭项目试点交付",
                evidence: ["一期范围 离线验票"],
                text: "一期优先离线验票。\n\n交付时间：周五",
              };
              break;
            case "image.save":
              if (
                a.text !== "核对后改为周一交付" ||
                a.project !== "蓝鹭" ||
                !a.ticket ||
                a.preview ||
                a.evidence
              )
                throw Error("unexpected save");
              value = "doc1";
              break;
          }
          window.tingcueReply!({ id, value });
        },
      };
    },
    { language, key, cloudOcr, scan },
  );
  await page.goto("/");
  if (scan === "ask") return;
  await page
    .getByRole("navigation")
    .getByRole("button", { name: /知识库|Library/ })
    .click();
  await page.getByRole("button", { name: /我的资料|My files/ }).click();
}

const calls = (page: Page) =>
  page.evaluate(() => (window as unknown as { calls: string[] }).calls);
test("image import requires explicit send and separately saves edited text", async ({
  page,
}, info) => {
  await fixture(page);
  const click = (name: string) =>
    page.getByRole("button", { name, exact: true }).click({ timeout: 5000 });
  const shot = async (name: string) => {
    if (process.env.ME_QA && info.project.name === "phone")
      await page.screenshot({
        animations: "disabled",
        path: process.env.ME_QA + "/image-" + name + ".png",
      });
  };
  await shot("library");
  await click("导入图片");
  await expect(page.getByRole("img", { name: "所选图片" })).toBeVisible();
  await shot("preview");
  expect(await calls(page)).toEqual(["image.pick"]);
  await click("放大图片");
  await page.keyboard.press("Escape");
  await click("发送并提炼知识");
  await expect(page.getByLabel("笔记标题")).toHaveValue("蓝鹭项目试点交付");
  const preview = page.locator(".imagePreview img");
  const title = page.getByLabel("笔记标题");
  const bounds = await preview.boundingBox();
  expect(bounds!.y + bounds!.height).toBeLessThan(
    (await title.boundingBox())!.y,
  );
  const save = page.getByRole("button", { name: "保存到知识库" });
  await save.hover();
  await expect(save).toHaveCSS("background-image", /linear-gradient/);
  await shot("review");
  expect(await calls(page)).toEqual(["image.pick", "image.analyze"]);
  await page.getByLabel("知识内容").fill("核对后改为周一交付");
  await page.getByLabel(/所属项目/).fill("蓝鹭");
  await page.keyboard.press("Escape");
  await click("继续");
  await click("保存到知识库");
  await expect(page.getByText(/图片笔记已保存/)).toBeVisible();
  expect(await calls(page)).toEqual([
    "image.pick",
    "image.analyze",
    "image.save",
  ]);
});
test("English preview cancellation never transmits the image", async ({
  page,
}) => {
  await fixture(page, "en");
  await page.getByRole("button", { name: "Image", exact: true }).click();
  await expect(
    page.getByRole("button", { name: "Send for insights" }),
  ).toBeVisible();
  await page.keyboard.press("Escape");
  expect(await calls(page)).toEqual(["image.pick", "image.discard"]);
});
test("legacy bridge without OCR and missing key never opens the picker or starts a request", async ({
  page,
}) => {
  await fixture(page, "zh", false, false);
  await page.getByRole("button", { name: "导入图片" }).click();
  await expect(page.getByText(/请在「我的.*配置 DeepSeek/)).toBeVisible();
  expect(await calls(page)).toEqual([]);
});

test("an existing image note requires consent and an explicit save before its text and title change", async ({
  page,
}, info) => {
  await fixture(page);
  const click = (name: string) =>
    page.getByRole("button", { name, exact: true }).click({ timeout: 4500 });
  await click("试点讨论截图");
  await click("重新提炼");
  expect(await calls(page)).toEqual([]);
  await click("发送并提炼");
  await expect(page.getByLabel("笔记标题")).toHaveValue("试点交付优先级");
  await expect(page.getByText("核对专用摘录")).not.toBeVisible();
  await page.getByText("核对原句（不入库）").click();
  await expect(page.getByText("核对专用摘录")).toBeVisible();
  await page.keyboard.press("Escape");
  await click("放弃并关闭");
  await expect(page.locator("p.readerText")).toHaveText(
    "这是一张聊天截图，顶部是时间。",
  );
  expect(await calls(page)).toEqual(["image.refine"]);
  await click("重新提炼");
  await click("发送并提炼");
  await page.getByLabel("知识内容").fill("优先完成离线验票，周一交付。");
  if (process.env.ME_QA && info.project.name === "phone")
    await page.screenshot({
      animations: "disabled",
      path: process.env.ME_QA + "/refine-review.png",
    });
  await click("保存新版本");
  await expect(page.locator("p.readerText")).toHaveText(
    "优先完成离线验票，周一交付。",
  );
  await expect(page.getByRole("dialog", { name: "重新提炼" })).toHaveCount(0);
  await expect(
    page.getByRole("dialog", { name: "试点交付优先级" }),
  ).toBeVisible();
  await expect(page.getByRole("button", { name: "重新提炼" })).toHaveCount(1);
  await expect(page.getByText("核对专用摘录")).toHaveCount(0);
  expect(await calls(page)).toEqual(["image.refine", "image.refine", "revise"]);
});

test("cloud OCR requires an explicit send and lets the user edit before saving", async ({
  page,
}, info) => {
  await fixture(page, "zh", true);
  const click = (name: string) =>
    page.getByRole("button", { name, exact: true }).click();
  await click("导入图片");
  expect(await calls(page)).toEqual(["image.pick"]);
  await click("发送识别");
  await expect(page.getByLabel("知识内容")).toHaveValue("一期范围 离线验票");
  expect(await calls(page)).toEqual(["image.pick", "image.ocr"]);
  if (process.env.ME_QA && info.project.name === "phone")
    await page.screenshot({
      animations: "disabled",
      path: process.env.ME_QA + "/ocr-review.png",
    });
  await page.getByLabel("知识内容").fill("核对后改为周一交付");
  await page.getByLabel(/所属项目/).fill("蓝鹭");
  await click("保存到知识库");
  await expect(page.getByText(/图片笔记已保存/)).toBeVisible();
  expect(await calls(page)).toEqual(["image.pick", "image.ocr", "image.save"]);
});
test("scanning PDF shows page and lets the user stop before saving", async ({
  page,
}) => {
  await fixture(page, "zh", false, true, true);
  await expect(page.getByText("DeepSeek 识别页码 · 3 / 8")).toBeVisible();
  await expect(page.getByRole("button", { name: "导入图片" })).toBeDisabled();
  await page.getByRole("button", { name: "停止导入" }).click();
  await expect(page.getByText("正停止导入…")).toBeVisible();
  expect(await calls(page)).toEqual(["import.cancel"]);
});

test("scanned pages need consent before transfer", async ({ page }, info) => {
  await fixture(page, "zh", true, true, "ask");
  await expect(page.getByText(/需要识别的页码 · 2, 5/)).toBeVisible();
  expect(await calls(page)).toEqual([]);
  if (process.env.ME_QA && info.project.name === "phone")
    await page.screenshot({
      animations: "disabled",
      path: process.env.ME_QA + "/ocr-consent.png",
    });
  await page.getByRole("button", { name: "发送并识别 2 页" }).click();
  await expect(page.getByRole("dialog")).toHaveCount(0);
  expect(await calls(page)).toEqual(["import.confirm"]);
});
