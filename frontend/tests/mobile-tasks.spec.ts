import { test, expect } from "@playwright/test";
test("tasks move between review, meeting and completion without mixing files into the timeline", async ({
  page,
}) => {
  await page.addInitScript(() => {
    const docs = [
      {
        id: "a",
        title: "例会",
        kind: "meeting",
        excerpt: "整理文档",
        audioMs: 12000,
      },
      { id: "b", title: "另一场", kind: "meeting", excerpt: "问题" },
      { id: "c", kind: "note", title: "笔记原文", excerpt: "资料" },
    ];
    let tasks = [
      { id: "1", title: "整理文档", status: "draft", meeting: "a", due: "" },
    ];
    window.TingCueNative = {
      call(id, method, payload) {
        const args = JSON.parse(payload);
        let value: unknown = null;
        if (method === "state")
          value = {
            phase: "idle",
            ui: "zh",
            lang: "zh",
            scene: "discussion",
            topic: "",
            cue: "",
            delay: null,
            refs: [],
            pinned: "",
            notice: "",
            lines: [],
            revision: 1,
          };
        if (method === "list") value = docs;
        if (method === "tasks") value = tasks;
        if (method === "read")
          value = { ...docs.find((d) => d.id === args.id), text: "这是摘要" };
        if (method === "changeTask") {
          tasks = tasks.filter((item) => item.id !== args.id);
          if (args.status !== "delete")
            tasks.push({ ...args, id: args.id || "2" });
          value = tasks;
        }
        window.tingcueReply!({ id, value });
      },
    };
  });
  await page.goto("/");
  const button = (name: string) =>
    page.getByRole("button", { name, exact: true });
  await expect(page.getByRole("navigation").getByRole("button")).toHaveText([
    "聆听",
    "待办",
    "知识库",
    "我的",
  ]);
  await button("待办").click();
  await button("核对").click();
  await button("截止日期").click();
  await button("今天").click();
  await button("确认加入待办").click();
  await expect(page.getByText("今天还有 1 项")).toBeVisible();
  await button("例会").click();
  const dialog = page.getByRole("dialog");
  await dialog.getByRole("button", { name: "完成 整理文档" }).click();
  await expect(
    dialog.getByRole("button", { name: "恢复 整理文档" }),
  ).toBeVisible();
  await dialog.getByRole("button", { name: "添加待办", exact: true }).click();
  await page.getByLabel("待办内容").fill("确认时间");
  await button("保存").click();
  await expect(dialog.getByText("确认时间")).toBeVisible();
  await button("返回").click();
  await button("知识库").click();
  await expect(button("另一场")).toBeVisible();
  await expect(button("笔记原文")).toHaveCount(0);
  await button("筛选").click();
  await page.getByLabel("有录音").check();
  await page.getByLabel("有待办").check();
  await button("完成").click();
  await expect(button("另一场")).toHaveCount(0);
  await expect(button("例会")).toBeVisible();
  await button("我的资料").click();
  await expect(button("笔记原文")).toBeVisible();
  await expect(button("例会")).toHaveCount(0);
  await button("待办").click();
  await button("确认时间").click();
  await button("删除").click();
  await button("确认").click();
  await expect(button("确认时间")).toHaveCount(0);
});

test("extract, edit, skip, save and reorder a batch without priority levels", async ({
  page,
}) => {
  await page.addInitScript(() => {
    let tasks = [
      { id: "old", title: "原来的事", due: "", meeting: "", status: "open" },
    ];
    window.TingCueNative = {
      call(id, method, payload) {
        const args = JSON.parse(payload);
        let value: unknown = null;
        if (method === "state")
          value = {
            phase: "idle",
            ui: "zh",
            lang: "zh",
            scene: "discussion",
            topic: "",
            cue: "",
            delay: null,
            refs: [],
            pinned: "",
            notice: "",
            lines: [],
            revision: 1,
          };
        if (method === "tasks") value = tasks;
        if (method === "list") value = [];
        if (method === "extractTasks") {
          if (args.text === "失败")
            return window.tingcueReply!({ id, value, error: "noKey" });
          value =
            args.text === "没有行动"
              ? []
              : [
                  { title: "向财务核价", due: "", quote: "先和财务核对折扣" },
                  { title: "发送报价", due: "", quote: "把报价发给客户" },
                  { title: "整理纪要", due: "", quote: "整理会议纪要" },
                ];
        }
        if (method === "addTasks") {
          if (
            args.tasks.some(
              (task: object) => Object.keys(task).sort().join() !== "due,title",
            )
          )
            throw new Error("unexpected data");
          tasks = [
            ...args.tasks.map((t: object, i: number) => ({
              ...t,
              id: String(i),
              status: "open",
              meeting: "",
            })),
            ...tasks,
          ];
          value = tasks;
        }
        if (method === "orderTasks") {
          tasks = args.ids.map((key: string) =>
            tasks.find((t) => t.id === key),
          );
          value = tasks;
        }
        window.tingcueReply!({ id, value });
      },
    };
  });
  await page.goto("/");
  const tap = async (name: string) =>
    page.getByRole("button", { name, exact: true }).click();
  await tap("待办");
  await page.getByRole("button", { name: /AI 提取待办/ }).click();
  await page.getByLabel("原文").fill("失败");
  await tap("提取并排序");
  await expect(page.getByRole("alert")).toContainText("API Key");
  await expect(page.getByLabel("原文")).toHaveValue("失败");
  await page.getByLabel("原文").fill("没有行动");
  await tap("提取并排序");
  await expect(page.getByRole("alert")).toContainText("没有发现");
  await tap("清空");
  await tap("试用示例");
  await tap("提取并排序");
  await expect(page.locator(".planCopy strong")).toHaveText([
    "向财务核价",
    "发送报价",
    "整理纪要",
  ]);
  await tap("选择 整理纪要");
  await tap("移动 发送报价");
  await tap("第 1 项");
  await page.getByRole("button", { name: /^发送报价/ }).click();
  await expect(page.getByText("把报价发给客户", { exact: true })).toBeVisible();
  await page.getByLabel("待办内容").fill("把报价发给客户");
  await tap("截止日期");
  await tap("今天");
  await tap("完成");
  await tap("添加 2 项");
  await expect(page.locator(".taskName")).toHaveText([
    "把报价发给客户",
    "向财务核价",
    "原来的事",
  ]);
  await tap("调整顺序");
  const grip = page.getByRole("button", { name: "移动 把报价发给客户" });
  await grip.press("ArrowDown");
  await expect(page.locator(".planCopy strong").nth(1)).toHaveText(
    "把报价发给客户",
  );
  await grip.press("ArrowUp");
  await grip.dragTo(page.getByRole("button", { name: "移动 向财务核价" }));
  await expect(page.locator(".planCopy strong").nth(1)).toHaveText(
    "把报价发给客户",
  );
  await tap("保存顺序");
  await tap("按日期");
  await expect(page.getByText("今天还有 1 项")).toBeVisible();
  await tap("按顺序");
  await expect(page.locator(".taskName")).toHaveText([
    "向财务核价",
    "把报价发给客户",
    "原来的事",
  ]);
  await expect(page.locator(".taskStack")).not.toContainText("优先级");
});

test("touch sort auto-scrolls, cancels safely and commits only on save", async ({
  page,
  isMobile,
}) => {
  test.skip(!isMobile, "Touch gestures");
  await page.addInitScript(() => {
    let tasks = Array.from({ length: 18 }, (_, i) => ({
      id: String(i),
      title: "待办 " + (i + 1),
      due: "",
      status: "open",
      meeting: "",
    }));
    window.TingCueNative = {
      call(id, method, payload) {
        let value: unknown = null;
        if (method === "state")
          value = {
            phase: "idle",
            ui: "zh",
            lang: "zh",
            scene: "discussion",
            topic: "",
            cue: "",
            delay: null,
            refs: [],
            pinned: "",
            notice: "",
            lines: [],
            revision: 1,
          };
        if (method === "list") value = [];
        if (method === "orderTasks")
          tasks = JSON.parse(payload).ids.map((id: string) =>
            tasks.find((t) => t.id === id),
          );
        if (method === "tasks" || method === "orderTasks") value = tasks;
        window.tingcueReply!({ id, value });
      },
    };
  });
  await page.goto("/");
  const tap = async (name: string) =>
    page.getByRole("button", { name, exact: true }).tap();
  await tap("待办");
  await tap("调整顺序");
  const cdp = await page.context().newCDPSession(page);
  const rows = page.locator(".planRows");
  const first = page.locator(".planGrip").first();
  await expect(first).toBeVisible();
  const drag = async () => {
    const box = (await first.boundingBox())!;
    const area = (await rows.boundingBox())!;
    const x = box.x + box.width / 2,
      y = box.y + box.height / 2;
    await cdp.send("Input.dispatchTouchEvent", {
      type: "touchStart",
      touchPoints: [{ x, y }],
    });
    await cdp.send("Input.dispatchTouchEvent", {
      type: "touchMove",
      touchPoints: [{ x, y: area.y + area.height - 6 }],
    });
    await expect(page.locator(".lifted")).toHaveCount(1);
  };
  await drag();
  await cdp.send("Input.dispatchTouchEvent", {
    type: "touchCancel",
    touchPoints: [],
  });
  await expect(page.locator(".lifted")).toHaveCount(0);
  await expect(page.locator(".planCopy strong").first()).toHaveText("待办 1");
  await rows.evaluate((el) => (el.scrollTop = 0));
  await drag();
  await expect
    .poll(() =>
      rows.evaluate((el) => el.scrollHeight - el.clientHeight - el.scrollTop),
    )
    .toBeLessThan(2);
  await cdp.send("Input.dispatchTouchEvent", {
    type: "touchEnd",
    touchPoints: [],
  });
  await expect(page.locator(".planCopy strong").last()).toHaveText("待办 1");
  await expect(page.locator(".planPositions")).toHaveCount(0);
  await tap("取消");
  await expect(page.locator(".taskName").first()).toHaveText("待办 1");
  await tap("调整顺序");
  await tap("移动 待办 1");
  await tap("第 18 项");
  await tap("保存顺序");
  await expect(page.locator(".taskName").last()).toHaveText("待办 1");
});

test("a reviewed task jumps to the exact speaker, replays only on request and rejects stale quotes", async ({
  page,
}) => {
  await page.addInitScript(() => {
    const doc = {
      id: "review",
      title: "排期评审",
      kind: "meeting",
      excerpt: "安排",
    };
    const tasks = [
      {
        id: "one",
        title: "修改后的标题",
        meeting: doc.id,
        sourceTurn: 19,
        sourceRevision: 2,
        status: "open",
        due: "",
      },
    ];
    let reads = 0;
    window.TingCueNative = {
      call(id, method, payload) {
        let value: unknown = null;
        if (method === "state")
          value = {
            phase: "idle",
            ui: "zh",
            lang: "zh",
            scene: "discussion",
            topic: "",
            cue: "",
            delay: null,
            refs: [],
            pinned: "",
            notice: "",
            lines: [],
            revision: 1,
          };
        if (method === "list") value = [doc];
        if (method === "tasks") value = tasks;
        if (method === "read") {
          ++reads;
          const speakers = Array.from({ length: 32 }, (_, i) => ({
            n: i + 1,
            revision: reads > 2 ? 3 : 2,
            identity: i === 18 ? "SELF" : "OTHER",
            origin: "manual",
            text: i === 18 || i === 1 ? "我周五补排期" : "讨论事项 " + i,
          }));
          value = {
            ...doc,
            text: "摘要",
            speakers,
            recording:
              reads === 1
                ? {
                    status: "ready",
                    samples: 144000,
                    turns: [
                      { n: 2, text: "我周五补排期", start: 0, end: 24000 },
                      {
                        n: 19,
                        text: "我周五补排期",
                        start: 80000,
                        end: 110000,
                      },
                    ],
                  }
                : undefined,
          };
        }
        if (method === "playRecording")
          document.body.dataset.replayed = JSON.parse(payload).ms.toString();
        window.tingcueReply!({ id, value });
      },
    };
  });
  await page.goto("/");
  const button = (name: string) =>
    page.getByRole("button", { name, exact: true });
  await button("待办").click();
  const source = page.getByRole("button", { name: /原句.*排期评审/ });
  await source.click();
  const focus = page.locator('.turnReview button[aria-current="true"]');
  await expect(focus).toBeInViewport();
  await expect(focus).toBeFocused();
  await expect(focus.locator("strong")).toHaveText("我");
  await expect(focus.locator("mark")).toHaveText("我周五补排期");
  await expect(page.locator("body")).not.toHaveAttribute("data-replayed");
  await button("回听这句").click();
  await expect(page.locator("body")).toHaveAttribute("data-replayed", "4700");
  await button("返回").click();
  await source.click();
  await expect(focus).toBeInViewport();
  await expect(button("回听这句")).toHaveCount(0);
  await button("返回").click();
  await source.click();
  await expect(page.getByText(/原句已更改或移除/)).toBeVisible();
  await expect(page.getByRole("dialog")).toHaveCount(0);
});
