# -*- coding: utf-8 -*-
import io, sys

path = "/home/qianxue/To-Do-List/windows/src/components/SettingsOverlay.svelte"
with io.open(path, encoding="utf-8") as f:
    lines = f.read().split("\n")

start = None
end = None
for i, ln in enumerate(lines):
    if ln == "      {#if active === 'appearance'}":
        start = i
    if start is not None and ln == "      {:else if active === 'tasks'}":
        end = i
        break
assert start is not None and end is not None, ("markers", start, end)
block = lines[start:end]
assert any("stickyOpacity" in b for b in block), "no stickyOpacity"
assert any("panel-desc" in b for b in block), "no panel-desc"
assert not any("AppearancePanel" in b for b in block), "already done"
new_block = [
    "      {#if active === 'appearance'}",
    "        <AppearancePanel bind:draft bind:sidebarDraft />",
]
lines = lines[:start] + new_block + lines[end:]

text = "\n".join(lines)

# 1) 加 import
anchor = "  import ShortcutsPanel from './settings/ShortcutsPanel.svelte';"
assert text.count(anchor) == 1, "import anchor"
if "import AppearancePanel" not in text:
    text = text.replace(anchor, anchor + "\n  import AppearancePanel from './settings/AppearancePanel.svelte';")

# 2) 删除面板专属 style 规则（.range-value + range 输入控件）
css_start = "  .range-value {"
css_end = "  input[type='range']::-webkit-slider-thumb {"
assert text.count(css_start) == 1, "range-value rule count"
assert text.count(css_end) == 1, "range thumb rule count"
lines = text.split("\n")
i0 = lines.index(css_start)
# 该块以 range thumb 规则结尾，找到它所在的 } 行
i1 = lines.index(css_end)
j = i1 + 1
while j < len(lines) and lines[j] != "  }":
    j += 1
assert j < len(lines), "no closing brace"
assert any("touch-action" not in l for l in lines[i0:j + 1])
del lines[i0:j + 2]  # 连同块后的空行一起删
text = "\n".join(lines)

with io.open(path, "w", encoding="utf-8") as f:
    f.write(text)
print("OK")
