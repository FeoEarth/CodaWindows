// SPDX-License-Identifier: AGPL-3.0-or-later
// Adapted from FeoEarth/CodaAndroid. Network calls use the host bridge.
(function () {
  'use strict';
  const pending = new Map();
  const channel = window.chrome.webview;
  const documentId = document.currentScript.dataset.document;
  let serial = 0;
  function send(type, id, data) { channel.postMessage(JSON.stringify({type, id, data, documentId})); }
  function request(data, type = 'request', state) {
    return new Promise((resolve, reject) => {
      if (pending.size >= 12) return reject(new Error('busy'));
      const id = String(++serial);
      if (state) state.id = id;
      pending.set(id, {resolve, reject});
      try { send(type, id, data); }
      catch (e) { pending.delete(id); reject(e); }
    });
  }
  channel.addEventListener("message", event => {
    const reply = JSON.parse(event.data);
    if (reply.documentId !== documentId) return;
    const p = pending.get(reply.id);
    if (!p) return;
    pending.delete(reply.id);
    if (reply.data) p.resolve(reply.data);
    else p.reject(new Error(reply.error || 'network'));
  });
  if (document.currentScript.dataset.fetch === 'true') {
    window.webkit = {messageHandlers: {codaFetch: {postMessage: data => request(data, 'fetch')}}};
  }
  const AsyncFunction = Object.getPrototypeOf(async function () {}).constructor;
  window.codaEvaluate = async (id, code, args, globalScript) => {
    try {
      let result;
      if (globalScript) (0, eval)(code);
      else result = await new AsyncFunction(...Object.keys(args), code)(...Object.values(args));
      send('ok', id, result == null ? null : result);
    } catch (_) { send('error', id, null); }
  };
  window.fetch = async function (input, init) {
    const req = new Request(input, init);
    const headers = {};
    req.headers.forEach((value, key) => { headers[key] = value; });
    const data = await request({method: req.method, url: req.url, headers,
      body: req.method === 'POST' ? await req.text() : null});
    const empty = req.method === 'HEAD' || data.status === 204 || data.status === 205 || data.status === 304;
    const response = new Response(empty ? null : data.body, {headers: data.headers, status: data.status});
    Object.defineProperty(response, 'url', {value: data.url});
    return response;
  };

  // Use the browser's EventTarget and prototype so provider SDK wrappers remain in the call chain.
  const xhrs = new WeakMap();
  const responseHeaders = new WeakMap();
  const proto = XMLHttpRequest.prototype;
  function field(xhr, name, value) { Object.defineProperty(xhr, name, {configurable: true, value}); }
  function emit(xhr, name) { xhr.dispatchEvent(new Event(name)); }
  function release(xhr) {
    const state = xhrs.get(xhr);
    if (!state) return;
    xhrs.delete(xhr);
    pending.delete(state.id);
    if (state.timer != null) clearTimeout(state.timer);
    return state;
  }
  proto.open = function (method, url) {
    const data = {method: String(method).toUpperCase(), url: new URL(url, location.href).href,
      headers: Object.create(null)};
    release(this);
    xhrs.set(this, {data});
    responseHeaders.delete(this);
    field(this, 'status', 0);
    field(this, 'responseURL', '');
    field(this, 'responseText', '');
    field(this, 'response', null);
    field(this, 'readyState', 1);
    emit(this, 'readystatechange');
  };
  proto.setRequestHeader = function (name, value) { xhrs.get(this).data.headers[String(name)] = String(value); };
  proto.abort = function () {
    const state = release(this);
    if (!state) return;
    if (state.sent) {
      field(this, 'readyState', 4);
      emit(this, 'readystatechange'); emit(this, 'abort'); emit(this, 'loadend');
    }
    if (!xhrs.has(this)) field(this, 'readyState', 0);
  };
  proto.getAllResponseHeaders = function () {
    const headers = responseHeaders.get(this);
    if (!headers) return '';
    return Object.keys(headers).map(k => k + ': ' + headers[k]).join('\r\n');
  };
  proto.getResponseHeader = function (key) {
    const headers = responseHeaders.get(this);
    return headers ? headers[String(key).toLowerCase()] || null : null;
  };
  proto.send = function (body) {
    const xhr = this, state = xhrs.get(xhr);
    if (!state || state.sent) throw new DOMException('Invalid state', 'InvalidStateError');
    const data = state.data;
    const done = (event, result) => {
      if (xhrs.get(xhr) !== state) return;
      release(xhr);
      const text = result ? result.body : '';
      responseHeaders.set(xhr, result ? result.headers : {});
      field(xhr, 'status', result ? result.status : 0);
      field(xhr, 'responseURL', result ? result.url : '');
      field(xhr, 'responseText', text);
      let value = text;
      if (xhr.responseType === 'json') { try { value = JSON.parse(text); } catch (_) { value = null; } }
      field(xhr, 'response', result ? value : null);
      field(xhr, 'readyState', 4);
      emit(xhr, 'readystatechange'); emit(xhr, event); emit(xhr, 'loadend');
    };
    data.body = body == null ? null : String(body);
    state.sent = true;
    if (xhr.timeout > 0) {
      state.timer = setTimeout(() => done('timeout'), Math.min(xhr.timeout, 2147483647));
    }
    request(data, 'request', state).then(r => done('load', r), () => done('error'));
  };
  send('ready', '', null);
})();
