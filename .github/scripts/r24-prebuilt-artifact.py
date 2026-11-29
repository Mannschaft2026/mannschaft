"""R24 専用の配布物と取得前容量証拠を組み立てる。"""

import hashlib
import json
import os
from pathlib import Path, PurePosixPath
import posixpath
import re
import stat
import subprocess
import sys
import tarfile
from zipfile import ZipFile


OUTER_MAX = 800_000_000
ZIP_OVERHEAD = 1 << 20
MANIFEST_MAX = 8 << 20
BLOCK_BYTES = 4096
METADATA_BYTES = 16 << 20
PLAYWRIGHT_PACKAGES = ("@playwright/test", "playwright", "playwright-core")
MAIN_CLASS = "org.springframework.boot.loader.launch.JarLauncher"
START_CLASS = "com.mannschaft.app.MannschaftApplication"
SCHEMA = "R24_PREBUILT_BE_FE_ARTIFACT_V1"
CAPACITY_MARKER = "R24_PREBUILT_CAPACITY_V1 "


def require(condition, message):
    if not condition:
        raise ValueError(message)


def canonical(value):
    return json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(",", ":")).encode()


def sha256(path):
    with path.open("rb") as handle:
        return hashlib.file_digest(handle, "sha256").hexdigest()


def git_records(source, path):
    data = subprocess.check_output(["git", "-C", str(source), "ls-tree", "-r", "-z", "HEAD", "--", path])
    records = {}
    for line in data.split(b"\0"):
        if line:
            header, name = line.split(b"\t", 1)
            mode, kind, blob = header.decode("ascii").split()
            if kind == "blob" and mode in {"100644", "100755"}:
                records[name.decode("utf-8")] = (int(mode, 8) & 0o777, blob)
    return records


def git_blob(data):
    return hashlib.sha1(f"blob {len(data)}\0".encode() + data).hexdigest()


def validate_source_pins(env):
    migration_count = env["EXPECTED_MIGRATION_COUNT"]
    flyway_version = env["FLYWAY_VERSION"]
    flyway_sha256 = env["FLYWAY_SHA256"]
    playwright_version = env["PLAYWRIGHT_VERSION"]
    require(re.fullmatch(r"[1-9][0-9]*", migration_count), "migration count pin が未束縛または不正です")
    require(re.fullmatch(r"[0-9]+\.[0-9]+\.[0-9]+", flyway_version), "Flyway version pin が未束縛または不正です")
    require(re.fullmatch(r"[a-f0-9]{64}", flyway_sha256), "Flyway SHA-256 pin が未束縛または不正です")
    require(re.fullmatch(r"[0-9]+\.[0-9]+\.[0-9]+", playwright_version), "Playwright version pin が未束縛または不正です")
    return int(migration_count), flyway_version, flyway_sha256, playwright_version


def verify_migration_inventory(migrations, expected_migration_count):
    require(len(migrations) == expected_migration_count and all(name.endswith(".sql") for name in migrations),
            "固定ソースの SQL ファイル集合が一致しません")


def verify_jar(source, jar, expected_migration_count, flyway_version, flyway_sha256):
    resources = "backend/src/main/resources/"
    migration_dir = resources + "db/migration/"
    migrations = git_records(source, migration_dir)
    verify_migration_inventory(migrations, expected_migration_count)
    expected = {"BOOT-INF/classes/" + name.removeprefix(resources): (name, blob)
                for name, (_, blob) in migrations.items()}
    config_name = "BOOT-INF/classes/application.yml"
    config_source = source / (resources + "application.yml")
    config = config_source.read_bytes()
    with ZipFile(jar) as archive:
        names = archive.namelist()
        sql = [name for name in names if name.startswith("BOOT-INF/classes/db/migration/")
               and not name.endswith("/")]
        require(len(sql) == len(expected) and set(sql) == expected.keys(), "JAR の SQL ファイル集合が一致しません")
        for entry, (name, blob) in expected.items():
            data = (source / name).read_bytes()
            require(git_blob(data) == blob and b"${" not in data
                    and archive.getinfo(entry).file_size == len(data) and archive.read(entry) == data,
                    "JAR の SQL が固定ソースと一致しません")
        require(names.count(config_name) == 1 and archive.getinfo(config_name).file_size == len(config)
                and archive.read(config_name) == config, "JAR の application.yml が一致しません")

        core = [name for name in names if name == f"BOOT-INF/lib/flyway-core-{flyway_version}.jar"]
        require(len(core) == 1, "JAR の Flyway Core が単一ではありません")
        with archive.open(core[0]) as handle:
            require(hashlib.file_digest(handle, "sha256").hexdigest() == flyway_sha256,
                    "JAR の Flyway Core が固定バイトと一致しません")

        boot_entries = (
            "META-INF/MANIFEST.MF", "BOOT-INF/classpath.idx", MAIN_CLASS.replace(".", "/") + ".class",
            "BOOT-INF/classes/" + START_CLASS.replace(".", "/") + ".class",
        )
        require(all(names.count(entry) == 1 for entry in boot_entries), "JAR の起動クラスパスが一致しません")
        manifest_lines = archive.read(boot_entries[0]).decode("utf-8").splitlines()
        classpath = archive.read(boot_entries[1]).decode("utf-8").splitlines()
        require(manifest_lines.count("Main-Class: " + MAIN_CLASS) == 1
                and manifest_lines.count("Start-Class: " + START_CLASS) == 1
                and classpath.count(f'- "{core[0]}"') == 1, "JAR の起動情報が一致しません")
    return {
        "filename": "application.jar", "size": jar.stat().st_size, "sha256": sha256(jar), "sqlCount": len(expected),
        "configSha256": hashlib.sha256(config).hexdigest(), "flywayCoreEntry": core[0],
        "flywayVersion": flyway_version, "flywayCoreSha256": flyway_sha256,
        "mainClass": MAIN_CLASS, "startClass": START_CLASS,
    }


def safe_relative(value):
    value.encode("utf-8", errors="strict")
    require(value and all(part not in {"", ".", ".."} for part in value.split("/"))
            and not any(char in "\\:" or ord(char) < 32 or ord(char) == 127 for char in value),
            "成果物の相対パスが不正です")


def link_target(path, root):
    raw = os.readlink(path)
    encoded = raw.encode("utf-8", errors="strict")
    require(raw and not raw.startswith("/") and all(part not in {"", "."} for part in raw.split("/"))
            and not any(char in "\\:" or ord(char) < 32 or ord(char) == 127 for char in raw),
            "成果物のリンク先が相対パスではありません")
    logical_path = path.relative_to(root).parent.as_posix()
    require(not posixpath.normpath(f"{logical_path}/{raw}").startswith(("../", "/"))
            and posixpath.normpath(f"{logical_path}/{raw}") != "..", "成果物のリンク先がルート外です")
    target = path.resolve(strict=True)
    require(target != root and target.is_relative_to(root)
            and not path.is_relative_to(target)
            and (target.is_file() or target.is_dir()), "成果物のリンク先がルート外または循環しています")
    return raw, encoded


def inspect_tree(root, prefix):
    require(stat.S_ISDIR(root.lstat().st_mode), "成果物ルートが通常ディレクトリではありません")

    def descend(path, name):
        safe_relative(name)
        info = path.lstat()
        mode = stat.S_IMODE(info.st_mode)
        require(mode <= 0o777, "成果物で特別なファイルモードを検出しました")
        row = {"path": name, "mode": mode, "size": 0, "sha256": None}
        if stat.S_ISDIR(info.st_mode):
            yield row | {"type": "directory"}, path
            for child in sorted(path.iterdir()):
                yield from descend(child, f"{name}/{child.name}")
        elif stat.S_ISREG(info.st_mode):
            yield row | {"type": "file", "size": info.st_size, "sha256": sha256(path)}, path
        elif stat.S_ISLNK(info.st_mode) and prefix == ".output":
            target, encoded = link_target(path, root)
            yield row | {"type": "symlink", "size": len(encoded), "linkTarget": target,
                         "sha256": hashlib.sha256(encoded).hexdigest()}, path
        else:
            raise ValueError("成果物で許可されていないファイル種別を検出しました")

    yield from descend(root, prefix)


def playwright_entries(frontend, playwright_version):
    lock = json.loads((frontend / "package-lock.json").read_text(encoding="utf-8"))["packages"]
    for directory in ("node_modules", "node_modules/@playwright"):
        require(stat.S_ISDIR((frontend / directory).lstat().st_mode),
                "Playwright の親が通常ディレクトリではありません")
        yield {"path": directory, "type": "directory", "mode": 0o755, "size": 0, "sha256": None}, None
    for package in PLAYWRIGHT_PACKAGES:
        relative = f"node_modules/{package}"
        root = frontend / relative
        require(stat.S_ISDIR(root.lstat().st_mode), "Playwright のパッケージルートが通常ディレクトリではありません")
        installed_file = root / "package.json"
        require(stat.S_ISREG(installed_file.lstat().st_mode), "Playwright の package.json が通常ファイルではありません")
        installed = json.loads(installed_file.read_text(encoding="utf-8"))
        required = {"@playwright/test": {"playwright": playwright_version},
                    "playwright": {"playwright-core": playwright_version}, "playwright-core": {}}[package]
        require(installed["name"] == package and installed["version"] == playwright_version
                and lock[relative]["version"] == playwright_version
                and installed.get("dependencies", {}) == required
                and not (root / ".local-browsers").exists(), "Playwright の固定依存が一致しません")
        yield from inspect_tree(root, relative)


def source_reference(source, tracked, row):
    local = "frontend/" + row["path"].removeprefix(".output/")
    if row["type"] != "file" or not row["path"].startswith(".output/public/") or local not in tracked:
        return None
    mode, blob = tracked[local]
    path = source / local
    if mode != row["mode"] or not stat.S_ISREG(path.lstat().st_mode) or path.resolve(strict=True) != path:
        return None
    if path.stat().st_size != row["size"]:
        return None
    data = path.read_bytes()
    if git_blob(data) == blob and hashlib.sha256(data).hexdigest() == row["sha256"]:
        return row | {"sourcePath": local, "sourceBlob": blob}
    return None


def write_tar(path, packed):
    with tarfile.open(path, "x:", format=tarfile.PAX_FORMAT) as output:
        for row, file_path in packed:
            item = tarfile.TarInfo(row["path"])
            item.mode = row["mode"]
            if row["type"] == "directory":
                item.type = tarfile.DIRTYPE
                output.addfile(item)
            elif row["type"] == "symlink":
                item.type = tarfile.SYMTYPE
                item.linkname = row["linkTarget"]
                output.addfile(item)
            else:
                item.size = row["size"]
                with file_path.open("rb") as content:
                    output.addfile(item, content)


def bundle_frontend(source, tar, jar_size, playwright_version):
    frontend = source / "frontend"
    output = frontend / ".output"
    tracked = git_records(source, "frontend/public")
    packed = []
    references = []
    for row, path in inspect_tree(output, ".output"):
        reference = source_reference(source, tracked, row)
        if reference is None:
            packed.append((row, path))
        else:
            references.append(reference)
    packed.extend(playwright_entries(frontend, playwright_version))
    packed.sort(key=lambda entry: entry[0]["path"])
    references.sort(key=lambda row: row["path"])
    rows = [row for row, _ in packed]
    names = {row["path"] for row in [*rows, *references]}
    require(len(names) == len(rows) + len(references) <= 32_000, "成果物のパス重複または件数超過です")
    generated_files = {row["path"] for row in rows if row["type"] == "file" and row["size"] > 0}
    require(".output/server/index.mjs" in generated_files
            and any(path.startswith(".output/public/_nuxt/") for path in generated_files),
            "Nuxt の server または生成 static がありません")
    totals = {
        "packedFiles": sum(row["type"] == "file" for row in rows),
        "packedDirectories": sum(row["type"] == "directory" for row in rows),
        "packedSymlinks": sum(row["type"] == "symlink" for row in rows),
        "packedFileBytes": sum(row["size"] for row in rows if row["type"] == "file"),
        "sourceRefBytes": sum(row["size"] for row in references),
    }
    require(totals["packedFileBytes"] + jar_size + ZIP_OVERHEAD <= OUTER_MAX, "展開元の成果物バイト上限を超えました")
    write_tar(tar, packed)
    tree = {"entries": rows, "sourceRefs": references}
    return tree | totals | {
        "filename": tar.name, "size": tar.stat().st_size, "sha256": sha256(tar),
        "treeSha256": hashlib.sha256(canonical(tree)).hexdigest(),
        "toolPackages": {package: playwright_version for package in PLAYWRIGHT_PACKAGES},
    }


def identity(env):
    return {
        "repository": env["GITHUB_REPOSITORY"], "repoId": int(env["GITHUB_REPOSITORY_ID"]),
        "workflowId": 284201274, "workflowPath": ".github/workflows/e2e-real-smoke.yml",
        "workflowRef": env["WORKFLOW_REF"], "toolingHead": env["WORKFLOW_SHA"],
        "sourceHead": env["SOURCE_SHA"], "sourceTree": env["SOURCE_TREE"],
        "resourcesTree": env["RESOURCES_TREE"], "migrationTree": env["MIGRATION_TREE"],
        "repairBlob": env["REPAIR_BLOB"], "wrapperSha256": env["WRAPPER_SHA256"],
        "intent": env["INTENT"], "nonce": env["INTENT"], "actor": env["GITHUB_ACTOR"],
        "actorId": int(env["GITHUB_ACTOR_ID"]), "runId": int(env["GITHUB_RUN_ID"]),
        "runAttempt": int(env["GITHUB_RUN_ATTEMPT"]), "runNumber": int(env["GITHUB_RUN_NUMBER"]),
        "jobKey": env["GITHUB_JOB"],
    }


def capacity(jar, frontend, manifest_limit):
    def round_bytes(size):
        return (size + BLOCK_BYTES - 1) // BLOCK_BYTES * BLOCK_BYTES

    # 配布物を持つ領域の上界。sourceRefs の実体は managed source 側の予算に含む。
    rows = frontend["entries"]
    data = sum(BLOCK_BYTES if row["type"] == "directory" else round_bytes(row["size"]) for row in rows)
    allocation = data + round_bytes(jar["size"]) + round_bytes(manifest_limit)
    allocation += (len(rows) + 3) * BLOCK_BYTES + METADATA_BYTES
    return {"blockBytes": BLOCK_BYTES, "allocatedUpperBytes": allocation,
            "zipUpperBytes": jar["size"] + frontend["size"] + manifest_limit + ZIP_OVERHEAD}


def package(source, runner_temp, env):
    migration_count, flyway_version, flyway_sha256, playwright_version = validate_source_pins(env)
    artifact = runner_temp / "r24-prebuilt-artifact"
    jars = sorted((source / "backend/build/libs").glob("*.jar"))
    require(len(jars) == 1 and stat.S_ISREG(jars[0].lstat().st_mode)
            and 0 < jars[0].stat().st_size <= 640_000_000, "単一の有効な JAR が見つかりません")
    jar = verify_jar(source, jars[0], migration_count, flyway_version, flyway_sha256)
    artifact.mkdir()
    frontend = bundle_frontend(source, artifact / "frontend-output.tar", jar["size"], playwright_version)
    settings = {name: env[name] for name in (
        "NUXT_PUBLIC_API_BASE", "NUXT_INTERNAL_API_BASE", "NUXT_PUBLIC_CSP_REPORT_URI", "NUXT_API_PROXY",
    )}
    manifest = identity(env) | {
        "schema": SCHEMA, "buildMode": "github-actions",
        "runnerEnvironment": env["RUNNER_ENVIRONMENT"], "runnerOs": env["RUNNER_OS"], "runnerArch": env["RUNNER_ARCH"],
        "runnerImage": env["ImageOS"], "runnerImageVersion": env["ImageVersion"],
        "javaVersion": (runner_temp / "r24-java-version").read_text(encoding="utf-8").strip(),
        "gradleVersion": (runner_temp / "r24-gradle-version").read_text(encoding="utf-8").strip(),
        "node": json.loads((runner_temp / "r24-node.json").read_text(encoding="utf-8")),
        "npmVersion": (runner_temp / "r24-npm-version").read_text(encoding="utf-8").strip(),
        "packageSha256": sha256(source / "frontend/package.json"),
        "lockSha256": sha256(source / "frontend/package-lock.json"),
        "nuxtConfigSha256": sha256(source / "frontend/nuxt.config.ts"),
        "runnerBuildSettings": settings, "runnerBuildSettingsSha256": hashlib.sha256(canonical(settings)).hexdigest(),
        "jar": jar, "frontend": frontend, "capacity": capacity(jar, frontend, MANIFEST_MAX),
    }
    payload = canonical(manifest) + b"\n"
    require(len(payload) <= MANIFEST_MAX and manifest["capacity"]["zipUpperBytes"] <= OUTER_MAX,
            "外側 ZIP の保守上界が成果物予算を超えています")
    jars[0].rename(artifact / jar["filename"])
    with (artifact / "manifest.json").open("xb") as output:
        output.write(payload)


def publish_capacity(runner_temp, env):
    path = runner_temp / "r24-prebuilt-artifact/manifest.json"
    manifest = json.loads(path.read_text(encoding="utf-8"))
    match = identity(env)
    require(manifest["schema"] == SCHEMA and all(manifest[key] == value for key, value in match.items()),
            "容量集計と manifest の実行同一性が一致しません")
    artifact_id = env["ARTIFACT_ID"]
    artifact_digest = env["ARTIFACT_DIGEST"].removeprefix("sha256:")
    require(re.fullmatch(r"[1-9][0-9]*", artifact_id) and re.fullmatch(r"[a-f0-9]{64}", artifact_digest),
            "公開成果物の ID または digest が不正です")
    frontend = manifest["frontend"]
    totals = {key: frontend[key] for key in ("size", "sha256", "treeSha256", "packedFiles",
              "packedDirectories", "packedSymlinks", "packedFileBytes", "sourceRefBytes")}
    totals["sourceRefs"] = len(frontend["sourceRefs"])
    summary = match | {
        "artifactId": int(artifact_id), "artifactDigest": artifact_digest, "manifestSha256": sha256(path),
        "manifestSize": path.stat().st_size, "jar": manifest["jar"], "frontend": totals, "capacity": manifest["capacity"],
    }
    line = CAPACITY_MARKER + canonical(summary).decode()
    print(line)
    with Path(env["GITHUB_STEP_SUMMARY"]).open("a", encoding="utf-8") as output:
        output.write(f"```text\n{line}\n```\n")


if __name__ == "__main__":
    try:
        if sys.argv[1:] == ["package"]:
            package(Path.cwd(), Path(os.environ["RUNNER_TEMP"]), os.environ)
        elif sys.argv[1:] == ["summary"]:
            publish_capacity(Path(os.environ["RUNNER_TEMP"]), os.environ)
        else:
            raise ValueError("R24 の操作が一致しません")
    except (OSError, RuntimeError, ValueError, KeyError) as error:
        sys.exit(f"R24 配布物を確定できません: {error}")
