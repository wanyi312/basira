import { useEffect, useRef } from 'react';

/** 用 Canvas 生成平铺的半透明水印图片。 */
export function watermarkImage(text: string, dpr = 1): string {
  const w = 320;
  const h = 200;
  const c = document.createElement('canvas');
  c.width = w * dpr;
  c.height = h * dpr;
  const ctx = c.getContext('2d');
  if (!ctx) return '';
  ctx.scale(dpr, dpr);
  ctx.translate(w / 2, h / 2);
  ctx.rotate((-20 * Math.PI) / 180);
  ctx.font = '14px sans-serif';
  ctx.fillStyle = getComputedStyle(document.documentElement).getPropertyValue('--basira-watermark').trim() || 'rgba(0,0,0,0.09)';
  ctx.textAlign = 'center';
  ctx.fillText(text, 0, 0);
  return c.toDataURL('image/png');
}

const STYLE =
  'position:fixed;inset:0;pointer-events:none;z-index:2147483000;background-repeat:repeat;background-size:320px 200px;';

/**
 * 页面水印（5.4）：“姓名 · 工号 · 时间”，叠加在整页上；水印节点被删除或修改时自动恢复。
 * 只用于截屏外传后追溯，无法防止有意去除。
 */
export function Watermark({ text, enabled }: { text: string; enabled: boolean }) {
  const host = useRef<HTMLDivElement | null>(null);

  useEffect(() => {
    if (!enabled) return;
    const img = watermarkImage(text, window.devicePixelRatio || 1);
    const style = `${STYLE}background-image:url(${img});`;
    let node: HTMLDivElement | null = null;
    const mount = () => {
      node?.remove();
      node = document.createElement('div');
      node.setAttribute('data-basira-watermark', '');
      node.setAttribute('aria-hidden', 'true');
      node.setAttribute('style', style);
      document.body.appendChild(node);
      host.current = node;
    };
    mount();
    const obs = new MutationObserver(() => {
      if (!node || !document.body.contains(node) || node.getAttribute('style') !== style) {
        obs.disconnect();
        mount();
        obs.observe(document.body, { childList: true, subtree: true, attributes: true, attributeFilter: ['style', 'class', 'hidden'] });
      }
    });
    obs.observe(document.body, { childList: true, subtree: true, attributes: true, attributeFilter: ['style', 'class', 'hidden'] });
    return () => {
      obs.disconnect();
      node?.remove();
      host.current = null;
    };
  }, [text, enabled]);

  return null;
}
