// 番人の構文解析の依存（ast/package.json・ast/package-lock.json）の版が、frontend/package-lock.json と同じかを確かめる。
// ビルドと同じ版のパーサーで読むため（frontend の更新に追従し忘れたら赤）。直し方: ast/package.json の版を frontend の
// lockfile の版に合わせ、`npm install --ignore-scripts --no-audit --no-fund --prefix docs/features/early_release/scripts/ast`
// で lockfile を作り直す。
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";

const here = path.dirname(fileURLToPath(import.meta.url));
const root = process.argv[2] ? path.resolve(process.argv[2]) : path.resolve(here, "../../../../..");
const PINNED = ["typescript", "@vue/compiler-sfc"];
const read = (rel) => JSON.parse(fs.readFileSync(path.join(root, rel), "utf8"));
const manifest = read("docs/features/early_release/scripts/ast/package.json");
const lock = read("docs/features/early_release/scripts/ast/package-lock.json");
const front = read("frontend/package-lock.json");
const errors = [];
const deps = Object.keys(manifest.dependencies ?? {}).sort();
if (JSON.stringify(deps) !== JSON.stringify([...PINNED].sort()) || Object.keys(manifest.devDependencies ?? {}).length) {
  errors.push(`ast/package.json の依存は ${PINNED.join("・")} だけにする（現在: ${deps.join("・") || "無し"}）`);
}
for (const name of PINNED) {
  const want = front.packages?.[`node_modules/${name}`]?.version;
  const spec = manifest.dependencies?.[name];
  const got = lock.packages?.[`node_modules/${name}`]?.version;
  if (!want) errors.push(`frontend/package-lock.json に ${name} が無い`);
  else if (spec !== want) errors.push(`ast/package.json の ${name} は ${want} に固定する（現在: ${spec}）`);
  else if (got !== want) errors.push(`ast/package-lock.json の ${name} が ${got}（frontend は ${want}）。lockfile を作り直す`);
  if (lock.packages?.[""]?.dependencies?.[name] !== spec) errors.push(`ast/package-lock.json が ast/package.json の ${name} と食い違う`);
}
if (errors.length) {
  for (const e of errors) console.error(`::error::${e}`);
  process.exit(1);
}
console.log(`OK: ${PINNED.map((n) => `${n}@${manifest.dependencies[n]}`).join("・")} は frontend/package-lock.json と同じ`);
