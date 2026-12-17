/**
 * AngatuLibraries anti-bot, the browser side. It solves the server's proof of work, shows the
 * "Confirmar que você é uma pessoa" checkbox when the server asks for it and hands the single-use
 * proof to the protected request. It decides nothing: difficulty, checkbox and refusal come from the
 * server. The same file is its own Web Worker. Plain ES5; needs Promise.
 *
 *   AngatuAntiBot.fetch('send-sms', '/api/sms', { method: 'POST', body: ... })
 *   AngatuAntiBot.token('send-sms').then(function (token) { ... header X-AntiBot-Token ... })
 *   <form data-antibot="contact" method="post" action="/contact">
 */
(function (root) {
  'use strict';

  var K = [
    0x428a2f98, 0x71374491, 0xb5c0fbcf, 0xe9b5dba5, 0x3956c25b, 0x59f111f1, 0x923f82a4, 0xab1c5ed5,
    0xd807aa98, 0x12835b01, 0x243185be, 0x550c7dc3, 0x72be5d74, 0x80deb1fe, 0x9bdc06a7, 0xc19bf174,
    0xe49b69c1, 0xefbe4786, 0x0fc19dc6, 0x240ca1cc, 0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
    0x983e5152, 0xa831c66d, 0xb00327c8, 0xbf597fc7, 0xc6e00bf3, 0xd5a79147, 0x06ca6351, 0x14292967,
    0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13, 0x650a7354, 0x766a0abb, 0x81c2c92e, 0x92722c85,
    0xa2bfe8a1, 0xa81a664b, 0xc24b8b70, 0xc76c51a3, 0xd192e819, 0xd6990624, 0xf40e3585, 0x106aa070,
    0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
    0x748f82ee, 0x78a5636f, 0x84c87814, 0x8cc70208, 0x90befffa, 0xa4506ceb, 0xbef9a3f7, 0xc67178f2
  ];
  var W = new Array(64);

  // One SHA-256 block: the 16 words in W are compressed into the state.
  function compress(state) {
    var a = state[0], b = state[1], c = state[2], d = state[3];
    var e = state[4], f = state[5], g = state[6], h = state[7];
    var i, s0, s1, t1, t2;
    for (i = 16; i < 64; i++) {
      s0 = ((W[i - 15] >>> 7) | (W[i - 15] << 25)) ^ ((W[i - 15] >>> 18) | (W[i - 15] << 14)) ^ (W[i - 15] >>> 3);
      s1 = ((W[i - 2] >>> 17) | (W[i - 2] << 15)) ^ ((W[i - 2] >>> 19) | (W[i - 2] << 13)) ^ (W[i - 2] >>> 10);
      W[i] = (W[i - 16] + s0 + W[i - 7] + s1) | 0;
    }
    for (i = 0; i < 64; i++) {
      s1 = ((e >>> 6) | (e << 26)) ^ ((e >>> 11) | (e << 21)) ^ ((e >>> 25) | (e << 7));
      t1 = (h + s1 + ((e & f) ^ (~e & g)) + K[i] + W[i]) | 0;
      s0 = ((a >>> 2) | (a << 30)) ^ ((a >>> 13) | (a << 19)) ^ ((a >>> 22) | (a << 10));
      t2 = (s0 + ((a & b) ^ (a & c) ^ (b & c))) | 0;
      h = g; g = f; f = e; e = (d + t1) | 0; d = c; c = b; b = a; a = (t1 + t2) | 0;
    }
    state[0] = (state[0] + a) | 0; state[1] = (state[1] + b) | 0;
    state[2] = (state[2] + c) | 0; state[3] = (state[3] + d) | 0;
    state[4] = (state[4] + e) | 0; state[5] = (state[5] + f) | 0;
    state[6] = (state[6] + g) | 0; state[7] = (state[7] + h) | 0;
  }

  // Hasher for "prefix + suffix" (ASCII), with the prefix's whole blocks computed once.
  function hasher(prefix) {
    var base = [0x6a09e667, 0xbb67ae85, 0x3c6ef372, 0xa54ff53a, 0x510e527f, 0x9b05688c, 0x1f83d9ab, 0x5be0cd19];
    var done = 0;
    var i;
    while (prefix.length - done >= 64) {
      for (i = 0; i < 16; i++) {
        W[i] = (prefix.charCodeAt(done + i * 4) << 24) | (prefix.charCodeAt(done + i * 4 + 1) << 16)
          | (prefix.charCodeAt(done + i * 4 + 2) << 8) | prefix.charCodeAt(done + i * 4 + 3);
      }
      compress(base);
      done += 64;
    }
    var rest = prefix.substring(done);

    // The first 32 bits of the digest.
    return function (suffix) {
      var tail = rest + suffix;
      var total = done + tail.length;
      var blocks = ((tail.length + 8) >> 6) + 1;
      var state = base.slice(0);
      for (var block = 0; block < blocks; block++) {
        for (var w = 0; w < 16; w++) {
          var word = 0;
          for (var n = 0; n < 4; n++) {
            var at = block * 64 + w * 4 + n;
            var byte = at < tail.length ? tail.charCodeAt(at) : (at === tail.length ? 0x80 : 0);
            word = (word << 8) | byte;
          }
          W[w] = word;
        }
        if (block === blocks - 1) {
          W[14] = 0;
          W[15] = total * 8;
        }
        compress(state);
      }
      return state[0] >>> 0;
    };
  }

  // Finds one nonce per puzzle; pause(continue) lets the caller yield between slices of work.
  function search(text, bits, count, pause, done) {
    var hash = hasher(text + ':');
    var solutions = [];
    var nonce = 0;
    function slice() {
      for (var i = 0; i < 500; i++) {
        if ((hash(solutions.length + ':' + nonce) >>> (32 - bits)) === 0) {
          solutions.push(nonce);
          nonce = 0;
          if (solutions.length === count) {
            done(solutions);
            return;
          }
        } else {
          nonce++;
        }
      }
      pause(slice);
    }
    slice();
  }

  if (typeof root.document === 'undefined') {
    root.onmessage = function (event) {
      var job = event.data;
      // A worker blocks no screen, so it runs straight through without recursion.
      var queue = [];
      search(job.text, job.bits, job.count, function (next) { queue.push(next); }, function (solutions) {
        root.postMessage(solutions);
      });
      while (queue.length) queue.shift()();
    };
    return;
  }

  var document = root.document;
  var SOURCE = (function () {
    if (document.currentScript) return document.currentScript.src;
    var scripts = document.getElementsByTagName('script');
    for (var i = scripts.length - 1; i >= 0; i--) {
      if (/antibot\.js/.test(scripts[i].src)) return scripts[i].src;
    }
    return '';
  })();
  var BASE = SOURCE.replace(/\/antibot\.js.*$/, '') || '/antibot';

  var TEXT = {
    mark: 'Confirmar que você é uma pessoa',
    hint: 'Marque a caixa para continuar.',
    wait: 'Aguarde um instante…',
    working: 'Verificando…',
    done: 'Verificação concluída.',
    cancel: 'Cancelar',
    cancelled: 'Verificação cancelada.',
    offline: 'A verificação de segurança não respondeu. Confira a conexão e tente de novo.',
    failed: 'Não foi possível concluir a verificação de segurança. Tente de novo.',
    cookie: 'Ative os cookies do navegador para continuar.',
    busy: 'A verificação de segurança está ocupada. Aguarde um instante e tente de novo.'
  };
  // A prefetched challenge older than this is thrown away (the server accepts it for 30 minutes).
  var STALE_MS = 20 * 60 * 1000;

  var interactions = 0;
  var prepared = {};
  var queues = {};
  var serial = 0;

  function noteInteraction(event) {
    if (event.isTrusted !== false && interactions < 1000) interactions++;
  }

  var heard = ['pointerdown', 'keydown', 'touchstart', 'focusin', 'scroll', 'mousedown'];
  for (var h = 0; h < heard.length; h++) document.addEventListener(heard[h], noteInteraction, true);

  function failure(reason, message) {
    var error = new Error(message || TEXT.failed);
    error.reason = reason;
    return error;
  }

  function post(path, body) {
    return new Promise(function (resolve, reject) {
      var xhr = new XMLHttpRequest();
      xhr.open('POST', BASE + '/v1/' + path);
      xhr.setRequestHeader('Content-Type', 'application/json');
      xhr.setRequestHeader('Accept', 'application/json');
      xhr.timeout = 20000;
      xhr.onload = function () {
        var data = null;
        try {
          data = JSON.parse(xhr.responseText);
        } catch (ignored) {
          data = null;
        }
        if (xhr.status === 200 && data) {
          resolve(data);
          return;
        }
        var reason = xhr.getResponseHeader('X-AntiBot-Reason') || 'UNAVAILABLE';
        var error = failure(reason, reason === 'COOKIE_REQUIRED' ? TEXT.cookie
          : reason === 'UNAVAILABLE' ? TEXT.offline
          : reason === 'SOLVE_BUSY' ? TEXT.busy : TEXT.failed);
        error.retryAfter = Number(xhr.getResponseHeader('Retry-After')) || 0;
        reject(error);
      };
      xhr.onerror = xhr.ontimeout = function () { reject(failure('UNAVAILABLE', TEXT.offline)); };
      xhr.send(JSON.stringify(body));
    });
  }

  function solveHere(job) {
    return new Promise(function (resolve) {
      search(job.text, job.bits, job.count, function (next) { root.setTimeout(next, 0); }, resolve);
    });
  }

  // In a Web Worker when the page allows one (CSP worker-src), else in slices on the page.
  function solve(job) {
    if (!root.Worker || !SOURCE) return solveHere(job);
    return new Promise(function (resolve) {
      var worker;
      function fallback() {
        if (worker) worker.terminate();
        solveHere(job).then(resolve);
      }
      try {
        worker = new root.Worker(SOURCE);
      } catch (ignored) {
        fallback();
        return;
      }
      worker.onmessage = function (event) {
        worker.terminate();
        resolve(event.data);
      };
      worker.onerror = function (event) {
        if (event && event.preventDefault) event.preventDefault();
        fallback();
      };
      worker.postMessage(job);
    });
  }

  // Turns a server challenge into a solved one.
  function work(challenge) {
    var received = Date.now();
    return solve({ text: challenge.challenge, bits: challenge.bits, count: challenge.count })
      .then(function (solutions) {
        return { challenge: challenge, solutions: solutions, received: received };
      });
  }

  var cookieSet = false;
  var line = Promise.resolve();

  // The first answer sets the browser cookie. Until one arrives, challenges go one at a time, or two
  // would set two different cookies.
  function challengeFor(action) {
    function ask() {
      return post('challenge', { action: action }).then(function (answer) {
        cookieSet = true;
        return answer;
      });
    }
    if (cookieSet) return ask();
    var turn = line.then(ask);
    line = turn.then(function () {}, function () {});
    return turn;
  }

  function fresh(action) {
    return challengeFor(action).then(work);
  }

  // Asks for and solves a challenge ahead of time, so the action itself does not wait for it.
  function prepare(action) {
    var kept = prepared[action];
    if (kept && Date.now() - kept.at < STALE_MS) return kept.promise;
    var promise = fresh(action);
    var entry = { at: Date.now(), promise: promise };
    prepared[action] = entry;
    promise.then(null, function () {
      if (prepared[action] === entry) delete prepared[action];
    });
    return promise;
  }

  function style(element, rules) {
    for (var name in rules) {
      if (Object.prototype.hasOwnProperty.call(rules, name)) element.style.setProperty(name, rules[name]);
    }
  }

  function make(tag, text) {
    var element = document.createElement(tag);
    if (text) element.appendChild(document.createTextNode(text));
    return element;
  }

  // Where the checkbox goes: the page's own [data-antibot-box], the form, or a panel of its own.
  function mount(action, options) {
    var box = options.box
      || document.querySelector('[data-antibot-box="' + action + '"]')
      || document.querySelector('[data-antibot-box=""]');
    var panel = make('div');
    panel.className = 'angatu-antibot';
    panel.setAttribute('role', 'group');
    panel.setAttribute('aria-label', TEXT.mark);
    style(panel, {
      'box-sizing': 'border-box', 'max-width': '360px', 'padding': '12px 14px', 'border-radius': '8px',
      'border': '1px solid rgba(127,127,127,.45)', 'font': 'inherit', 'line-height': '1.4'
    });

    var floating = !box && !options.form;
    if (floating) {
      panel.style.cssText += 'position:fixed;left:16px;right:16px;bottom:16px;margin:0 auto;z-index:2147483000;'
        + 'box-shadow:0 8px 28px rgba(0,0,0,.25);background:#fff;color:#111;'
        + 'background:var(--antibot-bg,#fff);color:var(--antibot-fg,#111);';
      document.body.appendChild(panel);
    } else if (box) {
      box.appendChild(panel);
    } else {
      style(panel, { 'margin': '12px 0' });
      var button = options.form.querySelector('[type="submit"], button:not([type])');
      if (button && button.parentNode) button.parentNode.insertBefore(panel, button);
      else options.form.appendChild(panel);
    }

    serial++;
    var label = make('label');
    var mark = make('input');
    mark.type = 'checkbox';
    mark.id = 'angatu-antibot-' + serial;
    label.htmlFor = mark.id;
    style(label, { 'display': 'flex', 'align-items': 'center', 'gap': '10px', 'min-height': '44px',
      'cursor': 'pointer', 'font-weight': '600' });
    style(mark, { 'width': '22px', 'height': '22px', 'flex': '0 0 auto', 'margin': '0' });
    mark.style.setProperty('accent-color', 'var(--antibot-accent, auto)');
    label.appendChild(mark);
    label.appendChild(make('span', TEXT.mark));
    panel.appendChild(label);

    var status = make('p', TEXT.hint);
    status.setAttribute('role', 'status');
    style(status, { 'margin': '4px 0 0', 'font-size': '.875em' });
    panel.appendChild(status);

    var cancel = null;
    if (floating) {
      cancel = make('button', TEXT.cancel);
      cancel.type = 'button';
      style(cancel, { 'background': 'none', 'border': '0', 'padding': '10px 0 0', 'color': 'inherit',
        'text-decoration': 'underline', 'cursor': 'pointer', 'font': 'inherit' });
      panel.appendChild(cancel);
    }

    return {
      mark: mark,
      cancel: cancel,
      panel: panel,
      say: function (text) { status.textContent = text; },
      remove: function () { if (panel.parentNode) panel.parentNode.removeChild(panel); }
    };
  }

  // Resolves once the person has ticked the box, however long that takes.
  function ticked(view) {
    return new Promise(function (resolve, reject) {
      view.mark.addEventListener('change', function () {
        if (!view.mark.checked) return;
        view.mark.disabled = true;
        view.say(TEXT.working);
        resolve();
      });
      function abandon() { reject(failure('CANCELLED', TEXT.cancelled)); }
      if (view.cancel) view.cancel.addEventListener('click', abandon);
      view.panel.addEventListener('keydown', function (event) {
        if (view.cancel && (event.key === 'Escape' || event.keyCode === 27)) abandon();
      });
      view.mark.focus();
    });
  }

  function pause(ms) {
    return new Promise(function (resolve) { root.setTimeout(resolve, Math.max(0, ms)); });
  }

  function run(action, options) {
    var view = null;
    var confirmed = false;
    var retried = false;
    var rounds = 0;
    var waits = 0;

    function exchange(solved) {
      var challenge = solved.challenge;
      var ready = Promise.resolve();
      if (challenge.confirm) {
        if (!confirmed) {
          view = view || mount(action, options);
          ready = ticked(view).then(function () { confirmed = true; });
        }
        // The server only accepts a confirmation after its own wait.
        ready = ready.then(function () {
          return pause(solved.received + challenge.waitMs + 100 - Date.now());
        });
      }
      function send() {
        return post('solve', {
          challenge: challenge.challenge,
          solutions: solved.solutions,
          confirmed: confirmed,
          interactions: interactions,
          webdriver: !!(root.navigator && root.navigator.webdriver === true)
        }).then(null, function (error) {
          // A crowded shared address: the server asks to wait, and the same work is sent again.
          if (error.reason !== 'SOLVE_BUSY' || waits >= 2) throw error;
          waits++;
          if (view) view.say(TEXT.wait);
          return pause(Math.min(60, error.retryAfter || 5) * 1000).then(send);
        });
      }
      return ready.then(send).then(function (answer) {
        if (answer.status === 'ok') return answer.token;
        // The server asks for more work (or the checkbox) before trusting this visitor.
        rounds++;
        if (rounds > 3) throw failure('UNAVAILABLE', TEXT.failed);
        if (view) view.say(TEXT.working);
        return work(answer).then(exchange);
      });
    }

    function start() {
      var ahead = prepare(action);
      delete prepared[action];
      return ahead.then(exchange).then(null, function (error) {
        // A challenge that expired, was already used or lost its cookie is simply asked for again.
        if (!retried && /^(CHALLENGE_|COOKIE_)/.test(error.reason || '')) {
          retried = true;
          return start();
        }
        throw error;
      });
    }

    return start().then(function (token) {
      if (view) view.remove();
      return token;
    }, function (error) {
      if (view) view.remove();
      throw error;
    });
  }

  // The proof for one action; calls for the same action wait in line, as each proof is used once.
  function token(action, options) {
    var previous = queues[action] || Promise.resolve();
    var next = previous.then(function () { return run(action, options || {}); },
      function () { return run(action, options || {}); });
    queues[action] = next;
    return next;
  }

  // fetch() with the proof in its header; when the server refuses the proof itself (the action did
  // not run), it is asked for once more.
  function protectedFetch(action, url, init, options) {
    function send(retry) {
      return token(action, options).then(function (proof) {
        var settings = {};
        for (var name in init) {
          if (Object.prototype.hasOwnProperty.call(init, name)) settings[name] = init[name];
        }
        var headers = new root.Headers(settings.headers || {});
        headers.set('X-AntiBot-Token', proof);
        settings.headers = headers;
        settings.credentials = settings.credentials || 'same-origin';
        return root.fetch(url, settings).then(function (response) {
          var reason = response.headers.get('X-AntiBot-Reason') || '';
          if (retry && response.status === 403 && /^(TOKEN_|COOKIE_)/.test(reason)) return send(false);
          return response;
        });
      });
    }
    return send(true);
  }

  function formOf(target) {
    while (target && target !== document) {
      if (target.tagName === 'FORM') return target.getAttribute('data-antibot') ? target : null;
      target = target.parentNode;
    }
    return null;
  }

  function warm(event) {
    var form = formOf(event.target);
    if (form) prepare(form.getAttribute('data-antibot')).then(null, function () {});
  }

  function showError(form, message) {
    var note = form.querySelector('.angatu-antibot-error');
    if (!note) {
      note = make('p');
      note.className = 'angatu-antibot-error';
      note.setAttribute('role', 'alert');
      form.appendChild(note);
    }
    note.textContent = message;
  }

  document.addEventListener('focusin', warm, true);
  document.addEventListener('pointerdown', warm, true);

  // A plain <form data-antibot="action">: the proof goes in a hidden antibotToken field.
  document.addEventListener('submit', function (event) {
    var form = event.target;
    var action = form.getAttribute && form.getAttribute('data-antibot');
    if (!action || event.defaultPrevented || form.antibotReady) return;
    event.preventDefault();
    if (form.antibotBusy) return;
    form.antibotBusy = true;
    var submitter = event.submitter;
    token(action, { form: form }).then(function (proof) {
      var field = form.querySelector('input[name="antibotToken"]');
      if (!field) {
        field = make('input');
        field.type = 'hidden';
        field.name = 'antibotToken';
        form.appendChild(field);
      }
      field.value = proof;
      form.antibotBusy = false;
      form.antibotReady = true;
      if (form.requestSubmit) form.requestSubmit(submitter || undefined);
      else root.HTMLFormElement.prototype.submit.call(form);
      form.antibotReady = false;
    }, function (error) {
      form.antibotBusy = false;
      showError(form, error.message);
    });
  });

  root.AngatuAntiBot = { token: token, prepare: prepare, fetch: protectedFetch };
})(typeof window !== 'undefined' ? window : self);
