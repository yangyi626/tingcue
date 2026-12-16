import { test, expect } from "@playwright/test";
test.beforeEach(async ({ page }) => {
  await page.addInitScript(() => {
    const state = {
      phase: "idle",
      ui: "zh",
      lang: "zh",
      scene: "discussion",
      topic: "",
      pinned: "",
      lines: [],
      refs: [],
      cue: "",
      key: true,
      notice: "",
      revision: 0,
      working: 0,
      recording: "off",
      delay: null,
    };
    const notes = Array.from({ length: 24 }, (_, i) => ({
      id: String(i),
      title: "第" + (i + 1) + "份材料",
      excerpt: "讨论摘要",
      kind: "note",
      enabled: true,
    }));
    window.TingCueNative = {
      call(id, method, payload) {
        const args = JSON.parse(payload);
        if (method === "settings") Object.assign(state, args);
        if (method === "delete") document.body.dataset.remove = args.id;
        window.tingcueReply!({
          id,
          value:
            method === "state"
              ? { ...state }
              : method === "list"
                ? notes
                : method === "prefs"
                  ? []
                  : 0,
        });
      },
    };
  });
  await page.goto("/");
});
test("scene and reply language sheets support dismissal, keyboard and shared selection", async ({
  page,
}) => {
  const scene = page.getByRole("button", { name: "发言场景" });
  await scene.click();
  const sheet = page.getByRole("dialog");
  await expect(
    sheet.getByRole("radio", { name: "群面与小组讨论" }),
  ).toHaveAttribute("aria-checked", "true");
  await page.keyboard.press("Escape");
  await expect(sheet).toHaveCount(0);
  await expect(scene).toBeFocused();
  await scene.click();
  await page.mouse.click(12, 30);
  await expect(sheet).toHaveCount(0);
  await expect(scene).toContainText("群面与小组讨论");
  await scene.click();
  await page.keyboard.press("ArrowDown");
  await page.keyboard.press("Enter");
  await expect(scene).toContainText("向领导汇报");
  const language = page.getByRole("button", { name: "AI 回复语言" });
  await language.click();
  await sheet.getByRole("radio", { name: "English" }).click();
  await expect(language).toContainText("英文");
  await page.getByRole("button", { name: "我的", exact: true }).click();
  await page.getByRole("button", { name: /表达习惯/ }).click();
  await expect(language).toHaveCount(0);
  await expect(scene).toHaveCount(0);
  await expect(page.getByRole("button", { name: "适用场景" })).toHaveCount(0);
  await page.getByRole("button", { name: "添加发言偏好" }).click();
  await expect(page.getByRole("button", { name: "适用场景" })).toBeVisible();
  await page.getByRole("button", { name: "取消" }).click();
  await page.keyboard.press("Escape");
  await page.getByRole("button", { name: "聆听", exact: true }).click();
  await expect(language).toContainText("英文");
  await expect(page.locator(".mobileApp select")).toHaveCount(0);
});
test("search, select and reopen a note, cancel and confirm removal", async ({
  page,
}) => {
  const context = page.getByRole("button", { name: "会话选项" });
  await context.click();
  await page.getByLabel("会话主题（选填）").fill("草稿");
  await page.getByRole("button", { name: "取消" }).click();
  await context.click();
  await expect(page.getByLabel("会话主题（选填）")).toHaveValue("");
  const note = page.getByRole("button", { name: "参考知识笔记" });
  await note.click();
  const sheet = page.getByRole("dialog");
  await sheet.getByRole("searchbox").fill("第23");
  await expect(sheet.getByRole("radio")).toHaveCount(1);
  await sheet.getByRole("radio").click();
  await expect(note).toHaveText("第23份材料");
  await note.click();
  await expect(
    sheet.getByRole("radio", { name: "第23份材料" }),
  ).toBeInViewport();
  await page.keyboard.press("Escape");
  await expect(note).toBeVisible();
  await page.getByRole("button", { name: "完成" }).click();
  await expect(page.locator(".sessionSummary")).toHaveText("第23份材料");
  await page.getByRole("button", { name: "知识库", exact: true }).click();
  await page.getByRole("button", { name: "我的资料" }).click();
  await page
    .getByRole("button", { name: /更多操作/ })
    .first()
    .click();
  const remove = page
    .getByRole("button", { name: "删除", exact: true })
    .first();
  await remove.click();
  await sheet.getByRole("button", { name: "取消" }).click();
  await expect(page.locator("body")).not.toHaveAttribute("data-remove", /.+/);
  await remove.click();
  await sheet.getByRole("button", { name: "确认删除" }).click();
  await expect(page.locator("body")).toHaveAttribute("data-remove", "0");
});

test("reader focus stays aligned with the selected option as a sheet opens", async ({
  page,
}) => {
  await page.emulateMedia({ reducedMotion: "no-preference" });
  await page.evaluate(() => {
    document.addEventListener("animationstart", (event) => {
      if (!(event.target instanceof HTMLDialogElement) || event.pseudoElement)
        return;
      const selected = event.target.querySelector('[aria-checked="true"]');
      if (!(selected instanceof HTMLButtonElement)) return;
      const top = selected.getBoundingClientRect().top;
      const active = document.activeElement === selected;
      event.target.addEventListener(
        "animationend",
        () => {
          selected.dataset.anchored = String(
            active && Math.abs(selected.getBoundingClientRect().top - top) < 1,
          );
        },
        { once: true },
      );
    });
  });
  await page.getByRole("button", { name: "AI 回复语言" }).click();
  const selected = page.getByRole("radio", { checked: true });
  await expect(selected).toHaveAttribute("data-anchored", "true", {
    timeout: 2000,
  });
});
