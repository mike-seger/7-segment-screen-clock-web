python3 - <<'PY'
from pathlib import Path
import subprocess

excluded_parts = {
    ".git", ".gradle", ".idea", "node_modules",
    "build", "dist", ".next", "coverage",
}

excluded_suffixes = {
    ".png", ".jpg", ".jpeg", ".gif", ".webp", ".ico",
    ".pdf", ".zip", ".gz", ".jar", ".aar", ".so",
    ".woff", ".woff2", ".ttf", ".keystore", ".jks",
}

files = subprocess.check_output(
    ["git", "ls-files", "-z"]
).decode(errors="surrogateescape").split("\0")

total_bytes = 0
total_lines = 0
count = 0

for name in files:
    if not name:
        continue

    path = Path(name)

    if any(part in excluded_parts for part in path.parts):
        continue
    if path.suffix.lower() in excluded_suffixes:
        continue

    try:
        data = path.read_bytes()
    except OSError:
        continue

    if b"\0" in data[:8192]:
        continue

    total_bytes += len(data)
    total_lines += data.count(b"\n")
    count += 1

print(f"Text files:       {count:,}")
print(f"Lines:            {total_lines:,}")
print(f"Bytes:            {total_bytes:,}")
print(f"Estimated tokens: {total_bytes / 3.5:,.0f}")
PY
