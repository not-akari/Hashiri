(function () {
  var g = globalThis;

  function show(value) {
    if (typeof value === 'string') return value;
    if (value instanceof Error) return value.stack ? String(value.stack) : String(value);
    if (typeof value === 'undefined') return 'undefined';
    if (typeof value === 'function') return '[function ' + (value.name || 'anonymous') + ']';
    try { return JSON.stringify(value); } catch (e) { return String(value); }
  }

  function writer(level) {
    return function () {
      var parts = [];
      for (var i = 0; i < arguments.length; i++) parts.push(show(arguments[i]));
      __hs_log(level, parts.join(' '));
    };
  }

  g.console = {
    log: writer('log'), info: writer('info'), warn: writer('warn'),
    error: writer('error'), debug: writer('debug'), trace: writer('debug'),
  };

  var timers = {};
  var nextTimer = 1;
  g.setTimeout = function (fn, ms) {
    var id = nextTimer++;
    var extra = Array.prototype.slice.call(arguments, 2);
    timers[id] = true;
    __hs_sleep(Number(ms) || 0).then(function () {
      if (!timers[id]) return;
      delete timers[id];
      try { if (typeof fn === 'function') fn.apply(null, extra); } catch (e) { __hs_log('error', show(e)); }
    });
    return id;
  };
  g.clearTimeout = function (id) { delete timers[id]; };

  var alphabet = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/';
  function atob(text) {
    var clean = String(text).replace(/[^A-Za-z0-9+/]/g, '');
    var out = '';
    var bits = 0, count = 0;
    for (var i = 0; i < clean.length; i++) {
      bits = (bits << 6) | alphabet.indexOf(clean.charAt(i));
      count += 6;
      if (count >= 8) { count -= 8; out += String.fromCharCode((bits >> count) & 0xff); }
    }
    return out;
  }
  if (__hs_gives_atob()) g.atob = atob;
  else g.__hs_atob = atob;

  function headersOf(value) {
    var out = {};
    if (!value || typeof value !== 'object') return out;
    Object.keys(value).forEach(function (key) {
      if (value[key] !== undefined && value[key] !== null) out[key] = String(value[key]);
    });
    return out;
  }

  g.App = {
    createRequestManager: function (options) {
      var limit = (options && options.rateLimit) || {};
      var id = __hs_manager(Number(limit.requestsPerSecond) || 0, Number(limit.requestsPerMinute) || 0);
      return {
        schedule: function (request) {
          var r = request || {};
          var sent = JSON.stringify({
            url: String(r.url || ''), method: String(r.method || 'GET'),
            headers: headersOf(r.headers), body: r.body === undefined || r.body === null ? null : String(r.body),
          });
          return __hs_fetch(id, sent).then(function (text) { return JSON.parse(text); });
        },
      };
    },
    createRequest: function (options) {
      var o = options || {};
      return { url: o.url, method: o.method || 'GET', headers: o.headers || {}, body: o.body };
    },
    getSourceSetting: function (key) {
      var value = __hs_setting(String(key));
      return value === null || value === undefined ? undefined : String(value);
    },
    createSourceStateManager: function () {
      return {
        store: function (key, value) { return __hs_store(String(key), JSON.stringify(value === undefined ? null : value)); },
        retrieve: function (key) {
          return __hs_retrieve(String(key)).then(function (text) { return text === null || text === undefined ? undefined : JSON.parse(text); });
        },
      };
    },
    base64Encode: function (text) { return __hs_b64_encode(String(text)); },
    base64Decode: function (text) { return __hs_b64_decode(String(text)); },
    requestBrowserVerification: function (options) { return __hs_verify(String((options && options.url) || '')); },
    descrambleImage: function () { return Promise.resolve({ error: 'descrambleImage is not available in this engine' }); },
    executeInWebView: function (options) {
      return __hs_page(JSON.stringify(options || {})).then(function (text) { return JSON.parse(text); });
    },
  };

  g.__hs_install = function (sourceId) {
    var m = g.__hs_module;
    var made = null;
    var tries = [
      function () { return m && m.exports && m.exports.Source; },
      function () { return m && m.exports && m.exports[sourceId]; },
      function () { return typeof g.Source === 'function' ? g.Source : null; },
    ];
    for (var i = 0; i < tries.length && !made; i++) {
      var Kind = tries[i]();
      if (typeof Kind === 'function') made = new Kind();
    }
    if (!made) throw new Error('The file exports no Source class. End it with module.exports = { Source };');
    g.__hs_source = made;
    var names = [];
    var seen = {};
    for (var p = made; p && p !== Object.prototype; p = Object.getPrototypeOf(p)) {
      Object.getOwnPropertyNames(p).forEach(function (name) {
        if (!seen[name] && name !== 'constructor' && typeof made[name] === 'function') { seen[name] = true; names.push(name); }
      });
    }
    return JSON.stringify(names);
  };

  g.__hs_call = async function (name, argsText) {
    var source = g.__hs_source;
    if (!source || typeof source[name] !== 'function') return JSON.stringify({ missing: true });
    try {
      var value = source[name].apply(source, JSON.parse(argsText));
      var promised = !!value && typeof value.then === 'function';
      if (promised) value = await value;
      return JSON.stringify({ ok: true, promised: promised, undef: value === undefined, value: value === undefined ? null : value });
    } catch (e) {
      return JSON.stringify({ error: String((e && e.message) || e), stack: String((e && e.stack) || '') });
    }
  };

  g.__hs_eval = async function (code) {
    try {
      var value = (0, eval)(code);
      if (value && typeof value.then === 'function') value = await value;
      return JSON.stringify({ ok: true, shown: show(value) });
    } catch (e) {
      return JSON.stringify({ error: String((e && e.message) || e), stack: String((e && e.stack) || '') });
    }
  };
})();
