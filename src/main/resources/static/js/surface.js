// The moving surface behind the main price: rows of dots in perspective, rising and falling like
// a price does. A custom element, so it starts when a page puts it in and stops when it's removed.
// The shape depends only on the clock, so a re-render picks it up where it was.

const COLS = 64;
const ROWS = 20;
const FRAME_MS = 1000 / 30;
const still = matchMedia('(prefers-reduced-motion: reduce)');

class DotWave extends HTMLElement {
  connectedCallback() {
    this.setAttribute('aria-hidden', 'true');
    this.canvas = document.createElement('canvas');
    this.replaceChildren(this.canvas);
    this.seen = true;
    this.resize = new ResizeObserver(() => { this.fit(); this.draw(performance.now()); });
    this.resize.observe(this);
    this.visible = new IntersectionObserver(([e]) => { this.seen = e.isIntersecting; this.run(); });
    this.visible.observe(this);
    this.onMotion = () => this.run();
    still.addEventListener('change', this.onMotion);
    this.fit();
    this.draw(performance.now());
    this.run();
  }

  disconnectedCallback() {
    cancelAnimationFrame(this.frame);
    this.frame = 0;
    this.resize.disconnect();
    this.visible.disconnect();
    still.removeEventListener('change', this.onMotion);
  }

  fit() {
    const ratio = Math.min(2, devicePixelRatio || 1);
    this.w = this.clientWidth;
    this.h = this.clientHeight;
    this.canvas.width = Math.round(this.w * ratio);
    this.canvas.height = Math.round(this.h * ratio);
    this.canvas.getContext('2d').setTransform(ratio, 0, 0, ratio, 0, 0);
  }

  run() {
    cancelAnimationFrame(this.frame);
    this.frame = 0;
    if (!this.isConnected || !this.seen || still.matches) return;
    let last = 0;
    const loop = now => {
      if (now - last >= FRAME_MS) { last = now; this.draw(now); }
      this.frame = requestAnimationFrame(loop);
    };
    this.frame = requestAnimationFrame(loop);
  }

  draw(now) {
    const { w, h } = this;
    if (!w || !h) return;
    const g = this.canvas.getContext('2d');
    const t = now / 1000;
    g.clearRect(0, 0, w, h);
    for (let r = 0; r < ROWS; r++) {
      const near = r / (ROWS - 1);              // 0 at the horizon, 1 at the front
      const depth = near * near;
      const spread = 1.05 + depth * 0.9;
      const base = h * (0.34 + depth * 0.6);
      const size = 0.8 + depth * 1.7;
      for (let c = 0; c < COLS; c++) {
        const u = c / (COLS - 1) - 0.5;
        const x = w * (0.5 + u * spread);
        if (x < -4 || x > w + 4) continue;
        const wave = Math.sin(u * 7 + t * 0.55 + r * 0.22) * 0.6 + Math.sin(u * 13 - t * 0.4 + r * 0.38) * 0.4;
        const y = base - wave * h * (0.07 + depth * 0.09);
        const lift = (wave + 1) / 2;            // crests are pinker and brighter
        g.fillStyle = `rgba(${Math.round(150 + lift * 95)},${Math.round(82 + lift * 84)},${Math.round(206 + lift * 4)},${(0.14 + near * 0.3 + lift * 0.42).toFixed(2)})`;
        g.fillRect(x - size / 2, y - size / 2, size, size);
      }
    }
  }
}

customElements.define('dot-wave', DotWave);
