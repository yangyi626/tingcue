import type { Localize } from "./profile";

// Some Android WebViews expose a CheckBox node with checked=false even after
// selection. Keep native semantics and include the live state in its name.
export function PersonalCheck({
  l,
  label,
  name = label,
  className = "meCheck",
  checked,
  disabled,
  change,
}: {
  l: Localize;
  label: string;
  name?: string;
  className?: string;
  checked: boolean;
  disabled?: boolean;
  change: (checked: boolean) => void;
}) {
  return (
    <label className={className}>
      <input
        type="checkbox"
        aria-label={
          name +
          (checked ? l("，已勾选", ", checked") : l("，未勾选", ", unchecked"))
        }
        checked={checked}
        disabled={disabled}
        onChange={(e) => change(e.currentTarget.checked)}
      />
      <span>{label}</span>
    </label>
  );
}
