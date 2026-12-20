"""Build offline emoji themes: uv run --with pillow==12.1.1 shared/emoji_images.py."""

import hashlib
import io
from pathlib import Path
import tarfile
from urllib.request import urlopen
import zipfile

from PIL import Image

URL = "https://registry.npmjs.org/emoji-datasource-{0}/-/emoji-datasource-{0}-16.0.0.tgz"
SHA256 = {
    "google": "fb5fd131b362aab7a55542d2a147a79708cce0a8b1c1bbacd470172708b5c438",
    "twitter": "f64a530c63bca463bd8317fdc4615ce63a53a0c65018e4ce2d848aaba7a28877",
}


def build(theme, data):
    if hashlib.sha256(data).hexdigest() != SHA256[theme]:
        raise ValueError(f"Unexpected emoji-datasource-{theme} archive")
    directory = Path(__file__).parent
    codes = {line.split("\t")[1] for line in (directory / "emoji/zulip-emoji.tsv").read_text().splitlines()}
    output = io.BytesIO()
    with tarfile.open(fileobj=io.BytesIO(data), mode="r:gz") as source, zipfile.ZipFile(output, "w") as archive:
        for item in source:
            if not item.name.startswith(f"package/img/{theme}/64/") or not item.name.endswith(".png"):
                continue
            code = Path(item.name).stem.replace("-fe0f", "")
            if code not in codes:
                continue
            codes.remove(code)
            image = Image.open(source.extractfile(item)).convert("RGBA")
            buffer = io.BytesIO()
            image.save(buffer, "WEBP", lossless=True)
            archive.writestr(zipfile.ZipInfo(code + ".webp"), buffer.getvalue())
        if codes:
            raise ValueError(f"Missing images for {codes}")
    (directory / f"emoji-{theme}.zip").write_bytes(output.getvalue())


if __name__ == "__main__":
    for theme in SHA256:
        with urlopen(URL.format(theme), timeout=60) as response:
            build(theme, response.read())
