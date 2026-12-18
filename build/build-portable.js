const fs = require('fs');
const path = require('path');
const crypto = require('crypto');
const { spawnSync } = require('child_process');

const projectRoot = path.resolve(__dirname, '..');
const templatePath = path.join(
  projectRoot,
  'node_modules',
  'app-builder-lib',
  'templates',
  'nsis',
  'portable.nsi'
);
const backupPath = `${templatePath}.phonescreen-original`;
const customTemplatePath = path.join(__dirname, 'portable-cache.nsi');
const builtExe = path.join(projectRoot, 'dist', '手机同屏-绿色版.exe');
const releaseExe = path.join(projectRoot, '发布包', '手机同屏-电脑端-绿色版.exe');

const sourceFiles = [
  'package.json',
  'main.js',
  'preload.js',
  'mirror-server.js',
  'renderer/index.html',
  'renderer/style.css',
  'renderer/renderer.js',
  'renderer/mirror.html',
  'renderer/mirror.css',
  'renderer/mirror.js',
  'build/phone-screen-loading.ps1',
  'build/launch-loading.vbs',
  'build/portable-cache.nsi',
  'build/icon.ico'
];

function computeCacheId() {
  const hash = crypto.createHash('sha256');
  for (const relativePath of sourceFiles) {
    const fullPath = path.join(projectRoot, relativePath);
    hash.update(relativePath);
    hash.update('\n');
    if (fs.existsSync(fullPath)) hash.update(fs.readFileSync(fullPath));
    hash.update('\n');
  }
  const version = JSON.parse(fs.readFileSync(path.join(projectRoot, 'package.json'), 'utf8')).version;
  return `phone-screen-mirror-${version}-${hash.digest('hex').slice(0, 12)}`;
}

function patchPortableTemplate(cacheId) {
  if (!fs.existsSync(templatePath)) {
    throw new Error(`找不到 electron-builder 的 portable.nsi 模板：${templatePath}`);
  }
  if (!fs.existsSync(backupPath)) {
    fs.copyFileSync(templatePath, backupPath);
  }
  const custom = fs.readFileSync(customTemplatePath, 'utf8');
  if (!custom.includes('{{CACHE_ID}}')) {
    throw new Error('portable-cache.nsi 缺少 {{CACHE_ID}} 占位符');
  }
  fs.writeFileSync(templatePath, custom.replace('{{CACHE_ID}}', cacheId), 'utf8');
}

function restorePortableTemplate() {
  if (fs.existsSync(backupPath)) {
    fs.copyFileSync(backupPath, templatePath);
    fs.unlinkSync(backupPath);
  }
}

function runBuilder() {
  const env = { ...process.env };
  delete env.ELECTRON_RUN_AS_NODE;
  env.ELECTRON_MIRROR = env.ELECTRON_MIRROR || 'https://npmmirror.com/mirrors/electron/';
  env.ELECTRON_BUILDER_BINARIES_URL =
    env.ELECTRON_BUILDER_BINARIES_URL ||
    'https://npmmirror.com/mirrors/electron-builder-binaries/';

  const builder = process.platform === 'win32'
    ? path.join(projectRoot, 'node_modules', '.bin', 'electron-builder.cmd')
    : path.join(projectRoot, 'node_modules', '.bin', 'electron-builder');
  const args = ['--win', 'portable', '--x64', '--publish', 'never'];

  const result = spawnSync(builder, args, {
    cwd: projectRoot,
    env,
    stdio: 'inherit',
    shell: process.platform === 'win32'
  });

  if (result.error) throw result.error;
  if (result.status !== 0) {
    throw new Error(`electron-builder 退出码 ${result.status}`);
  }
}

function copyToRelease() {
  if (!fs.existsSync(builtExe)) {
    throw new Error(`未找到打包结果：${builtExe}`);
  }
  fs.mkdirSync(path.dirname(releaseExe), { recursive: true });
  fs.copyFileSync(builtExe, releaseExe);
}

function main() {
  const cacheId = computeCacheId();
  console.log(`[手机同屏] 缓存标识：${cacheId}`);

  patchPortableTemplate(cacheId);
  try {
    runBuilder();
    copyToRelease();
  } finally {
    restorePortableTemplate();
  }
  console.log(`[手机同屏] 绿色版已更新：${releaseExe}`);
}

try {
  main();
} catch (error) {
  console.error('[手机同屏] 打包失败：', error && error.message ? error.message : error);
  process.exitCode = 1;
}
