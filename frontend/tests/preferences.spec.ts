import { expect, test } from "@playwright/test";

test("a confirmed speaking preference can be read, edited and forgotten", async ({
  page,
}) => {
  let memory: string[] = [];
  await page.route("**/api/preferences", async (route) => {
    if (route.request().method() === "POST") {
      const { previous, text } = route.request().postDataJSON();
      memory = memory.filter((entry) => entry !== previous);
      if (text) memory.push(text);
    }
    await route.fulfill({ json: memory });
  });
  const open = async () => {
    await page.goto("/#session");
    await page.getByText("我的发言偏好", { exact: true }).click();
  };
  await open();
  const input = page.getByLabel("希望提示怎么说？");
  const save = page.getByRole("button", { name: "记住这个偏好" });
  await input.fill("喜欢短句");
  await save.click();
  await expect(page.getByText("喜欢短句", { exact: true })).toBeVisible();
  await page.reload();
  await page.getByText("我的发言偏好", { exact: true }).click();
  await page.getByRole("button", { name: "编辑", exact: true }).click();
  await expect(input).toHaveValue("喜欢短句");
  await input.fill("先回答问题");
  await save.click();
  await expect(page.getByText("先回答问题", { exact: true })).toBeVisible();
  await page.getByRole("button", { name: "忘记", exact: true }).click();
  await expect(page.getByText("已忘记这个偏好。")).toBeVisible();
  expect(memory).toEqual([]);
});
