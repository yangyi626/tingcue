import { expect, test, type Page } from "@playwright/test";

async function install(
  page: Page,
  learning = false,
  options: { key?: boolean; version?: string } = {},
) {
  await page.addInitScript(
    ({ learning, options }) => {
      const profile = {
        fields: {},
        shared: [],
        flags: {} as Record<string, boolean>,
        revision: 0,
        avatar: "",
        welcomed: false,
      };
      const voice = {
        verified: 0,
        enabled: false,
        invalid: false,
        live: false,
        status: "idle",
        opId: "",
        segment: 0,
        reason: "",
        elapsed: 0,
        counts: [0, 0, 0],
      };
      const calls: string[] = [];
      Object.assign(window, { calls });
      let records: Record<string, unknown>[] = [];
      const s = {
        owner: true,
        personal: true,
        version: "0.2.23",
        phase: "idle",
        notice: "",
        ui: "zh",
        lang: "en",
        topic: "",
        scene: "discussion",
        pinned: "",
        revision: 0,
        working: 0,
        key: learning,
        hermes: learning,
        styleOptIn: learning,
        delay: null,
        recording: "off",
        recordingSamples: 0,
        cue: "",
        lines: [],
        refs: [],
        ...options,
      };
      window.TingCueNative = {
        call(id, method, payload) {
          const patch = JSON.parse(payload);
          calls.push(method);
          let value: unknown = 0;
          if (method === "state" || method === "settings") {
            if (method === "settings") Object.assign(s, patch);
            value = s;
          } else if (["list", "tasks", "prefs"].includes(method)) value = [];
          else if (method === "learning.summary")
            value = { style: 1, memory: 0, queued: 0 };
          else if (method === "learning.history" || method === "candidates")
            value = [
              {
                id: "qa1",
                action: "candidate",
                stamp: 1700000000000,
                title: "试点讨论",
                review: "style",
                sample: "我喜欢先讲结论",
                text: "先给结论",
                scene: "briefing",
                lang: "zh",
                origin: "manual",
              },
            ];
          else if (method === "personal.get") value = profile;
          else if (method === "personal.stats")
            value = {
              meetings: 2,
              ms: 120000,
              since: 1700000000000,
              tips: 2,
              interrupted: 0,
            };
          else if (method === "personal.storage")
            value = {
              documents: 100,
              models: 2097152,
              avatars: 0,
              other: 64,
              recordings: 0,
              audioCount: 0,
              erase: patch.scope
                ? {
                    scope: patch.scope,
                    token: "short-ticket",
                    tasks: 3,
                    documents: 1,
                    meetings: 2,
                    memories: 1,
                    candidates: 2,
                    recordings: 0,
                  }
                : undefined,
            };
          else if (method === "personal.erase") {
            if (
              !patch.confirmed ||
              patch.token !== "short-ticket" ||
              patch.scope !== "profile"
            )
              throw Error("unsafe cleanup");
            value = true;
          } else if (method === "memory.list") value = records;
          else if (method === "memory.apply") {
            if (!patch.opId) throw Error("missing ID");
            if (patch.action === "save")
              records = [
                {
                  ...patch,
                  id: "memory1",
                  status: "active",
                  sources: [],
                  revision: 1,
                },
              ];
            if (patch.action === "pause") records[0].status = "paused";
            if (patch.action === "delete") records = [];
            value = records;
          } else if (method === "owner.status") value = voice;
          else if (method === "owner.start") {
            if (
              !patch.localOnly ||
              !patch.opId ||
              patch.segment !== voice.segment
            )
              throw Error("recording without consent");
            Object.assign(voice, {
              status: voice.segment === 3 ? "ready" : "next",
              opId: patch.opId,
              segment: voice.segment === 3 ? 3 : voice.segment + 1,
            });
          } else if (method === "owner.commit") {
            if (voice.status !== "ready" || patch.opId !== voice.opId)
              throw Error("unverified");
            Object.assign(voice, {
              verified: 1700000000000,
              enabled: true,
              status: "idle",
              segment: 0,
              opId: "",
            });
          } else if (method === "owner.erasePreview") {
            value = {
              token: "voice-ticket",
              labels: 3,
              learned: 2,
              drafts: 1,
              candidates: 4,
            };
          } else if (method === "owner.delete") {
            if (
              !patch.confirmed ||
              !patch.clearHistory ||
              patch.token !== "voice-ticket"
            )
              throw Error("unexpected scope");
            Object.assign(voice, { verified: 0, enabled: false });
          } else if (
            method === "personal.save" ||
            method === "personal.consent"
          ) {
            if (patch.expectedRevision !== profile.revision || !patch.opId)
              throw Error("missing operation or incorrect revision");
            if (method === "personal.save") {
              profile.welcomed = true;
              if (patch.fields) profile.fields = patch.fields;
              if (patch.shared) profile.shared = patch.shared;
            } else profile.flags[patch.feature] = patch.enabled;
            profile.revision++;
            value = profile;
          } else if (method === "start" || method === "previewVoice")
            throw Error("Unexpected recording or synthesis");
          window.tingcueReply!({ id, value: structuredClone(value) });
        },
      };
    },
    { learning, options },
  );
  await page.goto("/");
  await page
    .getByRole("navigation")
    .getByRole("button", { name: "我的" })
    .click();
}

test("personal data stays local by default and editing can be cancelled", async ({
  page,
}) => {
  await install(page);
  await expect(page.getByText("00:02:00")).toBeVisible();
  await page.getByRole("button", { name: "稍后再说" }).click();
  await expect(page.getByText("让提示更适合你")).toHaveCount(0);
  await page.getByRole("button", { name: /个人画像/ }).click();
  await page.getByLabel("昵称", { exact: true }).fill("李".repeat(25));
  await expect(page.getByRole("button", { name: "保存资料" })).toBeDisabled();
  await page.getByLabel("昵称", { exact: true }).fill("测试用户");
  await page.getByLabel("职责", { exact: true }).fill("负责试点交付");
  await expect(page.getByText("未选择任何字段")).toBeVisible();
  const duties = page.getByLabel("职责允许用于提示");
  await expect(duties).toHaveAccessibleName("职责允许用于提示，未勾选");
  await duties.check();
  await expect(duties).toHaveAccessibleName("职责允许用于提示，已勾选");
  await expect(page.locator(".meSummary")).toContainText("负责试点交付");
  await expect(page.locator(".meSummary")).not.toContainText("测试用户");
  await page.keyboard.press("Escape");
  await page.getByText("继续编辑").click();
  await page.getByRole("button", { name: "保存资料" }).click();
  await expect(page.getByRole("button", { name: /测试用户/ })).toBeVisible();
  await page.getByRole("button", { name: /个人画像/ }).click();
  await page.getByLabel("昵称", { exact: true }).fill("不保存");
  await page.keyboard.press("Escape");
  await page.getByText("放弃更改").click();
  await expect(page.getByRole("button", { name: /测试用户/ })).toBeVisible();
  await page.getByRole("button", { name: "数据与隐私" }).click();
  await page.getByLabel("暂停全部个性化").check();
  await expect(page.getByLabel("暂停全部个性化")).toHaveAccessibleName(
    "暂停全部个性化，已勾选",
  );
  await page.keyboard.press("Escape");
  await page.getByRole("button", { name: "存储空间" }).click();
  await expect(page.getByText("2.0 MB")).toBeVisible();
});

test("bilingual profile respects large text and keyboard-sized viewports", async ({
  page,
}, info) => {
  await install(page);
  for (const width of [360, 393, 1024]) {
    await page.setViewportSize({ width, height: width === 360 ? 800 : 852 });
    for (const lang of ["zh", "en"]) {
      await page
        .getByRole("button", { name: /界面语言|Interface language/ })
        .click();
      await page
        .getByRole("radio", { name: lang === "zh" ? "中文" : "English" })
        .click();
      await page.evaluate(() => {
        for (const el of document.querySelectorAll<HTMLElement>(".me, .me *"))
          el.style.removeProperty("font-size");
      });
      const check = () =>
        page.evaluate(() =>
          [
            document.documentElement,
            ...document.querySelectorAll<HTMLElement>(
              ".meCheck,.sheetBody,.meRow,.meIdentity,.interfaceSwitch",
            ),
          ].every((e) => e.scrollWidth <= e.clientWidth + 1),
        );
      expect(await check()).toBe(true);
      if (process.env.ME_QA && info.project.name === "phone")
        await page.screenshot({
          path: process.env.ME_QA + "/me-" + width + "-" + lang + ".png",
          fullPage: true,
        });
      await page
        .getByRole("button", { name: /个人画像|Personal profile/ })
        .click();
      await page.evaluate(() => {
        const nodes = [...document.querySelectorAll<HTMLElement>(".me *")];
        const sizes = nodes.map((el) =>
          parseFloat(getComputedStyle(el).fontSize),
        );
        nodes.forEach((el, i) => (el.style.fontSize = sizes[i] * 1.3 + "px"));
      });
      expect(await check()).toBe(true);
      const smallTargets = await page
        .locator(
          ".me button, .me .meCheck, .me .meInput input, .me .meInput textarea",
        )
        .evaluateAll((controls) =>
          controls
            .filter((control) => {
              const { width, height } = control.getBoundingClientRect();
              return width > 0 && height > 0 && (width < 44 || height < 44);
            })
            .map((control) => control.className || control.tagName),
        );
      expect(smallTargets).toEqual([]);
      const role = page.getByRole("textbox", {
        name: lang === "zh" ? "当前角色" : "Role",
        exact: true,
      });
      await role.focus();
      await page.setViewportSize({ width, height: 475 });
      await expect(role).toBeInViewport({ ratio: 1 });
      await expect(
        page.getByRole("checkbox", {
          name:
            lang === "zh"
              ? "当前角色允许用于提示，未勾选"
              : "Role for suggestions, unchecked",
        }),
      ).toBeDisabled();
      await page.getByRole("textbox").last().focus();
      const button = page.getByRole("button", {
        name: /保存资料|Save profile/,
      });
      await button.scrollIntoViewIfNeeded();
      await expect(button).toBeInViewport();
      await page.keyboard.press("Escape");
      await page.setViewportSize({ width, height: width === 360 ? 800 : 852 });
    }
  }
});

test("voice setup uses four deliberate recordings and separate deletion consent (mock bridge)", async ({
  page,
}) => {
  await install(page);
  await page.getByRole("button", { name: /声纹管理/ }).click();
  await expect(
    page.getByText(/声纹仅在本机核对，不影响播报，也不用于学习/),
  ).toBeVisible();
  const captures = () =>
    page.evaluate(
      () =>
        (window as unknown as { calls: string[] }).calls.filter(
          (m) => m === "owner.start",
        ).length,
    );
  expect(await captures()).toBe(0);
  for (const label of ["开始录入", "录制下一段", "录制下一段", "录制验证句"])
    await page.getByRole("button", { name: label, exact: true }).click();
  expect(await captures()).toBe(4);
  await page.getByRole("button", { name: "保存并启用" }).click();
  await page.getByRole("button", { name: "删除声纹", exact: true }).click();
  const clear = page.getByRole("checkbox", { name: /同时清除历史/ });
  await expect(clear).not.toBeChecked();
  await clear.check();
  await expect(
    page.getByText(/3 条标注、2 条衍生习惯、4 条候选和 1 条承诺草稿/),
  ).toBeVisible();
  await clear.uncheck();
  await expect(page.getByText(/3 条标注/)).toHaveCount(0);
  await clear.check();
  await page.getByRole("button", { name: "确认删除" }).click();
  await expect(page.getByRole("button", { name: "开始录入" })).toBeVisible();
  expect(await captures()).toBe(4);
});
test("manual memory can be paused and profile cleanup needs two confirmations (mock bridge)", async ({
  page,
}) => {
  await install(page);
  const click = async (name: string) =>
    page.getByRole("button", { name, exact: true }).click({ timeout: 4500 });
  await click("长期记忆");
  await click("添加记忆");
  await page.getByRole("textbox", { name: "记忆内容" }).fill("先看交付风险");
  await click("保存记忆");
  await expect(page.getByText("先看交付风险")).toBeVisible();
  await click("暂停");
  await expect(page.getByText("决策习惯 · 已暂停")).toBeVisible();
  await page.keyboard.press("Escape");
  await click("存储空间");
  await click("清除个人档案");
  await expect(page.getByText(/2 条待确认的学习候选/)).toBeVisible();
  await click("继续清理");
  const erased = () =>
    page.evaluate(
      () =>
        (window as unknown as { calls: string[] }).calls.filter(
          (m) => m === "personal.erase",
        ).length,
    );
  expect(await erased()).toBe(0);
  await page.keyboard.press("Escape");
  expect(await erased()).toBe(0);
  await click("清除个人档案");
  await click("继续清理");
  await click("永久删除");
  await expect.poll(erased).toBe(1);
});

test("a verified pending statement can be reviewed from learning history", async ({
  page,
}) => {
  await install(page, true);
  await expect(
    page.getByRole("button", { name: /表达习惯.*待确认 1 条/ }),
  ).toBeVisible();
  await page.getByRole("button", { name: "学习记录" }).click();
  await expect(page.getByText("我喜欢先讲结论")).toBeVisible();
  await expect(page.getByText("向领导汇报 · 中文")).toBeVisible();
  await page.getByRole("button", { name: "核对表达习惯" }).click();
  await expect(page.getByText("你已标注为本人发言")).toBeVisible();
  await expect(page.getByText("说话人未经确认")).toHaveCount(0);
  const style = page.getByRole("dialog", { name: "表达习惯", exact: true });
  await style.getByText("核对转写原句").click();
  await expect(style.getByText("我喜欢先讲结论")).toBeVisible();
  await page.keyboard.press("Escape");
  await expect(
    page.getByRole("button", { name: "核对表达习惯" }),
  ).toBeFocused();
});

for (const resolution of ["replace", "keep", "scope"] as const) {
  test(
    "review evidence and resolve a decision conflict by " + resolution,
    async ({ page }, testInfo) => {
      await install(page, true);
      await page.evaluate(() => {
        const fallback = window.TingCueNative!.call.bind(window.TingCueNative);
        const base = {
          kind: "decision",
          scene: "briefing",
          lang: "zh",
          project: "蓝鹭",
          origin: "derived",
        };
        const active = {
          ...base,
          id: "existing",
          body: "优先考虑用户影响",
          status: "active",
          revision: 9,
          sources: [],
        };
        const pending = {
          ...base,
          id: "proposed",
          body: "取舍时先比较交付风险",
          status: "pending",
          revision: 3,
          sources: [
            {
              turn: 1,
              title: "蓝鹭试点讨论",
              sample: "我选择方案时通常先看交付风险。",
            },
            {
              turn: 2,
              title: "一期复盘",
              sample: "我做决定时先考虑交付的风险。",
            },
          ],
        };
        window.TingCueNative!.call = (id, method, payload) => {
          if (method === "memory.list")
            window.tingcueReply!({ id, value: [pending, active] });
          else if (method === "memory.apply") {
            const patch = JSON.parse(payload);
            document.body.dataset.patch = JSON.stringify(patch);
            window.tingcueReply!({ id, value: [active] });
          } else fallback(id, method, payload);
        };
      });
      const click = async (name: string) =>
        page.getByRole("button", { name, exact: true }).click();
      await click("长期记忆");
      await click("核对并采纳");
      const modal = page.getByRole("dialog").last();
      await modal.locator("summary").click();
      await expect(
        modal.getByText("我做决定时先考虑交付的风险。"),
      ).toBeVisible();
      await expect(modal.getByText("蓝鹭试点讨论")).toBeVisible();
      await modal.locator("summary").click();
      const editor = modal.getByRole("textbox", { name: "记忆内容" });
      await editor.fill("优先考虑用户影响");
      await expect(modal.getByRole("alert")).toContainText("已有相同记忆");
      await expect(modal.getByText("确认替换")).toHaveCount(0);
      await editor.fill("先交代交付风险");
      await expect(modal.getByText("优先考虑用户影响")).toBeVisible();
      await expect(page.locator("body")).not.toHaveAttribute(
        "data-patch",
        /.+/,
      );
      if (resolution === "scope") {
        await modal.getByLabel("所属项目（留空通用）").fill("二期");
        await expect(modal.getByText("确认替换")).toHaveCount(0);
        await click("确认采纳");
      } else if (resolution === "keep") await click("保留原项并忽略建议");
      else {
        await modal.getByText("确认替换").scrollIntoViewIfNeeded();
        if (process.env.ME_QA)
          await page.screenshot({
            animations: "disabled",
            path:
              process.env.ME_QA + "/memory-" + testInfo.project.name + ".png",
          });
        await click("确认替换");
      }
      const patch = await page.evaluate(() =>
        JSON.parse(document.body.dataset.patch!),
      );
      expect(patch.id).toBe("proposed");
      expect(patch.expectedRevision).toBe(3);
      expect(patch.opId).toBeTruthy();
      expect(patch.action).toBe(resolution === "keep" ? "dismiss" : "accept");
      expect(patch.replace).toBe(
        resolution === "replace" ? "existing" : undefined,
      );
      expect(patch.replaceRevision).toBe(
        resolution === "replace" ? 9 : undefined,
      );
      expect(patch.project).toBe(resolution === "scope" ? "二期" : "蓝鹭");
      expect(patch.body).toBe("先交代交付风险");
    },
  );
}

test("session opt-out clears previous voice preparation and reaches the new preparation request", async ({
  page,
}) => {
  await install(page, true);
  await page.evaluate(() => {
    const bridge = window.TingCueNative!;
    const original = bridge.call.bind(bridge);
    let ready = true;
    bridge.call = (id, method, payload) => {
      if (method === "state") {
        window.tingcueReply!({
          id,
          value: {
            phase: "idle",
            personal: true,
            prepId: ready ? "approved" : null,
            voiceDraftId: ready ? "approved" : null,
            ui: "zh",
            lang: "zh",
            key: true,
            topic: "",
            pinned: "",
            scene: "discussion",
            lines: [],
            refs: [],
            revision: 0,
            working: 0,
            notice: "",
            cue: "",
            delay: null,
            recording: "off",
            recordingSamples: 0,
          },
        });
      } else if (method === "clearVoice") {
        ready = false;
        document.body.dataset.cleared = "yes";
        window.tingcueReply!({ id, value: true });
      } else if (method === "prepare") {
        document.body.dataset.prepared = payload;
        window.tingcueReply!({ id, error: "offline", value: null });
      } else original(id, method, payload);
    };
    window.dispatchEvent(new Event("tingcue-update"));
  });
  await page
    .getByRole("navigation")
    .getByRole("button", { name: "聆听" })
    .click();
  await page.getByRole("button", { name: "会话选项" }).click();
  await page
    .getByRole("checkbox", { name: "本场不使用个人资料及偏好" })
    .check();
  await page.getByRole("button", { name: "完成", exact: true }).click();
  await expect(page.locator("body")).toHaveAttribute("data-cleared", "yes");
  await page.getByRole("button", { name: /会前准备/ }).click();
  await page.getByText("根据笔记准备发言").click();
  await expect(page.locator("body")).toHaveAttribute(
    "data-prepared",
    '{"skipPersonal":true}',
  );
});

test("style approval compares source revisions and conflicting wording before writing", async ({
  page,
}, testInfo) => {
  await install(page, true);
  await page.evaluate(() => {
    const bridge = window.TingCueNative!;
    const fallback = bridge.call.bind(bridge);
    const prior = {
      text: "先说原因，再说结论",
      uid: "existing",
      scene: "briefing",
      lang: "zh",
      revision: 4,
      active: true,
    };
    const sources = [
      { title: "试点讨论", sample: "我习惯先给结论，再说原因。" },
      { title: "一期复盘", sample: "我喜欢先讲结论，再说原因。" },
    ];
    const candidate = {
      text: "先说结论，再解释原因",
      id: "new",
      scene: "briefing",
      lang: "zh",
      title: "试点讨论",
      sources,
      reviewKey: "qa-verified",
      origin: "manual",
    };
    const send = window.tingcueReply!;
    window.tingcueReply = (response) => {
      if (
        response.value &&
        typeof response.value === "object" &&
        "phase" in response.value
      )
        Object.assign(response.value, { styleReview: true });
      send(response);
    };
    bridge.call = (id, method, payload) => {
      if (method === "candidates") send({ id, value: [candidate] });
      else if (method === "prefs") send({ id, value: [prior] });
      else if (method === "pref.check") send({ id, value: [prior] });
      else if (method === "pref") {
        document.body.dataset.style = payload;
        const patch = JSON.parse(payload);
        send({
          id,
          value: [
            { ...prior, active: false },
            {
              ...candidate,
              text: patch.text,
              active: true,
              derived: true,
              uid: "new",
              revision: 1,
            },
          ],
        });
      } else fallback(id, method, payload);
    };
    window.dispatchEvent(new Event("tingcue-update"));
  });
  await page.getByRole("button", { name: /表达习惯/ }).click();
  await page.getByText(/核对转写原句/).click();
  await expect(page.getByText("我喜欢先讲结论，再说原因。")).toBeVisible();
  await page.getByRole("button", { name: "查看并编辑" }).click();
  await page.getByLabel("希望提示怎么说？").fill("先讲结论，再说原因");
  await page.getByRole("button", { name: "记住这个偏好" }).click();
  const dialog = page.getByRole("dialog").last();
  await expect(dialog.getByText("先说原因，再说结论")).toBeVisible();
  await expect(dialog.getByText("先讲结论，再说原因")).toBeVisible();
  await expect(page.locator("body")).not.toHaveAttribute("data-style", /.+/);
  if (process.env.ME_QA)
    await page.screenshot({
      animations: "disabled",
      path: process.env.ME_QA + "/style-" + testInfo.project.name + ".png",
    });
  await dialog.getByRole("button", { name: "返回修改范围" }).click();
  await expect(page.getByLabel("希望提示怎么说？")).toHaveValue(
    "先讲结论，再说原因",
  );
  await page.getByRole("button", { name: "记住这个偏好" }).click();
  await page.getByRole("button", { name: "替换并暂停原偏好" }).click();
  const patch = await page.evaluate(() =>
    JSON.parse(document.body.dataset.style!),
  );
  expect(patch).toMatchObject({
    candidate: "new",
    reviewKey: "qa-verified",
    replace: [{ uid: "existing", revision: 4 }],
    expectedRevision: 0,
    text: "先讲结论，再说原因",
  });
  expect(patch.opId).toBeTruthy();
  expect(patch).not.toHaveProperty("sources");
  await expect(page.getByText(/已暂停/)).toBeVisible();
  await expect(page.getByText("待确认 · 尚未使用")).toHaveCount(0);
});

test("late local meeting completion refreshes usage without an archive or a profile reload", async ({
  page,
}) => {
  await install(page);
  await expect(page.getByText("00:02:00")).toBeVisible();
  await page.evaluate(() => {
    const bridge = window.TingCueNative!;
    const fallback = bridge.call.bind(bridge);
    const reply = window.tingcueReply!;
    const ids = new Set<number>();
    window.tingcueReply = (res) => {
      if (ids.delete(res.id))
        Object.assign(res.value as object, { usageRevision: 1 });
      reply(res);
    };
    bridge.call = (id, method, payload) => {
      if (method === "state") ids.add(id);
      if (method === "personal.stats") {
        reply({
          id,
          value: {
            meetings: 3,
            ms: 121050,
            tips: 3,
            interrupted: 1,
            since: 1700000000000,
          },
        });
        return;
      }
      if (method === "personal.get") throw Error("unrelated profile reload");
      fallback(id, method, payload);
    };
    window.dispatchEvent(new Event("tingcue-update"));
  });
  await expect(page.getByText("00:02:01")).toBeVisible();
  await expect(page.locator(".meSince")).toContainText("1 场曾中断");
  await expect(page.locator(".meStats strong")).toHaveText([
    "3",
    "00:02:01",
    "3",
  ]);
});

test("a missing key blocks new analysis but leaves manual preferences and revocation available", async ({
  page,
}) => {
  await install(page, true, { key: false });
  await expect(page.getByText("缺少密钥")).toBeVisible();
  await page.getByRole("button", { name: /表达习惯/ }).click();
  await expect(page.getByText(/会后学习需要密钥/)).toBeVisible();
  const toggle = page.getByRole("checkbox", { name: /会后学习我的表达习惯/ });
  await toggle.uncheck();
  await expect(toggle).toBeDisabled();
  await page.getByRole("button", { name: /添加发言偏好/ }).click();
  await expect(page.getByLabel("希望提示怎么说？")).toBeEditable();
  await page.keyboard.press("Escape");
  await expect(page.getByText("手动管理")).toBeVisible();
});

test("legacy browser preview reports sample data and never offers device capabilities", async ({
  page,
}) => {
  await install(page, true, { version: "UI Preview" });
  await expect(page.getByRole("note")).toContainText("模拟数据");
  await expect(page.getByText("声纹管理")).toHaveCount(0);
  await expect(page.getByText("会后学习已开")).toHaveCount(0);
  await page.getByRole("button", { name: /表达习惯/ }).click();
  await expect(page.getByText(/手动添加和修改表达习惯/)).toBeVisible();
  await expect(
    page.getByRole("button", { name: /添加发言偏好/ }),
  ).toBeEnabled();
  await page.keyboard.press("Escape");
  await page.getByRole("button", { name: /模型配置/ }).click();
  await expect(
    page.getByRole("button", { name: "配置 API Key" }),
  ).toBeDisabled();
  await page.keyboard.press("Escape");
  await page
    .getByRole("navigation")
    .getByRole("button", { name: "聆听" })
    .click();
  await expect(page.getByRole("button", { name: "开始聆听" })).toBeDisabled();
  await expect(page.getByRole("button", { name: "试听播报" })).toBeDisabled();
  expect(
    await page.evaluate(() =>
      Reflect.get(window, "calls").filter((m: string) =>
        /^(learning|owner|personal|candidates|start|previewVoice)/.test(m),
      ),
    ),
  ).toEqual([]);
});

test("profile returns focus through confirmation, discard and first save", async ({
  page,
}) => {
  await install(page);
  const card = page.getByRole("button", { name: /个人画像/ });
  const intro = page.getByRole("button", { name: "填写资料" });
  await card.focus();
  await page.keyboard.press("Enter");
  const role = page.getByRole("textbox", { name: "当前角色", exact: true });
  await role.fill("交付");
  await page.keyboard.press("Escape");
  const dialog = page.getByRole("dialog", { name: "放弃未保存的更改？" });
  await expect(dialog).toBeVisible();
  await page.keyboard.press("Escape");
  await expect(role).toBeFocused();
  await page.keyboard.press("Escape");
  await dialog.getByRole("button", { name: "放弃更改" }).click();
  await expect(card).toBeFocused({ timeout: 1200 });
  await page.keyboard.press("Tab");
  await expect(intro).toBeFocused();
  await page.keyboard.press("Enter");
  await expect(role).toHaveValue("");
  await page.getByLabel("昵称", { exact: true }).fill("测试用户");
  await page.getByRole("button", { name: "保存资料" }).click();
  await expect(intro).toHaveCount(0);
  await expect(card).toBeFocused({ timeout: 1200 });
  await expect(card).toHaveAccessibleName("测试用户 个人画像");
});
test("return from a touch-opened profile and skip introductory setup", async ({
  page,
}) => {
  await install(page);
  const card = page.getByRole("button", { name: /个人画像/ });
  if (test.info().project.name === "phone") await card.tap();
  else await card.click();
  await page.getByRole("button", { name: "返回", exact: true }).click();
  await expect(card).toBeFocused({ timeout: 1200 });
  await page.getByRole("button", { name: "稍后再说" }).click();
  await expect(page.getByText("让提示更适合你")).toHaveCount(0);
  await expect(card).toBeFocused({ timeout: 1200 });
});

test("review sheets return to their source with keyboard focus", async ({
  page,
}) => {
  await install(page, true);
  for (const [name, link] of [
    ["学习记录", "核对表达习惯"],
    ["长期记忆", "管理表达习惯"],
  ]) {
    const root = page.getByRole("button", { name, exact: true });
    await root.click();
    const source = page.getByRole("button", { name: link, exact: true });
    await source.click();
    const target = page.getByRole("dialog", { name: "表达习惯", exact: true });
    await expect(target).toBeVisible();
    await expect(
      target.getByRole("button", { name: "返回", exact: true }),
    ).toBeFocused({ timeout: 1200 });
    await page.keyboard.press("Escape");
    await expect(source).toBeFocused({ timeout: 1200 });
    await page.keyboard.press("Escape");
    await expect(root).toBeFocused({ timeout: 1200 });
  }
});
