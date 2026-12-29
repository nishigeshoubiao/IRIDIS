(function () {
  const $ = (id) => document.getElementById(id);

  // 关键坐标
  const BB = { x: 385, y: 420 };      // 五通（中轴）
  const CRANK = 26;                 // 曲柄长度
  const HIP_NEAR = { x: 372, y: 300 };
  const HIP_FAR = { x: 356, y: 302 };

  const wheelRear = $('wheelRear'), wheelFront = $('wheelFront');
  const legNear = $('legNearShape'), legFar = $('legFarShape');
  const pedalNear = $('pedalNear'), pedalFar = $('pedalFar');
  const armNear = $('crankArmNear'), armFar = $('crankArmFar');
  const rider = $('rider'), headG = $('head'), pouch = $('pouch'), pupil = $('pupil');

  // 背景元素
  const clouds = [...document.querySelectorAll('.cloud')];
  const tufts = [...document.querySelectorAll('.tuft')];
  const dashes = [...document.querySelectorAll('#roadDash rect')];
  const speedLines = [...document.querySelectorAll('.sl')];
  const trees = $('trees');

  // 两段腿 IK：髋 -> 膝 -> 脚
  function legPath(hip, foot) {
    const dx = foot.x - hip.x, dy = foot.y - hip.y;
    let d = Math.hypot(dx, dy);
    const L1 = 62, L2 = 62;                 // 大腿、小腿长度
    if (d > L1 + L2 - 0.5) d = L1 + L2 - 0.5;
    const a = Math.acos(Math.max(-1, Math.min(1, (L1 * L1 + d * d - L2 * L2) / (2 * L1 * d))));
    const base = Math.atan2(dy, dx);
    // 膝盖朝前上方弯曲
    const ka = base - a;
    const knee = { x: hip.x + Math.cos(ka) * L1, y: hip.y + Math.sin(ka) * L1 };
    return `M${hip.x.toFixed(1)},${hip.y.toFixed(1)} L${knee.x.toFixed(1)},${knee.y.toFixed(1)} L${foot.x.toFixed(1)},${foot.y.toFixed(1)}`;
  }

  const t0 = performance.now();
  let last = t0;
  let dist = 0;   // 累计滚动距离（像素）

  function frame(now) {
    const dt = Math.min((now - last) / 1000, 0.05);
    last = now;
    const t = (now - t0) / 1000;

    // —— 蹬踏相位：约每秒一圈半 ——
    const cadence = 2 * Math.PI * 1.45;
    const ph = t * cadence;

    // 近侧脚踏位置（绕中轴）
    const nearFoot = { x: BB.x + Math.cos(ph) * CRANK, y: BB.y + Math.sin(ph) * CRANK };
    const farPh = ph + Math.PI;
    const farFoot = { x: BB.x + Math.cos(farPh) * CRANK, y: BB.y + Math.sin(farPh) * CRANK };

    legNear.setAttribute('d', legPath(HIP_NEAR, nearFoot));
    legFar.setAttribute('d', legPath(HIP_FAR, farFoot));

    armNear.setAttribute('x2', nearFoot.x); armNear.setAttribute('y2', nearFoot.y);
    armFar.setAttribute('x2', farFoot.x); armFar.setAttribute('y2', farFoot.y);
    pedalNear.setAttribute('transform', `translate(${nearFoot.x},${nearFoot.y})`);
    pedalFar.setAttribute('transform', `translate(${farFoot.x},${farFoot.y})`);

    // —— 车轮旋转（速度随蹬踏节奏轻微变化）——
    const spin = (t * 520 + Math.sin(ph) * 8);
    wheelRear.querySelector('.spokes').setAttribute('transform', `rotate(${spin.toFixed(2)})`);
    wheelFront.querySelector('.spokes').setAttribute('transform', `rotate(${spin.toFixed(2)})`);

    // —— 车身起伏 + 头部点头 + 喉囊晃动 ——
    const bob = Math.sin(ph * 2) * 3.2;
    rider.setAttribute('transform', `translate(0,${bob.toFixed(2)}) rotate(${(Math.sin(ph) * 0.6).toFixed(2)} 400 410)`);

    const nod = Math.sin(ph + 0.8) * 3.5;
    headG.setAttribute('transform', `rotate(${nod.toFixed(2)} 400 240)`);
    pupil.setAttribute('cx', (464 + Math.sin(t * 2) * 1.2).toFixed(2));

    // 喉囊：像装了水一样前后摆
    const swing = Math.sin(ph + 1.6) * 9;
    pouch.setAttribute(
      'd',
      `M470,182 Q500,${(232 + swing).toFixed(1)} 552,${(224 + swing * 0.6).toFixed(1)} Q596,212 600,200 L474,184 Z`
    );

    // —— 背景视差滚动 ——
    dist += dt * 300;
    clouds.forEach((c) => {
      const s = +c.dataset.s || 14;
      let x = (+c.dataset.x - (dist * s) / 260) % 900;
      if (x < -90) x += 900;
      c.setAttribute('transform', `translate(${x.toFixed(1)},${c.dataset.y})`);
    });

    tufts.forEach((g) => {
      let x = (+g.dataset.x - dist * 0.75) % 960;
      if (x < -80) x += 960;
      g.setAttribute('transform', `translate(${x.toFixed(1)},0)`);
    });

    dashes.forEach((r, i) => {
      let x = (-100 + i * 90 - dist) % 990;
      if (x < -120) x += 990;
      r.setAttribute('x', x.toFixed(1));
    });

    speedLines.forEach((l, i) => {
      let x = (+l.dataset.x + ((dist * (1.6 + i * 0.35)) % 820));
      if (x > 760) x -= 820;
      l.setAttribute('x1', x.toFixed(1));
      l.setAttribute('x2', (x + 90).toFixed(1));
    });

    trees.setAttribute('transform', `translate(${(-((dist * 0.25) % 760)).toFixed(1)},0)`);

    requestAnimationFrame(frame);
  }

  // 初始化腿部路径，避免首帧空白
  legNear.setAttribute('d', legPath(HIP_NEAR, { x: BB.x + CRANK, y: BB.y }));
  legFar.setAttribute('d', legPath(HIP_FAR, { x: BB.x - CRANK, y: BB.y }));
  pouch.setAttribute('d', 'M470,182 Q500,232 552,224 Q596,212 600,200 L474,184 Z');

  requestAnimationFrame(frame);
})();
