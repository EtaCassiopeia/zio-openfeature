"""Write a copy of a hunting config with some invariants disabled, for the "keep exploring the same config" step of
bug hunting: each violated invariant is commented out in turn, the others stay enabled.

Usage: python3 harness/derive_cfg.py spec/MC_hunt_x.cfg <suffix> <Invariant> [<Invariant> ...]
Writes spec/cont/MC_hunt_x.<suffix>.cfg and prints its path relative to spec/.
"""
import os
import re
import sys

src, suffix, drop = sys.argv[1], sys.argv[2], set(sys.argv[3:])
base = os.path.splitext(os.path.basename(src))[0]
spec_dir = os.path.normpath(os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "spec"))
out_dir = os.path.join(spec_dir, "cont")
os.makedirs(out_dir, exist_ok=True)
lines, seen = [], set()
for line in open(src):
    name = line.strip()
    if name in drop:
        lines.append(line.replace(name, f"\\* {name}  (disabled: its counterexample is recorded)", 1))
        seen.add(name)
    else:
        lines.append(line)
missing = drop - seen
if missing:
    sys.exit(f"not an enabled invariant of {src}: {sorted(missing)}")
dest = os.path.join(out_dir, f"{base}.{suffix}.cfg")
with open(dest, "w") as f:
    f.write(f"\\* Derived from {os.path.basename(src)} by harness/derive_cfg.py: {', '.join(sorted(drop))} disabled.\n")
    f.writelines(lines)
print(os.path.relpath(dest, spec_dir))
