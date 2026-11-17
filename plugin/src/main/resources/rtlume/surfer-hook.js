/* rtlume hook: page-side bridge between Surfer wasm and the IDE (B2c). */
function rtlumeVtFromHash(hash) {
  if (typeof hash !== 'string') return null;
  const m = /^#vt=([0-9a-f]{32})$/.exec(hash);
  return m === null ? null : m[1];
}

async function rtlumeBridge(env) {
  const wasm = env.wasm;
  const vt = env.vt;
  const P = '/v/' + vt;
  let stopped = false;
  let logCount = 0;

  // Never throws: an unprintable value (e.g. an object without prototype) becomes a fixed string.
  function clean(s) {
    try {
      return String(s).split(vt).join('<vt>').replace(/\/w\/[0-9a-f]{32}\//g, '/w/<token>/');
    } catch (e) {
      return '<unprintable>';
    }
  }

  // Fire and forget. Never throws, never rejects.
  // Ordinary logs use at most 19 of the 20 slots; the one stop() message may use the last.
  function log(text, last) {
    try {
      if (logCount >= (last ? 20 : 19)) return;
      logCount++;
      const body = clean(text).slice(0, 1000);
      const p = env.fetch(P + '/log', { method: 'POST', body: body, cache: 'no-store' });
      if (p && typeof p.then === 'function') p.then(() => {}, () => {});
    } catch (e) {
      // ignore
    }
  }

  async function sleep(ms) {
    try {
      await env.sleep(ms);
    } catch (e) {
      stop('sleep failed');
    }
  }

  function makeBackoff() {
    let ms = 0;
    return {
      next() {
        ms = ms === 0 ? 500 : Math.min(ms * 2, 5000);
        return ms;
      },
      reset() {
        ms = 0;
      },
    };
  }

  function stop(reason) {
    if (!stopped) {
      stopped = true;
      if (reason) log(reason, true);
    }
  }

  try {
    await wasm.start_wcp();
  } catch (e) {
    log('start_wcp failed: ' + clean(e));
    return;
  }

  async function upLoop() {
    const backoff = makeBackoff();
    while (!stopped) {
      let m;
      try {
        m = await wasm.next_wcp_sc_message();
      } catch (e) {
        log('next_wcp_sc_message failed: ' + clean(e));
        await sleep(500);
        continue;
      }
      if (stopped) return;
      if (typeof m !== 'string' || m === '') {
        await sleep(500);
        continue;
      }
      let attempts = 0;
      while (!stopped) {
        let r;
        try {
          r = await env.fetch(P + '/up', { method: 'POST', body: m, cache: 'no-store' });
        } catch (e) {
          if (stopped) return;
          await sleep(backoff.next());
          continue;
        }
        if (stopped) return;
        const st = r.status;
        if (st === 204) {
          backoff.reset();
          break;
        }
        if (st === 404 || st === 403) {
          stop('up stopped: status ' + st);
          return;
        }
        if (st >= 500 && st <= 599) {
          attempts++;
          if (attempts >= 3) {
            log('up dropped a message after 3 attempts: status ' + st);
            break;
          }
          await sleep(backoff.next());
          continue;
        }
        log('up dropped a message: status ' + st);
        break;
      }
    }
  }

  // The up loop starts before ready, and is not awaited.
  upLoop().catch((e) => {
    log('up loop failed: ' + clean(e));
  });

  let after;
  try {
    const r = await env.fetch(P + '/ready', { method: 'POST', cache: 'no-store' });
    if (r.status !== 200) {
      stop('ready failed: status ' + r.status);
      return;
    }
    const body = JSON.parse(await r.text());
    after = body === null || typeof body !== 'object' ? undefined : body.after;
  } catch (e) {
    stop('ready failed: ' + clean(e));
    return;
  }
  if (!Number.isSafeInteger(after) || after < 0) {
    stop('ready returned a bad after');
    return;
  }
  if (stopped) return;

  const backoff = makeBackoff();
  while (!stopped) {
    let r;
    try {
      r = await env.fetch(P + '/poll?after=' + after, { cache: 'no-store' });
    } catch (e) {
      if (stopped) return;
      await sleep(backoff.next());
      continue;
    }
    if (stopped) return;
    const st = r.status;
    if (st === 200) {
      let body = null;
      try {
        body = JSON.parse(await r.text());
      } catch (e) {
        body = null;
      }
      if (stopped) return;
      const ok =
        body !== null &&
        typeof body === 'object' &&
        Number.isSafeInteger(body.next) &&
        body.next >= after &&
        Array.isArray(body.messages) &&
        body.messages.every((s) => typeof s === 'string');
      if (!ok) {
        log('poll returned a bad body');
        await sleep(backoff.next());
        continue;
      }
      for (const s of body.messages) {
        if (stopped) return;
        try {
          await wasm.handle_wcp_cs_message(s);
        } catch (e) {
          log('handle_wcp_cs_message failed: ' + clean(e));
        }
      }
      if (stopped) return;
      after = body.next;
      backoff.reset();
      continue;
    }
    if (st === 409 || st === 404) {
      stop(null);
      return;
    }
    if (st === 400 || st === 403) {
      stop('poll stopped: status ' + st);
      return;
    }
    await sleep(backoff.next());
  }
}
/*RTLUME_BOOT*/
{
  const vt = rtlumeVtFromHash(location.hash);
  if (vt !== null) {
    const wasm = await import('./surfer.js');
    rtlumeBridge({ wasm, vt, fetch: (u, o) => fetch(u, o), sleep: (ms) => new Promise((r) => setTimeout(r, ms)) }).catch(() => {});
  }
}
