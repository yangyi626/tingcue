import { test, expect, type Page } from "@playwright/test";

async function center(page: Page, empty = false) {
  await page.addInitScript((empty) => {
    const sources = [
      { doc: "m1", title: "发布评审", sample: "我先说一下结论。" },
      { doc: "m2", title: "项目例会", sample: "先讲结论，再说理由。" },
    ];
    const base = {
      scene: "",
      lang: "",
      project: "",
      sources,
      revision: 2,
      status: "active",
    };
    const items = empty
      ? []
      : [
          { ...base, id: "s1", kind: "style", text: "先给结论，再讲理由" },
          { ...base, id: "d1", kind: "decision", text: "先核实外部依赖" },
          {
            ...base,
            id: "m1",
            kind: "constraint",
            text: "周四留给用户访谈",
            sources: [],
          },
          {
            ...base,
            id: "s2",
            status: "pending",
            reviewKey: "proof",
            kind: "style",
            text: "先说清楚风险范围",
            sources: [
              {
                doc: "m3",
                title: "版本讨论",
                sample: "我习惯先把风险范围说清楚。",
              },
            ],
          },
        ];
    const tips = empty
      ? []
      : [
          {
            turn: 7,
            meeting: "m1",
            title: "发布评审",
            started: 1765785600000,
            adopted: false,
            rating: "",
            text: "接口最晚什么时候能交给测试？",
          },
        ];
    window.TingCueNative = {
      call(id, method, payload) {
        const a = JSON.parse(payload);
        let value: unknown = [];
        if (method === "state")
          value = {
            personal: true,
            twinCenter: true,
            phase: "idle",
            ui: empty ? "en" : "zh",
            lang: "zh",
            scene: "discussion",
            key: !empty,
            hermes: !empty,
            styleOptIn: !empty,
            recording: "off",
            recordingSamples: 0,
            revision: 1,
            notice: "",
            topic: "",
            working: 0,
            lines: [],
            refs: [],
            cue: "",
            pinned: "",
          };
        if (method === "personal.get")
          value = {
            fields: empty ? {} : { nickname: "林一", role: "产品经理" },
            flags: {},
            revision: 2,
            avatar: "",
            welcomed: !empty,
            shared: [],
          };
        if (method === "personal.stats")
          value = {
            since: 1765785600000,
            meetings: 3,
            tips: 1,
            ms: 3000,
            interrupted: 0,
          };
        if (method === "personal.center") value = { items, tips };
        if (method === "pref" || method === "pref.control") {
          const item = items.find((i) => i.id === (a.uid || a.candidate))!;
          if (
            a.opId &&
            (a.uid
              ? a.expectedRevision === item.revision
              : a.reviewKey === "proof")
          ) {
            item.status = a.action === "pause" ? "paused" : "active";
            item.revision++;
            if (a.text) item.text = a.text;
          }
        }
        if (
          method === "personal.rateCue" &&
          a.turn === 7 &&
          a.meeting === "m1"
        ) {
          Object.assign(tips[0], a);
          value = tips;
        }
        window.tingcueReply!({ id, value: structuredClone(value) });
      },
    };
  }, empty);
  await page.goto("/");
  await page
    .getByRole("navigation")
    .getByRole("button", { name: empty ? "Me" : "我的", exact: true })
    .click();
}

test("portrait has distinct evidence, versioned edits, review and persistent independent feedback", async ({
  page,
}) => {
  await center(page);
  const button = (name: string) =>
    page.getByRole("button", { name, exact: true });
  await expect(page.getByText("依据 2 场会议 · 3 条已确认记录")).toBeVisible();
  await expect(page.locator(".tcSummary")).not.toContainText("风险范围");
  await expect(page.locator(".meHero")).toHaveCount(0);
  expect(
    await page.evaluate(() => document.body.scrollWidth <= innerWidth),
  ).toBe(true);
  await page.getByText("依据 2 场会议 · 3 条已确认记录").click();
  const proof = page.getByRole("dialog", { name: "画像依据" });
  await expect(proof.getByText("手动添加")).toBeVisible();
  await expect(proof.getByText("项目例会")).toHaveCount(2);
  await page.keyboard.press("Escape");
  await page.getByText("先给结论，再讲理由").click();
  await expect(page.getByText("我先说一下结论。")).toBeVisible();
  await page.getByRole("textbox").fill("先介绍结论");
  await button("保存修改").click();
  await page.getByText("先介绍结论").click();
  await button("暂停使用").click();
  await expect(page.locator(".tcSummary")).not.toContainText("先介绍结论");
  await button("查看全部").click();
  await page.getByRole("dialog").getByText("先说清楚风险范围").click();
  await expect(page.getByText("我习惯先把风险范围说清楚。")).toBeVisible();
  await button("确认记录").click();
  await expect(page.getByRole("dialog").getByText("暂无记录")).toBeVisible();
  await page.keyboard.press("Escape");
  await expect(page.locator(".tcSummary")).toContainText("先说清楚风险范围");
  await button("有帮助").click();
  await expect(button("标记采用")).toHaveAttribute("aria-pressed", "false");
  await button("标记采用").click();
  await button("个人复盘").click();
  const dialog = page.getByRole("dialog");
  await expect(dialog.getByText("已采用")).toHaveAttribute(
    "aria-pressed",
    "true",
  );
  await expect(dialog.getByText("有帮助")).toHaveAttribute(
    "aria-pressed",
    "true",
  );
  await dialog.getByText("有帮助").click();
  await page.keyboard.press("Escape");
  await expect(button("有帮助")).toHaveAttribute("aria-pressed", "false");
  await button("系统设置").click();
  await expect(dialog.getByText("00:00:03")).toBeVisible();
  await dialog.getByText("数据与隐私").click();
  await expect(page.getByText("暂停全部个性化")).toBeVisible();
  await page.keyboard.press("Escape");
  await expect(dialog.getByText("00:00:03")).toBeVisible();
});

test("fresh Lite profile has no fabricated evidence and still allows setup", async ({
  page,
}) => {
  await center(page, true);
  await expect(page.getByText("Add a speaking preference")).toBeVisible();
  await expect(page.locator(".tcCounts b")).toHaveText(["0", "0", "0"]);
  await expect(page.locator(".tcTip,.tcProof")).toHaveCount(0);
  await page.getByText("Learning & privacy").click();
  await expect(page.getByText("Pause all personalization")).toBeVisible();
});
