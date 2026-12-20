"""Build the offline code-tag list with `uv run --with pygments==2.21.0 shared/code_languages.py`."""

from importlib.metadata import distribution
from pathlib import Path
import re

from pygments.lexers import get_all_lexers


ROOT = Path(__file__).resolve().parent
PYGMENTS = distribution("pygments")
if PYGMENTS.version != "2.21.0":
    raise SystemExit("Use pygments==2.21.0 to regenerate the language catalog")

# Zulip's fenced_code.py accepts PLAYGROUND_LANGUAGE_REGEX, with special
# behavior for these non-code tags. Keep the first usable alias as default.
RESERVED = {"latex", "math", "quote", "spoiler"}
rows = []
for name, aliases, *_ in get_all_lexers(plugins=False):
    tags = [s for s in aliases if s not in RESERVED and re.fullmatch(r"[a-z0-9_+#./-]+", s)]
    if tags:
        rows.append("\t".join([name, *tags]))

target = ROOT / "code"
target.mkdir(exist_ok=True)
(target / "pygments.tsv").write_text("\n".join(sorted(rows, key=str.casefold)) + "\n", encoding="utf-8")
license_path = next(p for p in PYGMENTS.files if str(p).endswith(".dist-info/licenses/LICENSE"))
licenses = ROOT.parent / "android/app/src/main/assets/licenses"
(licenses / "Pygments-LICENSE.txt").write_bytes(PYGMENTS.locate_file(license_path).read_bytes())
print(f"{len(rows)} languages, {sum(row.count(chr(9)) for row in rows)} tags")
