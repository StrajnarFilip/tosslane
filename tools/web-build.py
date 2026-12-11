#!/usr/bin/env python3
"""Create a versioned, integrity-checked list for the static Pages site."""
import hashlib
import json
from pathlib import Path

root = Path(__file__).resolve().parents[1] / "pwa"
assets = {p.relative_to(root).as_posix(): hashlib.sha256(p.read_bytes()).hexdigest()
          for p in sorted(root.rglob("*")) if p.is_file()
          and p.name not in ("sw.js", "assets.js", ".nojekyll")}
catalog = json.dumps(assets, indent=2, sort_keys=True)
version = hashlib.sha256(catalog.encode() + (root / "sw.js").read_bytes()).hexdigest()[:12]
(root / "assets.js").write_text(f'const VERSION="{version}", ASSETS={catalog}\n')
print(version)
