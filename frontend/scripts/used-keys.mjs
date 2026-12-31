// 列出代码中静态使用的文案键（按命名空间）。动态键（模板字符串）不在其中，需要另外核对。
import { readFileSync, readdirSync, statSync } from 'node:fs';
import { join } from 'node:path';

const roots = process.argv.slice(2);
const files = [];
const walk = (d) => {
  for (const f of readdirSync(d)) {
    const p = join(d, f);
    if (statSync(p).isDirectory()) { if (f !== 'node_modules') walk(p); }
    else if (/\.tsx?$/.test(f) && !/\.test\./.test(f)) files.push(p);
  }
};
roots.forEach(walk);
const out = {};
for (const f of files) {
  const s = readFileSync(f, 'utf8');
  const ns = (/useTranslation\('([a-z]+)'\)/.exec(s) ?? [])[1] ?? 'common';
  for (const m of s.matchAll(/\bt\(\s*'([^'`$]+)'/g)) {
    let key = m[1];
    let n = ns;
    const i = key.indexOf(':');
    if (i > 0 && /^[a-z]+$/.test(key.slice(0, i))) { n = key.slice(0, i); key = key.slice(i + 1); }
    (out[n] ??= new Set()).add(key);
  }
  // 菜单文案键 'wb:menu.x'
  for (const m of s.matchAll(/label: '([a-z]+):([^']+)'/g)) (out[m[1]] ??= new Set()).add(m[2]);
}
for (const [n, keys] of Object.entries(out)) console.log(`## ${n}\n${[...keys].sort().join('\n')}`);
