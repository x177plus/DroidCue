#!/usr/bin/env node
/**
 * Publish a DroidCue release to the Gitee mirror (x177plus/DroidCue).
 *
 * Steps:
 *   1. Push a snapshot of HEAD's tree to Gitee's default branch (gitee-mirror -> master),
 *      never the development history. The release tag is re-created on that snapshot commit.
 *   2. Delete any existing Gitee release with the same tag (republish), create the new release,
 *      upload the APK attachment, then delete every other Gitee release (only the latest stays).
 *
 * Usage:
 *   node scripts/release-gitee.mjs --tag v0.0.4 --apk app/build/outputs/apk/release/app-release.apk
 *        [--notes "text" | --notes-file file] [--title "DroidCue v0.0.4"]
 *        [--remote gitee] [--repo x177plus/DroidCue] [--branch master]
 *        [--mirror-branch gitee-mirror] [--skip-push] [--env-file scripts/release.local.env]
 *
 * Token: GITEE_TOKEN from the environment, or KEY=VALUE lines in --env-file
 * (default scripts/release.local.env, gitignored). The token needs write access to the repo.
 *
 * The APK file's basename becomes the Gitee attachment name: it must match the GitHub
 * Release asset name (e.g. `DroidCue-vX.Y.Z-arm64.apk`), because the in-app updater derives the Gitee
 * mirror URL from the GitHub asset name.
 */
import fs from "node:fs";
import path from "node:path";
import crypto from "node:crypto";
import { execFileSync } from "node:child_process";
import { fileURLToPath } from "node:url";

const REPO_ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..");
const MAX_ATTACHMENT_BYTES = 100 * 1024 * 1024;
const AUTHOR_NAME = "x177plus";
const AUTHOR_EMAIL = "x177plus@users.noreply.github.com";

function die(message, hint) {
  console.error(`\n✗ ${message}`);
  if (hint) console.error(`  ${hint}`);
  process.exit(1);
}

function log(message) {
  console.log(message);
}

function parseArgs(argv) {
  const args = {};
  for (let i = 0; i < argv.length; i++) {
    const item = argv[i];
    if (!item.startsWith("--")) die(`未知参数：${item}`);
    const key = item.slice(2);
    if (key === "skip-push") {
      args.skipPush = true;
      continue;
    }
    const value = argv[i + 1];
    if (value === undefined || value.startsWith("--")) die(`参数 --${key} 缺少取值`);
    args[key] = value;
    i++;
  }
  return args;
}

function readGradleVersionName() {
  const gradle = fs.readFileSync(path.join(REPO_ROOT, "app", "build.gradle.kts"), "utf8");
  const match = gradle.match(/versionName\s*=\s*"([^"]+)"/);
  return match ? match[1] : null;
}

function loadToken(envFile) {
  if (process.env.GITEE_TOKEN && process.env.GITEE_TOKEN.trim()) {
    return process.env.GITEE_TOKEN.trim();
  }
  const file = path.resolve(REPO_ROOT, envFile);
  if (!fs.existsSync(file)) return null;
  for (const rawLine of fs.readFileSync(file, "utf8").split(/\r?\n/)) {
    const line = rawLine.trim();
    if (!line || line.startsWith("#")) continue;
    const normalized = line.startsWith("export ") ? line.slice(7).trim() : line;
    const eq = normalized.indexOf("=");
    if (eq <= 0) continue;
    const key = normalized.slice(0, eq).trim();
    if (key !== "GITEE_TOKEN") continue;
    let value = normalized.slice(eq + 1).trim();
    if (
      (value.startsWith('"') && value.endsWith('"')) ||
      (value.startsWith("'") && value.endsWith("'"))
    ) {
      value = value.slice(1, -1);
    }
    return value.trim() || null;
  }
  return null;
}

function gitOptional(args) {
  try {
    return execFileSync("git", args, {
      cwd: REPO_ROOT,
      encoding: "utf8",
      stdio: ["ignore", "pipe", "pipe"],
      env: {
        ...process.env,
        GIT_TERMINAL_PROMPT: "0",
      },
    }).trim();
  } catch {
    return null;
  }
}

function git(args, { inherit = false } = {}) {
  try {
    const out = execFileSync("git", args, {
      cwd: REPO_ROOT,
      encoding: "utf8",
      stdio: inherit ? ["ignore", "inherit", "inherit"] : ["ignore", "pipe", "pipe"],
      env: {
        ...process.env,
        GIT_TERMINAL_PROMPT: "0",
      },
    });
    return out ? out.trim() : "";
  } catch (error) {
    const stderr = error?.stderr ? `\n${String(error.stderr).trim()}` : "";
    die(`git ${args.join(" ")} 失败${stderr}`);
  }
}

function sha256File(file) {
  const hash = crypto.createHash("sha256");
  hash.update(fs.readFileSync(file));
  return hash.digest("hex");
}

function formatBytes(bytes) {
  return `${(bytes / 1024 / 1024).toFixed(2)} MiB (${bytes} bytes)`;
}

function pushMirrorSnapshot({ remote, branch, mirrorBranch, tag }) {
  const tree = git(["rev-parse", "HEAD:"]).trim();
  if (!/^[0-9a-f]{40}$/.test(tree)) die(`拿不到 HEAD 的树对象：${tree}`);

  const parent = gitOptional(["rev-parse", "--verify", `refs/heads/${mirrorBranch}`]);

  let snapshot = parent;
  if (parent) {
    const parentTree = git(["rev-parse", `${parent}^{tree}`]).trim();
    if (parentTree === tree) {
      log(`✓ 快照树未变化，沿用 ${mirrorBranch} @ ${parent.slice(0, 12)}`);
    } else {
      snapshot = null;
    }
  }
  if (!snapshot) {
    const commitArgs = ["-c", `user.name=${AUTHOR_NAME}`, "-c", `user.email=${AUTHOR_EMAIL}`, "commit-tree", tree];
    if (parent) commitArgs.push("-p", parent);
    commitArgs.push("-m", `DroidCue ${tag} snapshot`);
    snapshot = git(commitArgs).trim();
    if (!/^[0-9a-f]{40}$/.test(snapshot)) die(`快照提交创建失败：${snapshot}`);
    git(["branch", "-f", mirrorBranch, snapshot]);
    log(`✓ 已生成快照提交 ${snapshot.slice(0, 12)}（${mirrorBranch}）`);
  }

  git(["push", "--force", remote, `refs/heads/${mirrorBranch}:refs/heads/${branch}`], { inherit: true });
  log(`✓ 已推送 ${mirrorBranch} → ${remote}/${branch}`);

  const mirrorTag = `gitee-${tag}`;
  git(
    [
      "-c", `user.name=${AUTHOR_NAME}`,
      "-c", `user.email=${AUTHOR_EMAIL}`,
      "tag", "-f", "-a", mirrorTag, "-m", `DroidCue ${tag} (Gitee mirror)`, snapshot,
    ],
  );
  git(["push", "--force", remote, `refs/tags/${mirrorTag}:refs/tags/${tag}`], { inherit: true });
  log(`✓ 已推送镜像 tag ${tag} → ${remote}`);
  return snapshot;
}

function apiUrl(owner, repo, suffix) {
  return `https://gitee.com/api/v5/repos/${owner}/${repo}/${suffix}`;
}

async function readError(res) {
  try {
    const text = await res.text();
    return text.length > 300 ? `${text.slice(0, 300)}…` : text;
  } catch {
    return "";
  }
}

async function listReleases({ owner, repo, token }) {
  const all = [];
  for (let page = 1; page <= 20; page++) {
    const url = new URL(apiUrl(owner, repo, "releases"));
    url.searchParams.set("access_token", token);
    url.searchParams.set("per_page", "100");
    url.searchParams.set("page", String(page));
    const res = await fetch(url, { signal: AbortSignal.timeout(60_000) });
    if (res.status === 404) {
      die(
        `Gitee 仓库 ${owner}/${repo} 不存在，或当前 GITEE_TOKEN 无权访问`,
        `请先在 https://gitee.com/projects/new 创建公开空仓库 ${repo}，并让 GITEE_TOKEN 具备该仓库的写入权限。`,
      );
    }
    if (!res.ok) {
      die(`列出 Gitee Release 失败：HTTP ${res.status} ${await readError(res)}`);
    }
    const list = await res.json();
    if (!Array.isArray(list) || list.length === 0) break;
    all.push(...list);
    if (list.length < 100) break;
  }
  return all;
}

async function deleteRelease({ owner, repo, token, id, label }) {
  const url = new URL(apiUrl(owner, repo, `releases/${id}`));
  url.searchParams.set("access_token", token);
  const res = await fetch(url, { method: "DELETE", signal: AbortSignal.timeout(120_000) });
  if (res.status === 204 || res.status === 200 || res.status === 404) {
    log(`✓ 已删除 Gitee Release #${id}（${label}，连同附件）`);
    return;
  }
  console.warn(`⚠ 删除 Gitee Release #${id}（${label}）失败：HTTP ${res.status} ${await readError(res)}`);
}

async function main() {
  const args = parseArgs(process.argv.slice(2));
  const ownerRepo = args.repo || "x177plus/DroidCue";
  const [owner, repo] = ownerRepo.split("/");
  if (!owner || !repo) die(`--repo 需要 owner/repo 格式：${ownerRepo}`);
  const remote = args.remote || "gitee";
  const branch = args.branch || "master";
  const mirrorBranch = args["mirror-branch"] || "gitee-mirror";
  const envFile = args["env-file"] || "scripts/release.local.env";
  const token = loadToken(envFile);
  if (!token) {
    die(
      "缺少 GITEE_TOKEN",
      `请设置环境变量 GITEE_TOKEN，或在 ${envFile} 中写 GITEE_TOKEN=...（该文件已 gitignore）。`,
    );
  }

  const versionName = readGradleVersionName();
  const tag = args.tag || (versionName ? `v${versionName}` : null);
  if (!tag || !/^v\d+/.test(tag)) die(`tag 不合法：${tag ?? "(空)"}`, "使用 --tag vX.Y.Z");
  if (versionName && tag !== `v${versionName}`) {
    die(`tag ${tag} 与 app/build.gradle.kts 的 versionName=${versionName} 不一致`);
  }
  const apkPath = path.resolve(REPO_ROOT, args.apk || "app/build/outputs/apk/release/app-release.apk");
  if (!fs.existsSync(apkPath) || !fs.statSync(apkPath).isFile()) {
    die(`找不到 APK：${apkPath}`, "先构建 release APK，或用 --apk 指定路径。");
  }
  const apkSize = fs.statSync(apkPath).size;
  if (apkSize <= 0) die(`APK 为空：${apkPath}`);
  if (apkSize > MAX_ATTACHMENT_BYTES) {
    die(`APK ${formatBytes(apkSize)} 超过 Gitee 单附件 100 MB 上限`);
  }
  const apkName = path.basename(apkPath);
  const apkSha = sha256File(apkPath);
  const title = args.title || `DroidCue ${tag}`;
  const downloadUrl = `https://gitee.com/${owner}/${repo}/releases/download/${tag}/${apkName}`;
  let notes = "";
  if (args["notes-file"]) {
    notes = fs.readFileSync(path.resolve(REPO_ROOT, args["notes-file"]), "utf8").trim();
  } else if (args.notes) {
    notes = args.notes;
  }
  if (!notes) {
    notes = `DroidCue ${tag}（Gitee 镜像）\n\n- 安装包：\`${apkName}\`（${formatBytes(apkSize)}）\n- SHA-256：\`${apkSha}\`\n- 下载：${downloadUrl}\n`;
  }

  log(`发布目标：gitee.com/${owner}/${repo} · ${tag} · ${apkName} ${formatBytes(apkSize)}`);
  log(`SHA-256：${apkSha}`);

  if (!args.skipPush) {
    const remoteUrl = git(["remote", "get-url", remote], { inherit: false });
    log(`✓ git remote ${remote} = ${remoteUrl}`);
    pushMirrorSnapshot({ remote, branch, mirrorBranch, tag });
  } else {
    log("· 跳过 git 快照推送（--skip-push）");
  }

  const existing = await listReleases({ owner, repo, token });
  for (const rel of existing) {
    if (rel?.tag_name === tag) {
      await deleteRelease({ owner, repo, token, id: rel.id, label: `重建同 tag ${tag}` });
    }
  }

  log(`创建 Gitee Release ${tag}…`);
  const createRes = await fetch(apiUrl(owner, repo, "releases"), {
    method: "POST",
    headers: { "Content-Type": "application/x-www-form-urlencoded" },
    body: new URLSearchParams({
      access_token: token,
      tag_name: tag,
      name: title,
      body: notes,
      prerelease: "false",
      target_commitish: branch,
    }),
    signal: AbortSignal.timeout(120_000),
  });
  if (createRes.status !== 200 && createRes.status !== 201) {
    die(`创建 Gitee Release 失败：HTTP ${createRes.status} ${await readError(createRes)}`);
  }
  const release = await createRes.json();
  if (!release?.id) die(`Gitee 创建 Release 响应缺少 id：${JSON.stringify(release).slice(0, 300)}`);
  log(`✓ Release #${release.id} 已创建`);

  log(`上传附件 ${apkName}…`);
  const form = new FormData();
  form.append("access_token", token);
  form.append("file", new Blob([fs.readFileSync(apkPath)]), apkName);
  const uploadRes = await fetch(apiUrl(owner, repo, `releases/${release.id}/attach_files`), {
    method: "POST",
    body: form,
    signal: AbortSignal.timeout(30 * 60 * 1000),
  });
  if (uploadRes.status !== 200 && uploadRes.status !== 201) {
    die(
      `上传 Gitee 附件失败：HTTP ${uploadRes.status} ${await readError(uploadRes)}`,
      `Release #${release.id} 已创建但无附件；修复后用 --skip-push 和同 tag 重跑会先删除再重建。`,
    );
  }
  const uploaded = await uploadRes.json();
  log(`✓ 附件已上传：${uploaded?.browser_download_url || downloadUrl}`);

  // 清理旧版本：Gitee 只保留最新 Release。
  const after = await listReleases({ owner, repo, token });
  const old = after.filter((rel) => rel?.id && rel.id !== release.id);
  if (old.length === 0) {
    log("✓ Gitee 上只保留了本次 Release");
  } else {
    for (const rel of old) {
      await deleteRelease({
        owner,
        repo,
        token,
        id: rel.id,
        label: rel.tag_name || rel.name || String(rel.id),
      });
    }
  }

  log("\n完成：");
  log(`  Release：https://gitee.com/${owner}/${repo}/releases/tag/${tag}`);
  log(`  下载：${uploaded?.browser_download_url || downloadUrl}`);
  log(`  大小：${formatBytes(apkSize)}`);
  log(`  SHA-256：${apkSha}`);
}

main().catch((error) => {
  die(`发布失败：${error?.message || error}`);
});
