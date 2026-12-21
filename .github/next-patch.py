"""Prepare the next patch in a candidate checkout. Never modify published tags."""
import re
import subprocess
import sys
from pathlib import Path


def replace_one(text, pattern, value):
    result, count = re.subn(pattern, lambda match: match[1] + value, text)
    if count != 1:
        raise ValueError(f"Expected one match for {pattern!r}, got {count}")
    return result


def bump(build, readme, latest, core):
    match = re.fullmatch(r"v(\d+\.\d+\.)(\d+)", latest)
    if not match:
        raise ValueError("Expected vX.Y.Z")
    version = match[1] + str(int(match[2]) + 1)
    old = re.escape(latest[1:])
    build = replace_one(build, rf'(?m)^( +versionName = "){old}(?="$)', version)
    code, = re.findall(r"(?m)^ +versionCode = (\d+)$", build)
    build = replace_one(build, r"(?m)^( +versionCode = )\d+$", str(int(code) + 1))
    readme = re.sub(rf"(?m)^(当前项目版本：\*\*){old}(?=\*\*)", lambda m: m[1] + version, readme)
    readme = re.sub(rf"(?m)^(git checkout v){old}$", lambda m: m[1] + version, readme)
    readme = re.sub(r"(子模块固定于 `)[0-9a-f]{40}(?=`)", lambda m: m[1] + core, readme)
    return build, readme, "v" + version


if __name__ == "__main__":
    build_path, readme_path = Path("build.gradle.kts"), Path("README.md")
    core = subprocess.check_output(["git", "rev-parse", ":core/src/foss/golang/clash"], text=True).strip()
    build, readme, tag = bump(build_path.read_text(), readme_path.read_text(), sys.argv[1], core)
    build_path.write_text(build)
    readme_path.write_text(readme)
    print(tag)
