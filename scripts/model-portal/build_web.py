"""Assemble the seven static assets for the portal in an empty output directory."""
from pathlib import Path
from hashlib import sha256

src = Path(__file__).resolve().parent / "web"
if any(Path.cwd().iterdir()):
    raise SystemExit("Use an empty output directory")
for name in ("credit.js", "credit.css", "external-keys.js", "external-keys.css",
             "start.html", "start.js", "start.css"):
    data = (src / name).read_bytes()
    if name.startswith("external-keys."):
        data += b"\n" + (src / ("referral" + Path(name).suffix)).read_bytes()
    Path(name).write_bytes(data)
    print(sha256(data).hexdigest(), name, sep="  ")
