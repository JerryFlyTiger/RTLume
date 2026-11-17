// Harness for the page-side hook. Concatenated after the hook's front part by SurferHookJsBehaviorTest.
// No setTimeout / console / require / process / top-level await (jsc has none of them).
const VT = '0123456789abcdef0123456789abcdef';
const OUT = typeof print === 'function' ? print : console.log;

async function drain() {
  for (let i = 0; i < 300; i++) await null;
}

function same(actual, expected, msg) {
  const a = JSON.stringify(actual);
  const e = JSON.stringify(expected);
  if (a !== e) throw new Error(msg + ': expected ' + e + ' but got ' + a);
}

function ok(cond, msg) {
  if (!cond) throw new Error(msg);
}

function resp(status, body) {
  return { status: status, text: () => Promise.resolve(body === undefined ? '' : body) };
}

const NEVER = () => new Promise(() => {});

function routeOf(url) {
  const rest = url.slice(('/v/' + VT).length);
  if (rest === '/ready') return 'ready';
  if (rest === '/up') return 'up';
  if (rest === '/log') return 'log';
  if (rest.indexOf('/poll?after=') === 0) return 'poll';
  return 'other';
}

function readyOk(after) {
  return { status: 200, body: JSON.stringify({ after: after === undefined ? 7 : after }) };
}

function pollOk(next, messages) {
  return { status: 200, body: JSON.stringify({ next: next, messages: messages }) };
}

function makeWorld() {
  const w = {
    calls: [], // {method, url, body, route}
    events: [], // 'start_wcp', 'fetch:<route>'
    sleeps: [],
    handled: [], // messages passed to handle_wcp_cs_message, in call order
    scripts: { ready: [readyOk()], poll: [], up: [], log: [] },
    scQueue: [],
    scWaiter: null,
    startImpl: () => undefined,
    sleepImpl: () => Promise.resolve(),
    handleImpl: () => undefined,
    done: false,
    rejected: null,
    p: null,
  };
  w.pushSc = (v) => {
    if (w.scWaiter !== null) {
      const r = w.scWaiter;
      w.scWaiter = null;
      r(v);
    } else {
      w.scQueue.push(v);
    }
  };
  w.release = (entry, r) => entry.res(resp(r.status, r.body));
  w.byRoute = (route) => w.calls.filter((c) => c.route === route);
  w.env = {
    vt: VT,
    wasm: {
      start_wcp: () => {
        w.events.push('start_wcp');
        return w.startImpl();
      },
      next_wcp_sc_message: () => {
        if (w.scQueue.length > 0) {
          const v = w.scQueue.shift();
          if (v !== null && typeof v === 'object' && v.throwMsg !== undefined) throw new Error(v.throwMsg);
          if (v !== null && typeof v === 'object' && v.throwBare === true) throw Object.create(null);
          return Promise.resolve(v);
        }
        return new Promise((r) => {
          w.scWaiter = r;
        });
      },
      handle_wcp_cs_message: (s) => {
        const i = w.handled.length;
        w.handled.push(s);
        return w.handleImpl(s, i);
      },
    },
    sleep: (ms) => {
      w.sleeps.push(ms);
      return w.sleepImpl(ms);
    },
    fetch: (url, opts) => {
      const o = opts || {};
      const route = routeOf(url);
      w.calls.push({
        method: o.method === undefined ? 'GET' : o.method,
        url: url,
        body: o.body,
        cache: o.cache,
        route: route,
      });
      w.events.push('fetch:' + route);
      const q = w.scripts[route];
      if (q === undefined || q.length === 0) return NEVER();
      const e = q.shift();
      if (e === 'reject') return Promise.reject(new Error('network down'));
      if (e.hold) {
        return new Promise((res, rej) => {
          e.res = res;
          e.rej = rej;
        });
      }
      return Promise.resolve(resp(e.status, e.body));
    },
  };
  return w;
}

function startBridge(w) {
  w.p = rtlumeBridge(w.env);
  w.p.then(
    () => {
      w.done = true;
    },
    (e) => {
      w.rejected = e;
    },
  );
}

function pollUrl(after) {
  return '/v/' + VT + '/poll?after=' + after;
}

function deferred() {
  const d = {};
  d.promise = new Promise((res, rej) => {
    d.resolve = res;
    d.reject = rej;
  });
  return d;
}

function checkCommon(w) {
  const methods = { up: 'POST', ready: 'POST', log: 'POST', poll: 'GET' };
  for (const c of w.calls) {
    ok(c.url.indexOf('/v/' + VT + '/') === 0, 'url does not start with /v/<vt>/: ' + c.url);
    ok(c.route !== 'other', 'unknown route: ' + c.url);
    same(c.method, methods[c.route], 'method of ' + c.url);
    same(c.cache, 'no-store', 'cache of ' + c.url);
    if (c.route === 'log') ok(String(c.body).indexOf(VT) < 0, 'log body contains the vt');
  }
}

async function settledOk(w) {
  ok(w.done, 'bridge promise did not resolve');
  ok(w.rejected === null, 'bridge promise rejected: ' + w.rejected);
}

const S = {};

S.s01 = async () => {
  const w = makeWorld();
  w.scripts.poll = [{ hold: true }];
  startBridge(w);
  await drain();
  same(w.events[0], 'start_wcp', 'first event');
  const ready = w.byRoute('ready');
  same(ready.length, 1, 'ready count');
  same(ready[0].method, 'POST', 'ready method');
  ok(ready[0].body === undefined, 'ready has a body');
  same(w.calls.filter((c) => c.route === 'poll').map((c) => [c.method, c.url]), [['GET', pollUrl(7)]], 'polls');
  return w;
};

S.s02 = async () => {
  const w = makeWorld();
  const msgs = ['a"b\\c\nd 中文 {"k":"v"}', 'second'];
  w.scripts.poll = [pollOk(9, msgs)];
  const ds = [];
  w.handleImpl = (s, i) => {
    ds[i] = deferred();
    return ds[i].promise;
  };
  startBridge(w);
  await drain();
  same(w.handled, [msgs[0]], 'only the first handled while pending');
  ds[0].resolve();
  await drain();
  same(w.handled, msgs, 'both handled in order');
  same(w.byRoute('poll').length, 1, 'no new poll before the second finished');
  ds[1].resolve();
  await drain();
  same(w.byRoute('poll').map((c) => c.url), [pollUrl(7), pollUrl(9)], 'polls');
  return w;
};

S.s03 = async () => {
  const w = makeWorld();
  w.scripts.poll = [pollOk(9, ['one', 'two'])];
  w.handleImpl = (s, i) => {
    if (i === 0) throw new Error('boom');
  };
  startBridge(w);
  await drain();
  same(w.handled, ['one', 'two'], 'handled');
  same(w.byRoute('log').length, 1, 'log count');
  same(w.byRoute('poll').map((c) => c.url), [pollUrl(7), pollUrl(9)], 'polls');
  return w;
};

S.s04 = async (arg) => {
  const w = makeWorld();
  const status = Number(arg);
  w.scripts.poll = [{ status: status, body: '' }];
  startBridge(w);
  await drain();
  same(w.byRoute('poll').length, 1, 'polls');
  w.pushSc('late');
  await drain();
  same(w.byRoute('up').length, 0, 'ups after stop');
  if (status === 400 || status === 403) ok(w.byRoute('log').length >= 1, 'no log for ' + status);
  return w;
};

S.s06 = async () => {
  const w = makeWorld();
  const r = 'reject';
  w.scripts.poll = [r, r, r, r, r, r, pollOk(7, []), r, { hold: true }];
  startBridge(w);
  await drain();
  same(w.sleeps, [500, 1000, 2000, 4000, 5000, 5000, 500], 'sleeps');
  const urls = w.byRoute('poll').map((c) => c.url);
  same(urls.length, 9, 'poll count');
  same(urls.filter((u) => u !== pollUrl(7)), [], 'every poll uses after=7');
  return w;
};

S.s07 = async (arg) => {
  const bodies = {
    notjson: 'zzz not json',
    nonext: '{"messages":[]}',
    nextlow: '{"next":3,"messages":[]}',
    msgsnotarray: '{"next":8,"messages":"x"}',
    nonstring: '{"next":8,"messages":["a",5]}',
    nextstr: '{"next":"8","messages":["a"]}',
    nextfloat: '{"next":8.5,"messages":["a"]}',
    nextneg: '{"next":-1,"messages":["a"]}',
  };
  ok(bodies[arg] !== undefined, 'unknown variant ' + arg);
  const w = makeWorld();
  w.scripts.poll = [{ status: 200, body: bodies[arg] }, { hold: true }];
  startBridge(w);
  await drain();
  same(w.handled, [], 'handled');
  same(w.sleeps, [500], 'sleeps');
  same(w.byRoute('poll').map((c) => c.url), [pollUrl(7), pollUrl(7)], 'polls');
  ok(w.byRoute('log').some((c) => String(c.body).indexOf('bad body') >= 0), 'no bad body log');
  return w;
};

S.s08 = async () => {
  const w = makeWorld();
  w.scripts.poll = [{ status: 503, body: '' }, { hold: true }];
  startBridge(w);
  await drain();
  same(w.sleeps, [500], 'sleeps');
  same(w.byRoute('poll').map((c) => c.url), [pollUrl(7), pollUrl(7)], 'polls');
  return w;
};

S.s09 = async (arg) => {
  const variants = {
    reject: 'reject',
    s404: { status: 404, body: '' },
    notjson: { status: 200, body: 'zzz' },
    negative: { status: 200, body: '{"after":-1}' },
    string: { status: 200, body: '{"after":"7"}' },
  };
  ok(variants[arg] !== undefined, 'unknown variant ' + arg);
  const w = makeWorld();
  w.scripts.ready = [variants[arg]];
  startBridge(w);
  await drain();
  same(w.byRoute('ready').length, 1, 'ready count');
  same(w.byRoute('poll').length, 0, 'poll count');
  ok(w.byRoute('log').length >= 1, 'no log');
  await settledOk(w);
  return w;
};

S.s10 = async () => {
  const w = makeWorld();
  const first = { hold: true };
  w.scripts.up = [first, { status: 204, body: '' }];
  w.scripts.poll = [{ hold: true }];
  w.scQueue = ['m1 "q"\n\\', 'm2'];
  startBridge(w);
  await drain();
  same(w.byRoute('up').map((c) => c.body), ['m1 "q"\n\\'], 'first up only while pending');
  w.release(first, { status: 204, body: '' });
  await drain();
  same(w.byRoute('up').map((c) => c.body), ['m1 "q"\n\\', 'm2'], 'both ups in order');
  same(w.byRoute('log').length, 0, 'logs in an all-success run');
  return w;
};

S.s11 = async (arg) => {
  const vals = { null: null, undef: undefined, empty: '' };
  ok(arg in vals, 'unknown variant ' + arg);
  const w = makeWorld();
  w.scripts.up = [{ status: 204, body: '' }];
  w.scripts.poll = [{ hold: true }];
  w.scQueue = [vals[arg], 'real'];
  startBridge(w);
  await drain();
  same(w.byRoute('up').map((c) => c.body), ['real'], 'ups');
  same(w.sleeps, [500], 'sleeps');
  return w;
};

S.s12 = async () => {
  const w = makeWorld();
  w.scripts.up = [{ status: 204, body: '' }];
  w.scripts.poll = [{ hold: true }];
  w.scQueue = [{ throwMsg: 'sc boom' }, 'real'];
  startBridge(w);
  await drain();
  same(w.byRoute('up').map((c) => c.body), ['real'], 'ups');
  same(w.sleeps, [500], 'sleeps');
  ok(w.byRoute('log').length >= 1, 'no log');
  return w;
};

S.s13 = async () => {
  const w = makeWorld();
  w.scripts.up = ['reject', 'reject', { status: 204, body: '' }, { status: 204, body: '' }];
  w.scripts.poll = [{ hold: true }];
  w.scQueue = ['m1', 'm2'];
  startBridge(w);
  await drain();
  same(w.byRoute('up').map((c) => c.body), ['m1', 'm1', 'm1', 'm2'], 'ups');
  same(w.sleeps, [500, 1000], 'sleeps');
  return w;
};

S.s14 = async () => {
  const w = makeWorld();
  const e = { status: 500, body: '' };
  w.scripts.up = [e, e, e, { status: 204, body: '' }];
  w.scripts.poll = [{ hold: true }];
  w.scQueue = ['m1', 'm2'];
  startBridge(w);
  await drain();
  same(w.byRoute('up').map((c) => c.body), ['m1', 'm1', 'm1', 'm2'], 'ups');
  same(w.sleeps.slice(0, 2), [500, 1000], 'sleeps');
  ok(w.byRoute('log').length >= 1, 'no log');
  return w;
};

S.s15 = async (arg) => {
  const w = makeWorld();
  w.scripts.up = [{ status: Number(arg), body: '' }, { status: 204, body: '' }];
  w.scripts.poll = [{ hold: true }];
  w.scQueue = ['m1', 'm2'];
  startBridge(w);
  await drain();
  same(w.byRoute('up').map((c) => c.body), ['m1', 'm2'], 'ups');
  ok(w.byRoute('log').length >= 1, 'no log');
  return w;
};

S.s16 = async (arg) => {
  const w = makeWorld();
  w.scripts.up = [{ status: 404, body: '' }];
  if (arg === 'a') {
    // stopped while ready is still pending
    const ready = { hold: true };
    w.scripts.ready = [ready];
    startBridge(w);
    await drain();
    w.pushSc('m1');
    await drain();
    w.pushSc('m2');
    await drain();
    same(w.byRoute('up').length, 1, 'ups');
    w.release(ready, { status: 200, body: '{"after":7}' });
    await drain();
    same(w.byRoute('poll').length, 0, 'polls after stop');
    ok(w.byRoute('log').some((c) => String(c.body).indexOf('up stopped') >= 0), 'no up stopped log');
  } else {
    // stopped while a poll is in flight, and the poll then answers with a message
    const poll = { hold: true };
    w.scripts.poll = [poll, { hold: true }];
    startBridge(w);
    await drain();
    same(w.byRoute('poll').length, 1, 'first poll started');
    w.pushSc('m1');
    await drain();
    w.pushSc('m2');
    await drain();
    same(w.byRoute('up').length, 1, 'ups');
    w.release(poll, { status: 200, body: JSON.stringify({ next: 8, messages: ['x'] }) });
    await drain();
    same(w.handled, [], 'handled after stop');
    same(w.byRoute('poll').length, 1, 'polls after stop');
    ok(w.byRoute('log').some((c) => String(c.body).indexOf('up stopped') >= 0), 'no up stopped log');
  }
  return w;
};

S.s17 = async () => {
  const w = makeWorld();
  w.scripts.ready = [{ hold: true }];
  w.scripts.up = [{ status: 204, body: '' }];
  w.scQueue = ['m1'];
  startBridge(w);
  await drain();
  same(w.byRoute('ready').length, 1, 'ready count');
  same(w.byRoute('up').map((c) => c.body), ['m1'], 'ups before ready answered');
  return w;
};

S.s18 = async () => {
  const w = makeWorld();
  w.startImpl = () => {
    throw new Error('no wcp');
  };
  w.scQueue = ['m1'];
  startBridge(w);
  await drain();
  same(w.byRoute('ready').length, 0, 'ready');
  same(w.byRoute('poll').length, 0, 'poll');
  same(w.byRoute('up').length, 0, 'up');
  await settledOk(w);
  return w;
};

S.s19 = async (arg) => {
  const w = makeWorld();
  if (arg === 'long') {
    w.scripts.poll = [pollOk(8, ['a']), { hold: true }];
    w.handleImpl = () => {
      throw new Error('x'.repeat(5000));
    };
    startBridge(w);
    await drain();
    const logs = w.byRoute('log');
    same(logs.length, 1, 'log count');
    ok(logs[0].body.length > 0 && logs[0].body.length <= 1000, 'log body length ' + logs[0].body.length);
  } else if (arg === 'rejectlog') {
    w.scripts.log = ['reject'];
    w.scripts.poll = [pollOk(8, ['a']), { hold: true }];
    w.handleImpl = () => {
      throw new Error('boom');
    };
    startBridge(w);
    await drain();
    same(w.byRoute('log').length, 1, 'log count');
    same(w.byRoute('poll').map((c) => c.url), [pollUrl(7), pollUrl(8)], 'polls continue');
  } else if (arg === 'many') {
    const msgs = [];
    for (let i = 0; i < 25; i++) msgs.push('m' + i);
    w.scripts.poll = [pollOk(8, msgs), { hold: true }];
    w.handleImpl = (s) => {
      throw new Error('fail ' + s);
    };
    startBridge(w);
    await drain();
    same(w.handled.length, 25, 'handled');
    same(w.byRoute('log').length, 19, 'log count');
  } else if (arg === 'vt') {
    w.scripts.poll = [pollOk(8, ['a']), { hold: true }];
    w.handleImpl = () => {
      throw new Error('leak ' + VT + ' end');
    };
    startBridge(w);
    await drain();
    same(w.byRoute('log').length, 1, 'log count');
    // checkCommon verifies that no log body contains the vt
  } else {
    throw new Error('unknown variant ' + arg);
  }
  return w;
};

S.s20 = async () => {
  const h = 'abcdef0123456789abcdef0123456789';
  same(h.length, 32, 'fixture length');
  same(rtlumeVtFromHash('#vt=' + h), h, 'valid');
  const bad = [
    '',
    '#',
    '#vt=',
    '#vt=' + h.slice(0, 31),
    '#vt=' + h + 'a',
    '#vt=' + h.toUpperCase(),
    '#vt=' + h + '&x=1',
    '#x=1&vt=' + h,
    'vt=' + h,
    'x#vt=' + h,
  ];
  for (const b of bad) same(rtlumeVtFromHash(b), null, 'hash ' + JSON.stringify(b));
  return makeWorld();
};

S.s21 = async () => {
  const w = makeWorld();
  const d = deferred();
  w.startImpl = () => d.promise;
  w.scripts.up = [{ status: 204, body: '' }];
  w.scripts.poll = [{ hold: true }];
  w.scQueue = ['m1'];
  startBridge(w);
  await drain();
  same(w.events, ['start_wcp'], 'events before start_wcp resolves');
  same(w.calls.length, 0, 'fetches before start_wcp resolves');
  d.resolve();
  await drain();
  same(w.byRoute('ready').length, 1, 'ready after resolve');
  same(w.byRoute('up').map((c) => c.body), ['m1'], 'up after resolve');
  return w;
};

S.s22 = async () => {
  const w = makeWorld();
  w.startImpl = () => Promise.reject(new Error('no wcp async'));
  w.scQueue = ['m1'];
  startBridge(w);
  await drain();
  same(w.byRoute('ready').length, 0, 'ready');
  same(w.byRoute('poll').length, 0, 'poll');
  same(w.byRoute('up').length, 0, 'up');
  ok(w.byRoute('log').some((c) => String(c.body).indexOf('start_wcp failed') >= 0), 'no start_wcp failed log');
  await settledOk(w);
  return w;
};

S.s23 = async (arg) => {
  const w = makeWorld();
  w.scripts.ready = [{ status: Number(arg), body: '{"after":7}' }];
  startBridge(w);
  await drain();
  same(w.byRoute('ready').length, 1, 'ready count');
  same(w.byRoute('poll').length, 0, 'poll count');
  ok(w.byRoute('log').length >= 1, 'no log');
  await settledOk(w);
  return w;
};

S.s24 = async () => {
  const w = makeWorld();
  w.scripts.poll = [pollOk(9, ['a', 'b']), { hold: true }];
  w.scripts.up = [{ status: 404, body: '' }];
  const d = deferred();
  w.handleImpl = (s, i) => (i === 0 ? d.promise : undefined);
  startBridge(w);
  await drain();
  same(w.handled, ['a'], 'first handled and pending');
  w.pushSc('m1');
  await drain();
  same(w.byRoute('up').length, 1, 'up 404 made');
  d.resolve();
  await drain();
  same(w.handled, ['a'], 'second message must not be handled after stop');
  same(w.byRoute('poll').length, 1, 'polls after stop');
  return w;
};

S.s25 = async () => {
  const w = makeWorld();
  w.scripts.up = ['reject', { status: 204, body: '' }, 'reject', { status: 204, body: '' }];
  w.scripts.poll = [{ hold: true }];
  w.scQueue = ['m1', 'm2'];
  startBridge(w);
  await drain();
  same(w.byRoute('up').map((c) => c.body), ['m1', 'm1', 'm2', 'm2'], 'ups');
  same(w.sleeps, [500, 500], 'sleeps (up success resets the backoff)');
  return w;
};

S.s26 = async () => {
  const w = makeWorld();
  const ready = { hold: true };
  w.scripts.up = [{ status: 403, body: '' }];
  w.scripts.ready = [ready];
  w.scripts.poll = [{ hold: true }];
  w.scQueue = ['m1'];
  startBridge(w);
  await drain();
  same(w.byRoute('up').length, 1, 'ups');
  w.pushSc('m2');
  await drain();
  same(w.byRoute('up').length, 1, 'ups after stop');
  w.release(ready, readyOk(7));
  await drain();
  same(w.byRoute('poll').length, 0, 'polls after stop');
  ok(w.byRoute('log').some((c) => String(c.body).indexOf('up stopped') >= 0), 'no up stopped log');
  return w;
};

S.s28 = async (arg) => {
  const w = makeWorld();
  if (arg === 'handle') {
    w.scripts.poll = [pollOk(9, ['a', 'b']), { hold: true }];
    w.handleImpl = (s, i) => {
      if (i === 0) throw Object.create(null);
    };
    startBridge(w);
    await drain();
    same(w.handled, ['a', 'b'], 'handled');
    same(w.byRoute('poll').map((c) => c.url), [pollUrl(7), pollUrl(9)], 'polls continue');
    ok(w.byRoute('log').length >= 1, 'no log');
    ok(String(w.byRoute('log')[0].body).indexOf('<unprintable>') >= 0, 'log body lacks <unprintable>: ' + w.byRoute('log')[0].body);
    ok(w.rejected === null, 'bridge promise rejected: ' + w.rejected);
  } else if (arg === 'sc') {
    w.scripts.up = [{ status: 204, body: '' }];
    w.scripts.poll = [{ hold: true }];
    w.scQueue = [{ throwBare: true }, 'real'];
    startBridge(w);
    await drain();
    same(w.byRoute('up').map((c) => c.body), ['real'], 'ups');
    same(w.sleeps, [500], 'sleeps');
    ok(w.rejected === null, 'bridge promise rejected: ' + w.rejected);
  } else {
    throw new Error('unknown variant ' + arg);
  }
  return w;
};

S.s29 = async (arg) => {
  const w = makeWorld();
  if (arg === 'reject') w.sleepImpl = () => Promise.reject(new Error('sleep broke'));
  else if (arg === 'throw') {
    w.sleepImpl = () => {
      throw new Error('sleep broke sync');
    };
  } else throw new Error('unknown variant ' + arg);
  w.scripts.poll = [{ status: 503, body: '' }, { hold: true }];
  startBridge(w);
  await drain();
  same(w.byRoute('poll').length, 1, 'polls');
  ok(w.byRoute('log').some((c) => String(c.body).indexOf('sleep failed') >= 0), 'no sleep failed log');
  const before = w.calls.length;
  w.pushSc('late');
  await drain();
  same(w.byRoute('up').length, 0, 'ups after stop');
  same(w.calls.length, before, 'fetches after stop');
  ok(w.calls.length <= 5, 'too many fetches: ' + w.calls.length);
  await settledOk(w);
  return w;
};

S.s30 = async () => {
  const hex = 'fedcba9876543210fedcba9876543210';
  const hex2 = 'aaaabbbbccccdddd1111222233334444';
  const hex3 = '5555666677778888999900001111eeee';
  const w = makeWorld();
  w.scripts.poll = [pollOk(8, ['a']), { hold: true }];
  w.handleImpl = () => {
    throw new Error('cannot open /w/' + hex + '/a.vcd and /w/' + hex2 + '/b.vcd and /w/' + hex3 + '/c.vcd');
  };
  startBridge(w);
  await drain();
  const logs = w.byRoute('log');
  same(logs.length, 1, 'log count');
  ok(String(logs[0].body).indexOf(hex) < 0, 'log body contains the token: ' + logs[0].body);
  ok(String(logs[0].body).indexOf(hex2) < 0, 'log body contains the second token: ' + logs[0].body);
  ok(String(logs[0].body).indexOf(hex3) < 0, 'log body contains the third token: ' + logs[0].body);
  same(String(logs[0].body).split('/w/<token>/').length - 1, 3, 'masked count: ' + logs[0].body);
  return w;
};

S.s31 = async () => {
  const w = makeWorld();
  const msgs = [];
  for (let i = 0; i < 25; i++) msgs.push('m' + i);
  w.scripts.poll = [pollOk(8, msgs), { status: 400, body: '' }];
  w.handleImpl = (s) => {
    throw new Error('fail ' + s);
  };
  startBridge(w);
  await drain();
  same(w.handled.length, 25, 'handled');
  const logs = w.byRoute('log');
  same(logs.length, 20, 'log count');
  ok(String(logs[19].body).indexOf('poll stopped') >= 0, 'last log is not poll stopped: ' + logs[19].body);
  return w;
};

async function runScenario(name) {
  try {
    const i = name.indexOf(':');
    const key = i < 0 ? name : name.slice(0, i);
    const arg = i < 0 ? undefined : name.slice(i + 1);
    ok(typeof S[key] === 'function', 'unknown scenario ' + key);
    const w = await S[key](arg);
    checkCommon(w);
    OUT('OK ' + name);
  } catch (e) {
    OUT('FAIL ' + name + ': ' + (e && e.message ? e.message : e));
  }
}
