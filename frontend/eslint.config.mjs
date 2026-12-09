import js from "@eslint/js";
import tseslint from "typescript-eslint";
import hooks from "eslint-plugin-react-hooks";
function boundary(files, forbidden) {
  return {
    files: [files],
    rules: { "no-restricted-imports": ["error", { patterns: forbidden }] },
  };
}
export default tseslint.config(
  {
    files: ["src/**/*.{ts,tsx}"],
    extends: [js.configs.recommended, ...tseslint.configs.recommended],
    plugins: { "react-hooks": hooks },
    rules: {
      "react-hooks/rules-of-hooks": "error",
      "react-hooks/exhaustive-deps": "error",
    },
  },
  boundary("src/shared/**/*.{ts,tsx}", [
    "**/features/**",
    "**/entities/**",
    "**/app/**",
  ]),
  boundary("src/entities/**/*.{ts,tsx}", ["**/features/**", "**/app/**"]),
  boundary("src/features/session/**/*.{ts,tsx}", [
    "**/library/**",
    "**/app/**",
  ]),
  boundary("src/features/library/**/*.{ts,tsx}", [
    "**/session/**",
    "**/app/**",
  ]),
);
