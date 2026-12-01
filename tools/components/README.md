# Optional components

```sh
python3 tools/components/components.py list
python3 tools/components/components.py check
python3 tools/components/components.py remove ID [ID...]   # edits the tree in place
```

Removal deletes the component's own files and its definition, applies its markers in shared
files, reruns any generators it names, then fails if any of its trace patterns still match.
The same input always produces the same output, so a published reduced source can be
compared with the commit it came from.

## Definition

| Field | Meaning |
|---|---|
| `id` | Same as the file name; lowercase letters, digits and hyphens. |
| `paths` | Files or directories owned only by the component (globs allowed). Each must exist. |
| `drop_empty_sections` | Markdown files whose `## ` sections are removed when they become empty. |
| `regenerate` | `[script, args...]` run with Python from the root after removal, for generated files. |
| `traces` | Case-insensitive regular expressions that must not match any text file afterwards. |

## Markers in shared files

Markers are whole lines (or a trailing comment for `line`) in the file's own comment syntax:

| Marker | Effect when the component is removed |
|---|---|
| `component:ID:begin` … `component:ID:end` | The lines from begin to end are removed. |
| `… // component:ID:line` | This one line is removed. In Markdown use a trailing `<!-- component:ID:line -->`. |
| `component:ID:else-begin` … `component:ID:else-end` | The lines between are kept and the two marker lines removed. |

An else block holds the text that applies only without the component. Keep it inside a
comment in the full source, so the full build is unaffected:

```xml
<!-- component:ID:else-begin
<uses-permission android:name="android.permission.EXAMPLE" tools:node="remove" />
component:ID:else-end -->
```

Rules:

- Shared code must compile and its tests must pass both with and without the component.
  Keep hooks small: a menu entry, a host call, an allowlist entry.
- When a component changes an existing line, mark the new line as a block and keep the
  previous wording in an else block, so the reduced source is the original text.
- Run `components.py check` after editing markers, and try `remove` on a scratch copy.
- `tools/publication/render_privacy.py` ignores HTML comments, so markers in `PRIVACY.md`
  never reach the published policy.
