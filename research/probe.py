"""Run the isolated 26.4 codec experiment with a local Loom cache, JDK 25 and no downloads."""

import hashlib
import json
import os
from pathlib import Path
import subprocess
import tempfile
from zipfile import ZipFile


def matches(path, checksum):
    if not path.is_file():
        return False
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha1").hexdigest() == checksum


def main():
    cache = Path(os.environ.get("GRADLE_USER_HOME", Path.home() / ".gradle")) / "caches"
    game = cache / "fabric-loom" / "26.4"
    meta = json.loads((game / "mojang_minecraft_info.json").read_text(encoding="utf-8"))
    client = game / "minecraft-client.jar"
    expected = "4c2bf9e253762186ec9d85a4583ace96caa2a82e"
    if meta["id"] != "26.4" or meta["downloads"]["client"]["sha1"] != expected or not matches(client, expected):
        raise SystemExit("Expected the original Minecraft Java 26.4 client in the Loom cache")
    with ZipFile(client) as jar:
        version = json.loads(jar.read("version.json"))
    print(f"Minecraft {version['id']} / protocol {version['protocol_version']} / Java {version['java_version']}", flush=True)

    jars = [client]
    for lib in meta["libraries"]:
        if ":natives-" in lib["name"]:
            continue
        group, artifact, version, *_ = lib["name"].split(":")
        location = cache / "modules-2" / "files-2.1" / group / artifact / version
        info = lib["downloads"]["artifact"]
        candidates = location.glob("*/" + Path(info["path"]).name)
        jar = next((file for file in candidates if matches(file, info["sha1"])), None)
        if jar is None:
            raise SystemExit("Missing dependency or checksum mismatch in Gradle cache: " + lib["name"])
        jars.append(jar)

    source = Path(__file__).resolve().parent / "dev/mego/s2w/research/ChannelProbe.java"
    with tempfile.TemporaryDirectory(prefix="s2w-codecs-") as work:
        result = subprocess.run(
            ["java", "-Djava.awt.headless=true", "-Dio.netty.eventLoopThreads=2",
             "--class-path", os.pathsep.join(map(str, jars)), str(source)],
            cwd=work, timeout=90, check=False,
        )
    raise SystemExit(result.returncode)


if __name__ == "__main__":
    main()
