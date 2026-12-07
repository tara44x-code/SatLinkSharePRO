"""Builds update.json for the in-app updater: versions, file names, sizes and SHA-256.
The workflow then signs it with the private key from the SATLINK_UPDATE_KEY secret."""
import hashlib, json, re, sys
from pathlib import Path

dist = Path(sys.argv[1]); tag = sys.argv[2]
gradle = Path("Android/app/build.gradle").read_text(encoding="utf-8")
code = int(re.search(r"versionCode\s+(\d+)", gradle).group(1))
name = re.search(r"versionName\s+'([^']+)'", gradle).group(1)
pc_version = re.search(r'APP_VERSION = "([^"]+)"', Path("PC/satlink_share_pc.py").read_text(encoding="utf-8")).group(1)

def entry(file_name):
    p = dist / file_name
    if not p.exists(): return None
    return {"file": file_name, "size": p.stat().st_size, "sha256": hashlib.sha256(p.read_bytes()).hexdigest()}

manifest = {
    "tag": tag,
    "android": dict(version=name, code=code, **(entry("SatLink-Share-PRO.apk") or {})),
    "pc": {"version": pc_version, "x64": entry("SatLink-Share-PRO-PC-x64.exe"), "x32": entry("SatLink-Share-PRO-PC-x32.exe")},
}
(dist / "update.json").write_text(json.dumps(manifest, ensure_ascii=False, indent=1), encoding="utf-8")
print(json.dumps(manifest, indent=1))
