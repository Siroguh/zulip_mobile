"""Rebuild the offline picker catalog. The app does not fetch these files at runtime."""

import ast
import hashlib
import json
from pathlib import Path
from urllib.request import urlopen

ZULIP = "https://raw.githubusercontent.com/zulip/zulip/08237228caa8ec016a83f53c13f1db2d89790402"
DATA = "https://cdn.jsdelivr.net/npm/emoji-datasource@16.0.0"


def source(url, checksum):
    with urlopen(url, timeout=30) as response:
        content = response.read()
    if hashlib.sha256(content).hexdigest() != checksum:
        raise ValueError(f"Unexpected content: {url}")
    return content.decode()


def main():
    module = ast.parse(source(f"{ZULIP}/tools/setup/emoji/emoji_names.py",
                              "336cdd243780b4cf02a10c299ff3d4bed7cb5b4d6078a8465410308cd2359c12"))
    names = ast.literal_eval(next(node.value for node in module.body if isinstance(node, ast.AnnAssign)
                                  and node.target.id == "EMOJI_NAME_MAPS"))
    data = json.loads(source(f"{DATA}/emoji.json",
                             "1d602e65be88772bf8cc368ce16b855d719eeddbafe128d471b80203f494d29f"))
    rows = []
    for item in sorted(data, key=lambda row: row["sort_order"]):
        # Zulip uses unqualified hex codes; use the qualified characters for native display.
        code = item["unified"].replace("-FE0F", "").lower()
        if not item["has_img_google"] or code not in names:
            continue
        glyph = "".join(chr(int(part, 16)) for part in item["unified"].split("-"))
        info = names.pop(code)
        rows.append("\t".join([item["category"].split()[0], code, glyph, info["canonical_name"], *info["aliases"]]))
    if names:
        raise ValueError(f"Missing codes: {list(names)}")
    directory = Path(__file__).parent / "emoji"
    directory.mkdir(exist_ok=True)
    (directory / "zulip-emoji.tsv").write_text("\n".join(rows) + "\n", encoding="utf-8")


if __name__ == "__main__":
    main()
