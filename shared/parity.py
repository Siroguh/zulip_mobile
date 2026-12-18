"""Compare reviewed Android coverage with Zulip's public API and help index (requires PyYAML)."""

import argparse
import json
from pathlib import Path
import re
from urllib.request import urlopen

import yaml

REVISION = "08237228caa8ec016a83f53c13f1db2d89790402"
SPEC = f"https://raw.githubusercontent.com/zulip/zulip/{REVISION}/zerver/openapi/zulip.yaml"
HELP = "https://zulip.com/help/"


def read(path, url):
    if path:
        return Path(path).read_text()
    with urlopen(url, timeout=30) as response:
        return response.read().decode()


def report(kind, inventory, reviewed, show_missing):
    statuses = reviewed[kind]
    if set(statuses['partial']) & set(statuses['covered']):
        raise ValueError(f"Overlap in {kind} coverage")
    known = set(statuses['partial'] + statuses['covered'])
    if known - inventory:
        raise ValueError(f"Unknown {kind} entries: {sorted(known - inventory)}")
    missing = sorted(inventory - known)
    print(f"{kind}: {len(inventory)} indexed; {len(statuses['covered'])} covered, "
          f"{len(statuses['partial'])} partial, {len(missing)} unreviewed")
    if show_missing:
        for key in missing:
            print(f"  {key}")


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--spec', help='Local zulip.yaml instead of the pinned upstream specification')
    parser.add_argument('--help-index', help='Local copy of the Zulip help center HTML')
    parser.add_argument('--missing', action='store_true')
    args = parser.parse_args()
    reviewed = json.loads(Path(__file__).with_name('android-coverage.json').read_text())
    paths = yaml.safe_load(read(args.spec, SPEC))['paths']
    operations = {op['operationId'] for path in paths.values() for op in path.values()
                  if isinstance(op, dict) and 'operationId' in op}
    # Documentation pseudo-paths and the callback sent *by* Zulip are not client requests.
    operations -= {'rest-error-handling', 'zulip-outgoing-webhooks'}
    articles = set(re.findall(r'href="/help/([a-z0-9-]+)"', read(args.help_index, HELP)))
    report('api', operations, reviewed, args.missing)
    report('help', articles, reviewed, args.missing)
