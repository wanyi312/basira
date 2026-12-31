// 构建前检查（《前端详细设计》4.1）：三种语言的键必须一致；代码中静态使用的键必须存在。
import { execFileSync } from 'node:child_process';
import { readFileSync, readdirSync } from 'node:fs';
import { join } from 'node:path';

const dir = new URL('../packages/i18n/src/locales/', import.meta.url).pathname;
const langs = readdirSync(dir);
const flat = (o, p = '') =>
  Object.entries(o).flatMap(([k, v]) => (v && typeof v === 'object' ? flat(v, `${p}${k}.`) : [`${p}${k}`]));
const keys = {};
for (const l of langs) {
  keys[l] = new Set();
  for (const f of readdirSync(join(dir, l))) {
    const ns = f.replace(/\.json$/, '');
    for (const k of flat(JSON.parse(readFileSync(join(dir, l, f), 'utf8')))) keys[l].add(`${ns}:${k}`);
  }
}
let bad = 0;
const base = 'zh-CN';
for (const l of langs) {
  for (const k of keys[base]) if (!keys[l].has(k)) { console.error(`[${l}] 缺少 ${k}`); bad++; }
  for (const k of keys[l]) if (!keys[base].has(k)) { console.error(`[${l}] 多余 ${k}（中文中没有）`); bad++; }
}
// 静态使用的键
const used = execFileSync('node', [new URL('./used-keys.mjs', import.meta.url).pathname, 'packages', 'apps'], {
  cwd: new URL('..', import.meta.url).pathname,
  encoding: 'utf8',
});
let ns = '';
for (const line of used.split('\n')) {
  if (line.startsWith('## ')) ns = line.slice(3);
  else if (line && !keys[base].has(`${ns}:${line}`)) {
    console.error(`代码使用了不存在的键 ${ns}:${line}`);
    bad++;
  }
}
if (bad) {
  console.error(`i18n 检查失败：${bad} 处`);
  process.exit(1);
}
console.log(`i18n 检查通过：${langs.join('、')} 各 ${keys[base].size} 个键`);
